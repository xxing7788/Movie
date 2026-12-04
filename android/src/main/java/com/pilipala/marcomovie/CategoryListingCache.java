package com.pilipala.marcomovie;

import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Activity-wide budget for optional, re-fetchable category first pages only.
 * Active lists, navigation snapshots and rendered cards are never owned here. */
final class CategoryListingCache implements AutoCloseable {
    static final int MAX_ENTRIES = 12, MAX_VIDEOS = 2048;
    static final long MAX_ESTIMATED_BYTES = 4L * 1024 * 1024;
    private final int maxEntries, maxVideos;
    private final long maxBytes;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private long bytes;
    private int videos;
    private boolean closed;

    CategoryListingCache() { this(MAX_ENTRIES, MAX_VIDEOS, MAX_ESTIMATED_BYTES); }

    CategoryListingCache(int count, int items, long payload) {
        if (count < 1 || items < 1 || payload < 1 || payload == Long.MAX_VALUE)
            throw new IllegalArgumentException("Positive, finite cache budgets required");
        maxEntries = count; maxVideos = items; maxBytes = payload;
    }

    Scope newScope() { return new Scope(); }

    /** A unique navigation-entry namespace, not just a possibly reused source key.
     * Keys contain only an opaque token, never the State/Activity/View itself. */
    final class Scope {
        private final Object namespace = new Object();

        Cms.Listing get(String category) {
            synchronized (CategoryListingCache.this) {
                if (closed || category == null) return null;
                Entry entry = entries.get(new Key(namespace, category));
                return entry == null ? null : copy(entry.value);
            }
        }

        void put(String category, Cms.Listing listing) {
            synchronized (CategoryListingCache.this) {
                if (closed || category == null) return;
                Key key = new Key(namespace, category);
                remove(key); // An oversized replacement must not resurrect stale results.
                if (listing == null || listing.videos.size() > maxVideos) return;
                Weight weight = new Weight(maxBytes);
                weight.add(320L + 2L * category.length());
                for (Cms.Video video : listing.videos) {
                    weigh(video, weight);
                    if (weight.exceeded()) return;
                }
                if (weight.exceeded()) return;
                Cms.Listing frozen = copy(listing);
                if (frozen == null) return; // Optional cache failure never changes active data.
                Entry entry = new Entry(frozen, weight.bytes);
                entries.put(key, entry);
                bytes += entry.bytes; videos += entry.value.videos.size();
                Iterator<Entry> old = entries.values().iterator();
                while (entries.size() > maxEntries || videos > maxVideos || bytes > maxBytes) {
                    Entry removed = old.next(); old.remove();
                    bytes -= removed.bytes; videos -= removed.value.videos.size();
                }
            }
        }

        void clear() {
            synchronized (CategoryListingCache.this) {
                Iterator<Map.Entry<Key, Entry>> old = entries.entrySet().iterator();
                while (old.hasNext()) {
                    Map.Entry<Key, Entry> row = old.next();
                    if (row.getKey().namespace == namespace) {
                        bytes -= row.getValue().bytes;
                        videos -= row.getValue().value.videos.size();
                        old.remove();
                    }
                }
            }
        }

        int size() {
            synchronized (CategoryListingCache.this) {
                int count = 0;
                for (Key key : entries.keySet()) if (key.namespace == namespace) count++;
                return count;
            }
        }
    }

    private void remove(Key key) {
        Entry old = entries.remove(key);
        if (old != null) { bytes -= old.bytes; videos -= old.value.videos.size(); }
    }

    synchronized void clear() { entries.clear(); bytes = 0; videos = 0; }
    @Override public synchronized void close() { closed = true; clear(); }
    synchronized int size() { return entries.size(); }
    synchronized int retainedVideos() { return videos; }
    synchronized long estimatedBytes() { return bytes; }

