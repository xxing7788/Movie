package com.pilipala.marcomovie;

import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import java.io.File;
import java.lang.reflect.Field;
import java.util.*;
import org.json.*;

/** Instrumented Home observer, not a production service or heap dump. Requires a
 * user-approved window and driver-managed mute. Base instrumentation launches
 * Home; no bitmap pixels, addresses, credentials or cache keys are exported. */
public final class TvBitmapInventoryProbe extends TvHistorySourceProbe {
    static final int MAX_BITMAPS = 8192, MAX_VIEW_VISITS = 20000, MAX_SCREENS = 128;
    @Override void history() throws Exception { report.put("history_record_count", ui(() -> activity.watchHistoryRecords().size())); }

    static final class Inventory {
        final BitmapAllocationTally<Bitmap> union = new BitmapAllocationTally<>(MAX_BITMAPS);
        final Map<String, BitmapAllocationTally<Bitmap>> groups = new LinkedHashMap<>();
        final JSONObject known = new JSONObject();
        int visits;
        boolean viewsTruncated, screensTruncated;

        BitmapAllocationTally<Bitmap> group(String name) {
            BitmapAllocationTally<Bitmap> value = groups.get(name);
            if (value == null) { value = new BitmapAllocationTally<>(MAX_BITMAPS); groups.put(name, value); }
            return value;
        }
        void add(String name, Bitmap bitmap) {
            if (bitmap == null) return;
            long bytes = -1;
            try { if (!bitmap.isRecycled()) bytes = bitmap.getAllocationByteCount(); }
            catch (RuntimeException unavailable) { /* Unknown is never zero. */ }
            group(name).add(bitmap, bytes); union.add(bitmap, bytes);
        }
        void field(String group, Object owner, Class<?> type, String name) throws Exception {
            try {
                Field field = type.getDeclaredField(name); field.setAccessible(true);
                Object value = field.get(owner);
                if (value != null && !(value instanceof Bitmap)) throw new IllegalStateException("unexpected bitmap field type");
                add(group, (Bitmap) value); known.put(group+"_"+name, true);
            } catch (NoSuchFieldException absent) {
                known.put(group+"_"+name, false); group(group).sourceUnavailable = union.sourceUnavailable = true;
            }
        }
        void cache(String name, Object cache) throws Exception {
            group(name);
            if (!(cache instanceof LruCache)) {
                known.put(name, false); group(name).sourceUnavailable = union.sourceUnavailable = true; return;
            }
            known.put(name, true);
            for (Object value : ((LruCache<?, ?>) cache).snapshot().values()) {
                if (!(value instanceof Bitmap)) throw new IllegalStateException("unexpected bitmap cache value");
                add(name, (Bitmap) value);
            }
        }
        void staticCache(String name, String fieldName) throws Exception {
            try {
                Field field = ImmersivePoster.class.getDeclaredField(fieldName); field.setAccessible(true);
                cache(name, field.get(null));
            } catch (NoSuchFieldException absent) {
                group(name).sourceUnavailable = union.sourceUnavailable = true; known.put(name, false);
            }
        }
        void tree(String name, View root) throws Exception {
            group(name);
            Set<View> seen = Collections.newSetFromMap(new IdentityHashMap<View, Boolean>());
            ArrayDeque<View> pending = new ArrayDeque<>();
            if (root != null) pending.add(root);
            else { group(name).sourceUnavailable = union.sourceUnavailable = true; return; }
            while (!pending.isEmpty()) {
                View view = pending.removeFirst(); if (!seen.add(view)) continue;
                if (++visits > MAX_VIEW_VISITS) {
                    viewsTruncated = true; group(name).sourceUnavailable = union.sourceUnavailable = true; return;
                }
                if (view instanceof ImageView && ((ImageView) view).getDrawable() instanceof BitmapDrawable)
                    add(name, ((BitmapDrawable) ((ImageView) view).getDrawable()).getBitmap());
                if (view instanceof ImmersivePoster.Backdrop) {
                    for (String field : new String[] {"bitmap", "rawBitmap", "wideBitmap", "wideBlurredBitmap"})
                        field(name, view, ImmersivePoster.Backdrop.class, field);
                }
                if (view instanceof HomeAmbient) {
                    field(name, view, HomeAmbient.class, "cachedPrevBitmap");
                    field(name, view, HomeAmbient.class, "cachedCurrBitmap");
                }
                if (view instanceof ImageLoader.Atmosphere) field(name, view, ImageLoader.Atmosphere.class, "wallpaper");
                if (view instanceof ViewGroup) {
                    ViewGroup children = (ViewGroup) view;
                    for (int i = 0; i < children.getChildCount(); i++) {
                        if (pending.size() + visits >= MAX_VIEW_VISITS) {
                            viewsTruncated = true; group(name).sourceUnavailable = union.sourceUnavailable = true; break;
                        }
                        pending.addLast(children.getChildAt(i));
                    }
                }
            }
        }
        JSONObject numbers(BitmapAllocationTally<Bitmap> tally) throws Exception {
            return new JSONObject().put("unique_identities", tally.count()).put("known_allocation_bytes_subtotal", tally.knownBytes)
                    .put("allocation_bytes", tally.totalBytes() == null ? JSONObject.NULL : tally.totalBytes())
                    .put("unknown_allocations", tally.unknown).put("identity_budget_exceeded", tally.truncated)
                    .put("arithmetic_overflow", tally.overflow).put("source_unavailable", tally.sourceUnavailable);
        }
        JSONObject finish() throws Exception {
            JSONObject values = new JSONObject();
            for (Map.Entry<String, BitmapAllocationTally<Bitmap>> entry : groups.entrySet()) values.put(entry.getKey(), numbers(entry.getValue()));
            return new JSONObject().put("observed_union", numbers(union)).put("groups", values)
                    .put("field_or_cache_present", known).put("view_visits", visits)
                    .put("view_budget_exceeded", viewsTruncated).put("screen_budget_exceeded", screensTruncated)
                    .put("scope", "identity-deduplicated observed CPU bitmap allocation; group memberships overlap; missing fields/traversal truncation are not whole-app totals; excludes GPU textures, shaders, decoder, plugin heaps and inaccessible roots");
        }
    }

