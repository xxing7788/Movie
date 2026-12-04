package com.pilipala.marcomovie;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * CatVodSpiderios（Node 服务）HTTP 调用协议适配层。
 *
 * <p>这是连接外部 Node 服务的 HTTP 适配器，与支持设备上的内置 CatPaw 引擎独立。
 * API 形如 {@code http://host:port/spider/<key>/<ver>}，动作全部为
 * POST + JSON body：
 *
 * <ul>
 *   <li>{@code /home} {@code {}} → class + filters + list；</li>
 *   <li>{@code /category} {@code {t, pg, ...筛选}} → list；</li>
 *   <li>{@code /detail} {@code {id}} → 单条影片（注意参数名是 id 而非 CMS 的 ids）；</li>
 *   <li>{@code /search} {@code {wd, pg}} → list；</li>
 *   <li>{@code /play} {@code {id, flag}} → url + header（常见为服务端 m3u8 代理直链）。</li>
 * </ul>
 *
 * <p>响应复用 TVBox 字段模型归一化（含四类分类统一），UI 与播放器菜单保持不变。
 */
public final class SpiderHttpEngine implements SourceEngine {
    private final Cms.Site site;
    private static final class StatusFailure extends java.io.IOException {
        final int status;
        StatusFailure(int status) { super("Spider 服务返回 HTTP " + status); this.status = status; }
        boolean absent() { return status == 404 || status == 405; }
    }

    /** type=5（TVBox 聚合类型复用为「Spider HTTP 服务」），api 必须是 http(s)。 */
    public static boolean eligible(Cms.Site s) {
        return s != null && s.type == 5 && Cms.isHttp(s.api);
    }

    public SpiderHttpEngine(Cms.Site site) {
        if (!eligible(site)) throw new IllegalArgumentException("Unsupported Spider HTTP source");
        this.site = site;
    }

    private String base() {
        return site.api == null ? "" : site.api.trim();
    }

    static String actionAddress(String base, String action) throws Exception {
        if (!action.matches("[A-Za-z][A-Za-z0-9]*")) throw new IllegalArgumentException("Invalid Spider action");
        java.net.URI uri = new java.net.URI(base.trim());
        String path = uri.getRawPath();
        if (path == null) path = "";
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return uri.getScheme() + "://" + uri.getRawAuthority() + path + "/" + action
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    private String call(String action, JSONObject body) throws Exception {
        HttpURLConnection connection =
                (HttpURLConnection) new URL(actionAddress(base(), action)).openConnection();
        try {
            RequestScope.attach(connection);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(45000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setRequestProperty("Accept", "application/json, text/plain, */*");
            Map<String, String> headers = site.headers;
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    connection.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            byte[] payload = (body == null ? "{}" : body.toString()).getBytes("UTF-8");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }
            int code = connection.getResponseCode();
            if (code >= 400) throw new StatusFailure(code);
            InputStream stream =
                    code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            if (stream == null) throw new java.io.IOException("Spider 服务返回 HTTP " + code);
            if ("gzip".equalsIgnoreCase(connection.getContentEncoding())) {
                stream = new GZIPInputStream(stream);
            }
            String text;
            try (InputStream in = stream) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = in.read(chunk)) != -1) {
                    RequestScope.checkCurrent();
                    if (read > 8 * 1024 * 1024 - buffer.size())
                        throw new java.io.IOException("Spider 服务响应超过大小限制");
                    buffer.write(chunk, 0, read);
                }
                text = new String(buffer.toByteArray(), "UTF-8");
            }
            if (code >= 400) {
                throw new java.io.IOException(
                        "Spider 服务 " + action + " 失败（HTTP " + code + "）");
            }
            return text.trim();
        } finally {
            RequestScope.detach(connection);
            connection.disconnect();
        }
    }

    /** 候选 id（unifyCategories 以 "|" 连接父/子分类）逐个探测，取第一个非空结果。 */
    private String categoryWithFallback(String categoryId, int page, Map<String, String> filters)
            throws Exception {
        String[] candidates = categoryId == null ? new String[0] : categoryId.split("\\|");
        String fallback = null;
        for (String id : candidates) {
            String key = id == null ? "" : id.trim();
            if (key.isEmpty()) continue;
            JSONObject body = new JSONObject();
            body.put("t", key);
            body.put("id", key);
            body.put("pg", String.valueOf(Math.max(1, page)));
            body.put("page", Math.max(1, page));
            if (filters != null) {
                for (Map.Entry<String, String> e : filters.entrySet()) {
                    if (VideoFilters.allowedKey(e.getKey()) && e.getValue() != null)
                        body.put(e.getKey(), e.getValue());
                }
            }
            String raw = call("category", body);
            if (fallback == null) fallback = TvboxCoreEngine.TvboxCms.normalize(raw);
            if (hasList(raw)) return TvboxCoreEngine.TvboxCms.normalize(raw);
        }
        if (fallback != null) return fallback;
        JSONObject body = new JSONObject();
        body.put("t", categoryId == null ? "" : categoryId);
        body.put("id", categoryId == null ? "" : categoryId);
        body.put("pg", String.valueOf(Math.max(1, page)));
        body.put("page", Math.max(1, page));
        return TvboxCoreEngine.TvboxCms.normalize(call("category", body));
    }

    private static boolean hasList(String raw) {
        try {
            JSONArray list = new JSONObject(TvboxCoreEngine.TvboxCms.normalize(raw)).optJSONArray("list");
            return list != null && list.length() > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public String home() throws Exception {
        return TvboxCoreEngine.TvboxCms.normalize(call("home", new JSONObject()));
    }

    @Override
    public String category(String categoryId, int page) throws Exception {
        return categoryWithFallback(categoryId, page, Collections.<String, String>emptyMap());
    }

    @Override
    public String category(String categoryId, int page, Map<String, String> filters)
            throws Exception {
        return categoryWithFallback(categoryId, page, filters);
    }

    @Override
    public String detail(String videoId) throws Exception {
        JSONObject body = new JSONObject();
        // 该协议的详情参数名是 id（单数），与 CMS 的 ids 不同。
        body.put("id", videoId == null ? "" : videoId);
        return TvboxCoreEngine.TvboxCms.normalize(call("detail", body));
    }

    @Override
    public String search(String keyword, int page) throws Exception {
        JSONObject body = new JSONObject();
        body.put("wd", keyword == null ? "" : keyword);
        body.put("pg", String.valueOf(Math.max(1, page)));
        body.put("page", Math.max(1, page));
        return TvboxCoreEngine.TvboxCms.normalize(call("search", body));
    }

    @Override
    public String player(String flag, String id) throws Exception {
        JSONObject body = new JSONObject();
        body.put("id", id == null ? "" : id);
        body.put("flag", flag == null ? "" : flag);
        JSONObject result = new JSONObject(call("play", body));
        // 服务端已返回可播直链（常见为 m3u8 代理）；补齐 CMS 直链语义。
        if (!result.has("parse")) result.put("parse", 0);
        // TVBox permits a JSON-encoded header string. MediaOptions handles both forms;
        // dropping it here silently loses Referer/Cookie required by protected media.
        return result.toString();
    }

    @Override
    public boolean requiresExternalRuntime() {
        return false;
    }

    @Override public String action(String action) throws Exception {
        try { return call("action", new JSONObject().put("action", action)); }
        catch (StatusFailure failure) {
            // Only a missing route permits a fallback; never repeat a failed mutation.
            if (!failure.absent()) throw failure;
            return detail(action);
        }
    }

    @Override public String liveContent(String url) throws Exception {
        JSONObject body = new JSONObject().put("url", url == null ? "" : url);
        try { return call("live", body); }
        catch (StatusFailure failure) {
            if (!failure.absent()) throw failure;
            return call("liveContent", body);
        }
    }
    @Override public boolean supportsCustomAction() { return true; }
}