    private static final class Key {
        final Object namespace;
        final String category;
        Key(Object namespace, String category) { this.namespace = namespace; this.category = category; }
        @Override public int hashCode() { return 31 * System.identityHashCode(namespace) + category.hashCode(); }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key key = (Key) other;
            return namespace == key.namespace && category.equals(key.category);
        }
    }

    private static final class Entry {
        final Cms.Listing value;
        final long bytes;
        Entry(Cms.Listing value, long bytes) { this.value = value; this.bytes = bytes; }
    }

    /** Conservative object/reference overhead plus UTF-16 payload estimate, NOT PSS.
     * Bounded traversal rejects pathological optional cache entries without serialization. */
    private static final class Weight {
        final long limit;
        long bytes;
        int nodes;
        final IdentityHashMap<Object, Boolean> path = new IdentityHashMap<>();
        Weight(long limit) { this.limit = limit; }
        void add(long amount) { bytes = amount > limit - bytes ? limit + 1 : bytes + amount; }
        void text(String value) { if (value != null) add(40L + 2L * value.length()); }
        boolean exceeded() { return bytes > limit; }
        boolean enter(Object value) {
            if (exceeded()) return false;
            if (++nodes > 4096 || path.put(value, Boolean.TRUE) != null) { bytes = limit + 1; return false; }
            return true;
        }
        void json(Object value, int depth) {
            if (value == null || value == JSONObject.NULL || exceeded()) return;
            if (value instanceof String) { text((String) value); return; }
            if (value instanceof Boolean || value instanceof Byte || value instanceof Short
                    || value instanceof Integer || value instanceof Long || value instanceof Float
                    || value instanceof Double) { add(32); return; }
            if (depth > 16 || !enter(value)) { bytes = limit + 1; return; }
            add(64);
            if (value instanceof JSONObject) {
                JSONObject object = (JSONObject) value;
                Iterator<String> keys = object.keys();
                while (keys.hasNext() && !exceeded()) {
                    String key = keys.next(); add(48); text(key); json(object.opt(key), depth + 1);
                }
            } else if (value instanceof JSONArray) {
                JSONArray array = (JSONArray) value;
                for (int i = 0; i < array.length() && !exceeded(); i++) { add(8); json(array.opt(i), depth + 1); }
            } else bytes = limit + 1;
            path.remove(value);
        }
    }

    private static void weigh(Cms.Video video, Weight w) {
        if (video == null) { w.add(8); return; }
        w.add(256);
        for (String value : new String[] {video.id, video.title, video.poster, video.remarks, video.year,
                video.area, video.genre, video.actor, video.director, video.description, video.action,
                video.tag, video.doubanScore}) w.text(value);
        for (Cms.Line line : video.lines) {
            if (w.exceeded()) return;
            w.add(80);
            if (line == null) continue;
            w.text(line.name);
            for (Cms.Episode episode : line.episodes) {
                if (w.exceeded()) return;
                w.add(160);
                if (episode == null) continue;
                w.text(episode.name); w.text(episode.url);
                for (Map.Entry<String, String> header : episode.headers.entrySet()) {
                    w.add(64); w.text(header.getKey()); w.text(header.getValue());
                    if (w.exceeded()) return;
                }
                w.json(episode.media, 0);
            }
        }
    }

    private static Cms.Listing copy(Cms.Listing source) {
        try {
            Cms.Listing result = new Cms.Listing();
            result.page = source.page; result.pageCount = source.pageCount;
            for (Cms.Video video : source.videos) {
                if (video == null) { result.videos.add(null); continue; }
                Cms.Video item = new Cms.Video();
                item.id = video.id; item.title = video.title; item.poster = video.poster; item.remarks = video.remarks;
                item.year = video.year; item.area = video.area; item.genre = video.genre; item.actor = video.actor;
                item.director = video.director; item.description = video.description; item.action = video.action;
                item.tag = video.tag; item.doubanScore = video.doubanScore;
                for (Cms.Line line : video.lines) {
                    if (line == null) { item.lines.add(null); continue; }
                    Cms.Line cloned = new Cms.Line(); cloned.name = line.name;
                    for (Cms.Episode episode : line.episodes) {
                        if (episode == null) { cloned.episodes.add(null); continue; }
                        Cms.Episode e = new Cms.Episode(); e.name = episode.name; e.url = episode.url;
                        e.headers.putAll(episode.headers);
                        e.media = (JSONObject) copyJson(episode.media);
                        cloned.episodes.add(e);
                    }
                    item.lines.add(cloned);
                }
                result.videos.add(item);
            }
            return result;
        } catch (JSONException invalid) { return null; }
    }

    /** Strings/numbers are immutable; copy only mutable JSON containers. The
     * bounded weight traversal has already rejected cycles/deep/unknown values.
     * Avoid serialize/parse and temporary copies of large text on UI cache hits. */
    private static Object copyJson(Object value) throws JSONException {
        if (value instanceof JSONObject) {
            JSONObject input = (JSONObject) value, output = new JSONObject();
            Iterator<String> keys = input.keys();
            while (keys.hasNext()) { String key = keys.next(); output.put(key, copyJson(input.opt(key))); }
            return output;
        }
        if (value instanceof JSONArray) {
            JSONArray input = (JSONArray) value, output = new JSONArray();
            for (int i = 0; i < input.length(); i++) output.put(copyJson(input.opt(i)));
            return output;
        }
        return value;
    }
}
