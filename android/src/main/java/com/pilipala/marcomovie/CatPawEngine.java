package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawHost;
import java.util.Map;
import org.json.JSONObject;

final class CatPawEngine implements SourceEngine {
    private final CatPawHost host;
    private final String api;

    CatPawEngine(MainActivity activity, Cms.Site site) {
        host = new CatPawHost(activity);
        api = site.api;
    }

    private String query(String... pairs) throws Exception {
        RequestScope.checkCurrent();
        return host.read(queryAddress(api, pairs), new CatPawHost.ConnectionObserver() {
            public void opened(java.net.HttpURLConnection connection) throws java.io.IOException {
                RequestScope.attach(connection);
            }
            public void closed(java.net.HttpURLConnection connection) {
                RequestScope.detach(connection);
            }
        });
    }

    static String queryAddress(String api, String... pairs) throws Exception {
        return Cms.query(api, pairs);
    }

    public String home() throws Exception {
        return query();
    }

    public String homeVideos() throws Exception {
        // Native bundles expose homeVod separately; do not repeat home+init+homeVod.
        if ("/api/drpy".equals(new java.net.URI(api).getPath())) return query();
        return query("_mm_home_vod", "1");
    }

    public String category(String id, int page) throws Exception {
        return query("ac", "detail", "t", id, "pg", "" + page);
    }

    public String category(String id, int page, Map<String, String> filters) throws Exception {
        return query(
                "ac",
                "detail",
                "t",
                id,
                "pg",
                "" + page,
                "filter",
                "true",
                "ext",
                new JSONObject(filters).toString());
    }

    public String detail(String id) throws Exception {
        return query("ac", "detail", "ids", id);
    }

    public String search(String word, int page) throws Exception {
        return query("wd", word, "pg", "" + page);
    }

    public String player(String flag, String id) throws Exception {
        JSONObject result = new JSONObject(query("play", id, "flag", flag));
        resolveLocal(result);
        return result.toString();
    }

    public String action(String action) throws Exception {
        return query("_mm_action", action);
    }

    public String liveContent(String url) throws Exception {
        String raw = query("_mm_live", url == null ? "" : url);
        if (raw.trim().startsWith("{") || raw.trim().startsWith("[")) {
            Object parsed = new org.json.JSONTokener(raw).nextValue();
            resolveLocal(parsed); return parsed.toString();
        }
        // Live lists can be JSON or M3U/TXT. Resolve only actual logical URLs,
        // never opaque channel IDs or unrelated remote addresses.
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "catpaw://[a-f0-9]{64}/[^\\s\\\"<>,'\\\\]+").matcher(raw);
        StringBuffer result = new StringBuffer();
        while (m.find()) m.appendReplacement(result,
                java.util.regex.Matcher.quoteReplacement(host.resolve(m.group())));
        m.appendTail(result);
        return result.toString();
    }

    private Object resolveLocal(Object value) throws Exception {
        if (value instanceof String && ((String) value).startsWith("catpaw://"))
            return host.resolve((String) value);
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                object.put(key, resolveLocal(object.opt(key)));
            }
        } else if (value instanceof org.json.JSONArray) {
            org.json.JSONArray array = (org.json.JSONArray) value;
            for (int i = 0; i < array.length(); i++) array.put(i, resolveLocal(array.opt(i)));
        }
        return value;
    }

    public boolean requiresExternalRuntime() {
        return false;
    }
    @Override public boolean supportsCustomAction() { return true; }
}