    JSONObject snapshot() throws Exception {
        Inventory inventory = new Inventory();
        inventory.cache("poster_lru", activity.images);
        inventory.staticCache("wide_lru", "WIDE_MEM_CACHE");
        inventory.staticCache("feathered_lru", "HERO_FEATHERED_CACHE");
        inventory.staticCache("portrait_hd_lru", "PORTRAIT_HD_MEM_CACHE");
        inventory.tree("attached_tree", activity.root);
        List<MainActivity.Screen> screens = new ArrayList<>();
        if (activity.current != null) screens.add(activity.current);
        for (MainActivity.Screen screen : activity.back) {
            if (screens.size() >= MAX_SCREENS) {
                inventory.screensTruncated = true; inventory.union.sourceUnavailable = true; break;
            }
            screens.add(screen);
        }
        for (MainActivity.Screen screen : screens) if (screen.retainedHome != null)
            inventory.tree("retained_home_trees", screen.retainedHome.retainedRoot);
        return inventory.finish().put("navigation_entries_observed", screens.size());
    }

    @Override void sourceCase() throws Exception {
        check(ui(() -> !activity.privateMode && activity.current != null && activity.current.home), "normal_home_without_switching_saved_settings");
        long warmup = Math.max(45000, Math.min(120000, Long.parseLong(args.getString("warmup_ms", "60000"))));
        int count = Math.max(1, Math.min(6, Integer.parseInt(args.getString("samples", "3"))));
        long interval = Math.max(15000, Math.min(30000, Long.parseLong(args.getString("interval_ms", "15000"))));
        report.put("warmup_ms", warmup).put("interval_ms", interval).put("samples_requested", count)
                .put("forced_gc_or_cache_clear", false).put("bitmap_pixels_urls_or_cache_keys_exported", false)
                .put("instrumentation_overhead_present", true).put("not_a_baseline_candidate_comparison_by_itself", true);
        SystemClock.sleep(warmup); JSONArray samples = new JSONArray();
        final int ownerPid = Process.myPid();
        for (int i = 0; i < count; i++) {
            muted(); check(Process.myPid() == ownerPid, "same_instrumented_process_" + i);
            check(ui(() -> activity.foreground && activity.hasWindowFocus()
                    && activity.current != null && activity.current.home), "home_still_foreground_" + i);
            JSONObject row = ui(this::snapshot); Debug.MemoryInfo memory = new Debug.MemoryInfo(); Debug.getMemoryInfo(memory);
            JSONObject summary = new JSONObject();
            for (String key : new String[] {"java-heap", "native-heap", "code", "stack", "graphics", "private-other", "system", "total-pss", "total-swap"}) {
                String value = memory.getMemoryStat("summary." + key);
                summary.put(key, value == null || !value.matches("-?[0-9]{1,15}") ? JSONObject.NULL : Long.parseLong(value));
            }
            String[] descriptors = new File("/proc/self/fd").list();
            row.put("memory_summary_kib", summary).put("self_fd", descriptors == null ? JSONObject.NULL : descriptors.length)
                    .put("java_stacktrace_threads", Thread.getAllStackTraces().size()).put("pid", ownerPid)
                    .put("uptime_ms", SystemClock.elapsedRealtime()); samples.put(row);
            if (i + 1 < count) SystemClock.sleep(interval);
        }
        report.put("bitmap_inventory_samples", samples);
        check(samples.length() == count, "bounded_home_inventory_collected_without_bitmap_mutation");
    }
}
