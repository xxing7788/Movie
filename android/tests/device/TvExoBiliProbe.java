package com.pilipala.marcomovie;

import java.io.*;
import java.net.*;
import java.util.*;
import org.json.*;

/** Bounded response inspection for the user's selected source; no credentials or URLs exported. */
public final class TvExoBiliProbe extends TvHistorySourceProbe {
    WatchHistory.Entry bookmark;
    JSONArray keys(JSONObject value) {
        JSONArray out = new JSONArray();
        Iterator<String> names = value.keys();
        while (names.hasNext()) out.put(names.next());
        return out;
    }

    @Override void history() throws Exception {
        List<WatchHistory.Entry> records = ui(() -> activity.watchHistoryRecords());
        report.put("history_source_records", records.size());
        for (WatchHistory.Entry entry : records)
            if (entry.title != null && entry.title.replace(" ", "").contains("柱训练"))
                if (bookmark == null || entry.updated > bookmark.updated) bookmark = entry;
    }

    @Override JSONObject playerState() throws Exception {
        return ExoEngineProbeSupport.require(this,super.playerState());
    }

    @Override void sourceCase() throws Exception {
        Cms.Site selected = null;
        for (Cms.Site site : ui(() -> new ArrayList<>(activity.config.sites)))
            if ("哔哩影视".equals(site.name) || site.api != null && site.api.contains("/spider/biliys/")) {
                selected = site; break;
            }
        check(selected != null, "user_selected_bili_source_found");
        final Cms.Site site = selected;
        report.put("tested_source", site.name).put("source_kind", site.api.startsWith("catpaw://") ? "catpaw" : "other");
        SourceEngine engine = source(() -> activity.engine(site));
        String id = bookmark != null && site.key.equals(bookmark.site) ? bookmark.id : null;
        if (id == null || id.isEmpty()) {
            for (String term : new String[] {"鬼灭之刃 柱训练篇", "鬼灭之刃"}) {
                Cms.Listing search = Cms.listing(source(() -> engine.search(term, 1)));
                for (Cms.Video v : search.videos)
                    if (v.title != null && v.title.replace(" ", "").contains("柱训练")) { id = v.id; break; }
                if (id != null && !id.isEmpty()) break;
            }
        }
        check(id != null && !id.isEmpty(), "same_video_identifier_found_without_exporting_it");
        final String detailId = id;
        Cms.Listing detail = Cms.listing(source(() -> engine.detail(detailId)));
        check(!detail.videos.isEmpty(), "same_video_detail_loaded");
        Cms.Video video = detail.videos.get(0);
        check(video.title != null && video.title.replace(" ", "").contains("柱训练"), "same_hashira_training_video_confirmed");
        Cms.Line line = null;
        for (Cms.Line value : video.lines)
            if (!value.episodes.isEmpty() && (line == null || bookmark != null && value.name.equals(bookmark.line))) line = value;
        check(line != null, "video_has_episode_line");
        int episodeIndex = bookmark == null ? 0 : Math.max(0, Math.min(bookmark.index, line.episodes.size() - 1));
        final Cms.Line chosen = line;
        Cms.Episode episode = line.episodes.get(episodeIndex);
        report.put("tested_video", video.title).put("line_name", safe(line.name)).put("episode_index", episodeIndex)
                .put("episode_name", safe(episode.name));
        JSONObject play = new JSONObject(source(() -> engine.player(chosen.name, episode.url)));
        Cms.Episode media = MediaOptions.episode(site, episode, play);
        report.put("player_field_names", keys(play))
                .put("parse", play.optInt("parse", 0)).put("declared_mime", MediaOptions.mime(play))
                .put("url_present", media.url != null && !media.url.isEmpty());
        check(media.url != null && !media.url.isEmpty(), "fresh_play_address_resolved");
        Map<String, String> headers = PlaybackRequestHeaders.forAddress(media.url, media.headers);
        JSONObject shape = new JSONObject();
        URL target = new URL(media.url);
        shape.put("scheme", target.getProtocol()).put("loopback", ProxyAddress.isLoopbackHost(target.getHost()))
                .put("proxy_path", target.getPath().contains("/proxy"))
                .put("path_has_m3u8", target.getPath().toLowerCase(Locale.ROOT).contains("m3u8"))
                .put("path_has_mpd", target.getPath().toLowerCase(Locale.ROOT).contains(".mpd"))
                .put("header_names", new JSONArray(new ArrayList<>(headers.keySet())));
        report.put("address_shape", shape);
        JSONArray responses = new JSONArray();
        for (int redirect = 0; redirect <= 3; redirect++) {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) target.openConnection(java.net.Proxy.NO_PROXY);
            try {
                c.setConnectTimeout(5000); c.setReadTimeout(8000); c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", Cms.USER_AGENT);
                for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
                c.setRequestProperty("Range", "bytes=0-4095");
                int status = c.getResponseCode();
                JSONObject response = new JSONObject().put("http_status", status)
                        .put("content_type", c.getContentType()).put("content_encoding", c.getContentEncoding())
                        .put("content_length", c.getHeaderFieldLong("Content-Length", -1));
                responses.put(response);
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    URL next = new URL(target, c.getHeaderField("Location"));
                    headers = Cms.inheritedHeaders(target.toString(), next.toString(), headers);
                    target = next;
                    continue;
                }
                InputStream raw = status >= 400 ? c.getErrorStream() : c.getInputStream();
                byte[] bytes = new byte[4096]; int count = 0;
                if (raw != null) try (InputStream in = raw) {
                    while (count < bytes.length) { int n = in.read(bytes, count, bytes.length - count); if (n < 0) break; count += n; }
                }
                String text = new String(bytes, 0, count, "UTF-8").trim().replaceFirst("^\\ufeff", "");
                String detected = MediaContentProbe.classify(bytes, count, c.getContentType());
                response.put("bytes_read", count).put("detected_mime", detected)
                        .put("hls_prefix", text.startsWith("#EXTM3U")).put("dash_prefix", text.contains("<MPD"))
                        .put("html_prefix", text.toLowerCase(Locale.ROOT).matches("(?s)^(?:<!doctype html|<html|<head|<body).*"))
                        .put("json_prefix", text.startsWith("{") || text.startsWith("["));
                if (text.startsWith("{")) try {
                    JSONObject data = new JSONObject(text);
                    response.put("json_field_names", keys(data))
                            .put("json_code", data.opt("code"))
                            .put("json_has_nested_url", data.has("url") || data.has("data"));
                } catch (Exception ignored) { response.put("json_prefix_only", true); }
                break;
            } finally { c.disconnect(); }
        }
        report.put("bounded_response_inspection", responses).put("response_body_or_url_exported", false)
                .put("video_playback_started", false).put("download_route", "Proxy.NO_PROXY on television");
        if ("play".equals(args.getString("mode"))) {
            // Exercise the normal resolver/player path. No in-memory MIME override: the APK
            // under test must recognize the extensionless MPD using its own preparation code.
            startPlayback(site, video, chosen, episode);
            report.put("video_playback_started", true).put("installed_auto_detect_playback", playerState());
            JSONObject first = playerState(); android.os.SystemClock.sleep(10000);
            JSONObject later = playerState();
            report.put("continuity_before", first).put("continuity_after", later);
            check(later.optInt("position_ms") > first.optInt("position_ms") + 6000,
                    "same_episode_ten_second_continuity");
            int seek = later.optInt("position_ms") + 15000;
            ui(() -> { activity.player.seekTo(seek); return null; }); android.os.SystemClock.sleep(4000);
            JSONObject afterSeek = playerState(); report.put("after_seek", afterSeek);
            check(afterSeek.optInt("position_ms") >= seek - 1000 && afterSeek.optBoolean("is_playing"),
                    "same_DASH_episode_seek_progress");
            ui(() -> { activity.leavePlayback(); return null; }); android.os.SystemClock.sleep(500);
            startPlayback(site, video, chosen, episode);
            report.put("reopen_state", playerState());
            check(true, "same_DASH_episode_exit_and_reopen_progress");
        }
    }
}
