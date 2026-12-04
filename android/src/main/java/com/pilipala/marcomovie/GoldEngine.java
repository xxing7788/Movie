package com.pilipala.marcomovie;

import java.io.InputStream;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 金牌影院：站点自带的公开 JSON 接口，用前端同样的签名（md5 → sha1）换取数据。
 *
 * <p>对外仍是一个普通 {@link SourceEngine}：home/category/detail/search 返回 CMS 形状的 JSON，
 * 播放地址在 {@link #player(String, String)} 里换签再取，并把站点 WAF 需要的 UA / Referer
 * 一起塞进结果，MediaOptions 会把这些头带进播放器。
 */
public final class GoldEngine implements SourceEngine {
    static final String KEY = "gold_verified";
    static final String NAME = "金牌影院";
    static final String PREFIX = "gold://";

    private static final String HOST = "https://www.ksnnhbj.com";
    private static final String BASE = HOST + "/api/mw-movie";
    private static final String SIGN_KEY = "cb808529bae6b6be45ecfab29a4889bc";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                    + " (KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    private static final String[] BLOCKED = {
        "伦理", "情色", "福利", "成人", "短剧", "短片", "爽文", "里番", "擦边", "AI漫剧"
    };
    /** 站点自己的四个一级分类，顺序与站长版一致。 */
    private static final String[][] ROOTS = {
        {"1", "电影"}, {"2", "剧集"}, {"3", "综艺"}, {"4", "动漫"}
    };
    private static final String[] QUALITY = {"蓝光", "高清", "标清"};
    private static final int PAGE_SIZE = 30;

    private final Cms.Site site;
    private final GoldAccountRepository.Binding account;

    GoldEngine(Cms.Site s, GoldAccountRepository.Binding account) {
        site = s;
        this.account = account;
    }

    static boolean isGold(Cms.Site s) {
        if (s == null) return false;
        String api = s.api == null ? "" : s.api;
        return KEY.equals(s.key) || api.startsWith(PREFIX) || api.contains("ksnnhbj.com");
    }

    // ---------------------------------------------------------------- 登录态

    private static final GoldAccountRepository ACCOUNTS = new GoldAccountRepository();

    static void attach(MainActivity activity) {
        GoldAccountRepository.Binding old = activity.goldAccountBinding;
        if (ACCOUNTS.current(old) && old.uses(activity.prefs)) return;
        GoldAccountRepository.Binding previous = ACCOUNTS.current();
        activity.goldAccountBinding = ACCOUNTS.bind(activity.prefs, activity.privateMode);
        GoldLoginServer.stopFor(previous);
    }

    static void detach(MainActivity activity) {
        GoldAccountRepository.Binding binding = activity.goldAccountBinding;
        ACCOUNTS.detach(binding);
        GoldLoginServer.stopFor(binding);
        activity.goldAccountBinding = null;
    }

    static GoldAccountRepository.Binding accountBinding() { return ACCOUNTS.current(); }
    static boolean accountCurrent(GoldAccountRepository.Binding binding) { return ACCOUNTS.current(binding); }
    static GoldMediaContext mediaContext(String id) throws java.io.IOException { return ACCOUNTS.mediaContext(id); }
    static void bindMedia(JSONObject result, GoldAccountRepository.Binding account) throws Exception {
        result.put(GoldMediaContext.OPTION, ACCOUNTS.mediaContext(account).id);
    }

    static void saveToken(String value) throws java.io.IOException {
        saveToken(ACCOUNTS.current(), value);
    }

    static void saveToken(GoldAccountRepository.Binding binding, String value) throws java.io.IOException {
        ACCOUNTS.save(binding, value);
    }

    private static final class AccountHeaders extends LinkedHashMap<String, String> {
        final GoldAccountRepository.Snapshot account;
        AccountHeaders(GoldAccountRepository.Snapshot account) { this.account = account; }
    }

    private static String md5(String value) throws Exception {
        return hex(MessageDigest.getInstance("MD5").digest(value.getBytes("UTF-8")));
    }

    private static String sha1(String value) throws Exception {
        return hex(MessageDigest.getInstance("SHA-1").digest(value.getBytes("UTF-8")));
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format("%02x", b));
        return out.toString();
    }

    // ---------------------------------------------------------------- HTTP

    private static Map<String, String> signedHeaders(String sign, long stamp,
            GoldAccountRepository.Snapshot account) {
        Map<String, String> headers = new AccountHeaders(account);
        headers.put("client-type", "1");
        headers.put("sign", sign);
        headers.put("t", String.valueOf(stamp));
        headers.put("authorization", account.token);
        headers.put("deviceId", account.deviceId);
        headers.put("Referer", HOST + "/");
        headers.put("Origin", HOST);
        headers.put("User-Agent", UA);
        headers.put("Accept", "application/json, text/plain, */*");
        headers.put("Accept-Encoding", "gzip");
        return headers;
    }

    private static Map<String, String> requestHeaders(String path, String sign, long stamp)
            throws java.io.IOException {
        return requestHeaders(ACCOUNTS.current(), path, sign, stamp);
    }

    private static Map<String, String> requestHeaders(GoldAccountRepository.Binding binding,
            String path, String sign, long stamp) throws java.io.IOException {
        Map<String, String> headers = signedHeaders(sign, stamp, ACCOUNTS.snapshot(binding));
        // Expired authentication must not be sent to the very endpoints needed to renew it.
        if (GoldLoginState.loginEndpoint(path)) headers.remove("authorization");
        return headers;
    }

    private static final class AuthExpiredException extends java.io.IOException {
        AuthExpiredException(String message) { super(message); }
    }

    static JSONObject api(String path, Map<String, String> params) throws Exception {
        return api(ACCOUNTS.current(), path, params);
    }

    static JSONObject api(GoldAccountRepository.Binding account, String path,
            Map<String, String> params) throws Exception {
        TreeMap<String, String> sorted = new TreeMap<>();
        if (params != null) sorted.putAll(params);
        sorted.put("clientType", "1");
        long stamp = System.currentTimeMillis();
        StringBuilder raw = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            raw.append(e.getKey()).append('=').append(e.getValue()).append('&');
        }
        raw.append("key=").append(SIGN_KEY).append("&t=").append(stamp);
        String sign = sha1(md5(raw.toString()));

        StringBuilder url = new StringBuilder(BASE).append(path).append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (!first) url.append('&');
            first = false;
            url.append(URLEncoder.encode(e.getKey(), "UTF-8"))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return request(url.toString(), "GET", null, requestHeaders(account, path, sign, stamp));
    }

    static JSONObject postJson(String path, String body) throws Exception {
        return postJson(ACCOUNTS.current(), path, body);
    }

    static JSONObject postJson(GoldAccountRepository.Binding account, String path, String body)
            throws Exception {
        long stamp = System.currentTimeMillis();
        String sign = sha1(md5(body + "&key=" + SIGN_KEY + "&t=" + stamp));
        Map<String, String> headers = requestHeaders(account, path, sign, stamp);
        headers.put("Content-Type", "application/json;charset=UTF-8");
        return request(BASE + path, "POST", body, headers);
    }

    private static JSONObject request(
            String address, String method, String body, Map<String, String> headers)
            throws Exception {
        GoldAccountRepository.Snapshot account = headers instanceof AccountHeaders
                ? ((AccountHeaders) headers).account : ACCOUNTS.snapshot();
        try {
            return doRequest(address, method, body, headers, account);
        } catch (Exception first) {
            if (first instanceof AuthExpiredException) throw first;
            if (first instanceof InterruptedException
                    || first instanceof java.io.InterruptedIOException) throw first;
            // SMS/login are not idempotent. An uncertain response must never replay a POST.
            if (!"GET".equals(method)) throw first;
            // WAF 挑战页返回的是 HTML 而不是 JSON；当前账号专用 CookieJar 已在第一次请求里
            // 收到挑战 cookie，立即重试一次通常就能拿到正常 JSON（例如筛选接口）。
            return doRequest(address, method, body, headers, account);
        }
    }

    private static JSONObject doRequest(
            String address, String method, String body, Map<String, String> headers,
            GoldAccountRepository.Snapshot account) throws Exception {
        RequestScope.checkCurrent();
        ACCOUNTS.check(account);
        try (GoldHttpTransport.Reply response = account.transport.execute(address, method, body, headers,
                ACCOUNTS.guard(account))) {
            int code = response.code();
            if (code >= 300 && code < 400) throw new java.io.IOException("站点请求发生重定向，提交结果未确认，请稍后检查");
            if (code == 401) {
                ACCOUNTS.markExpired(account, headers.get("authorization"));
                throw new AuthExpiredException("登录已过期，请重新扫码登录");
            }
            InputStream stream = response.body();
            if ("gzip".equalsIgnoreCase(response.encoding())) {
                stream = new GZIPInputStream(stream);
            }
            String text;
            try (InputStream in = stream) {
                text = Cms.read(in, Cms.MAX_JSON);
            }
            JSONObject root = new JSONObject(text);
            RequestScope.checkCurrent();
            ACCOUNTS.check(account);
            int status = root.optInt("code", 200);
            String message = root.optString("msg", "接口返回 " + status);
            if (GoldLoginState.expired(code, message) || GoldLoginState.expired(status, message)) {
                ACCOUNTS.markExpired(account, headers.get("authorization"));
                throw new AuthExpiredException(message);
            }
            if (code >= 400) throw new java.io.IOException("站点请求失败（HTTP " + code + "）");
            if (status != 200) {
                throw new java.io.IOException(message);
            }
            return root;
        }
    }

    private JSONObject accountApi(String path, Map<String, String> params) throws Exception {
        return api(account, path, params);
    }

    // ---------------------------------------------------------------- 数据映射

    private static String text(String value) {
        if (value == null) return "";
        return value.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
    }

    private static boolean blocked(String... fields) {
        StringBuilder all = new StringBuilder();
        for (String f : fields) all.append(text(f)).append(' ');
        for (String word : BLOCKED) if (all.indexOf(word) >= 0) return true;
        return false;
    }

    private static JSONObject video(JSONObject raw) throws Exception {
        JSONObject out = new JSONObject();
        String id = raw.optString("vodId");
        String name = text(raw.optString("vodName"));
        out.put("vod_id", id);
        out.put("vod_name", name);
        String pic = text(raw.optString("vodPic"));
        if (pic.isEmpty()) pic = text(raw.optString("vodPicSlide"));
        out.put("vod_pic", pic);
        out.put("vod_class", text(raw.optString("vodClass", raw.optString("type"))));
        out.put("vod_area", text(raw.optString("vodArea")));
        String year = text(raw.optString("vodYear"));
        if (year.isEmpty()) {
            String pub = raw.optString("vodPubdate");
            if (pub.length() >= 4) year = pub.substring(0, 4);
        }
        out.put("vod_year", year);
        out.put("vod_remarks", text(raw.optString("vodRemarks")));
        out.put("vod_actor", text(raw.optString("vodActor")));
        out.put("vod_director", text(raw.optString("vodDirector")));
        String desc = text(raw.optString("vodBlurb"));
        if (desc.isEmpty()) desc = text(raw.optString("vodContent"));
        out.put("vod_content", desc);
        double score = raw.optDouble("vodScore", raw.optDouble("vodDoubanScore", 0));
        if (score >= 2 && score <= 9.9) out.put("vod_score", String.format(Locale.US, "%.1f", score));
        return out;
    }

    private static JSONArray videos(JSONArray rows) throws Exception {
        JSONArray out = new JSONArray();
        if (rows == null) return out;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            if (blocked(row.optString("vodName"), row.optString("vodClass"), row.optString("vodBlurb")))
                continue;
            JSONObject item = video(row);
            if (item.optString("vod_id").isEmpty() || item.optString("vod_name").isEmpty())
                continue;
            out.put(item);
        }
        return out;
    }

    private JSONArray filters(String category) throws Exception {
        JSONObject root = accountApi("/anonymous/v1/get/filer/list", null);
        JSONObject data = root.optJSONObject("data");
        JSONObject group = data == null ? null : data.optJSONObject(category);
        JSONArray out = new JSONArray();
        if (group == null) return out;
        JSONArray genres = group.optJSONArray("typeList");
        if ("1".equals(category)) {
            /* 电影按 v_class 文本过滤，站点自己的 plotList 才是题材。 */
            JSONArray plots = group.optJSONArray("plotList");
            if (plots != null && plots.length() > 0) genres = plots;
        }
        // 电影题材用文本 v_class；剧集/综艺/动漫的类型筛选接口只接受 itemValue 数字 id，
        // 传中文名会被站点以 HTTP 400 拒绝（例如动漫「日韩动漫」必须传 76）。
        out.put(dimension("genre", "类型", genres, !"1".equals(category)));
        out.put(dimension("area", "地区", group.optJSONArray("districtList"), false));
        out.put(dimension("year", "年份", group.optJSONArray("yearList"), false));
        return out;
    }

    private static JSONObject dimension(String key, String label, JSONArray items, boolean byId)
            throws Exception {
        JSONObject group = new JSONObject();
        group.put("key", key);
        group.put("name", label);
        JSONArray values = new JSONArray();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String name = text(item.optString("itemText"));
                String id = text(item.optString("itemValue"));
                // type 参数要数字 id；v_class / area / year 参数要名称文本。
                String value = byId && !id.isEmpty() ? id : name;
                if (name.isEmpty() || value.isEmpty()) continue;
                JSONObject entry = new JSONObject();
                entry.put("n", name);
                entry.put("v", value);
                values.put(entry);
            }
        }
        group.put("value", values);
        return group;
    }

    // ---------------------------------------------------------------- 引擎接口

    @Override
    public String home() throws Exception {
        JSONObject out = new JSONObject();
        JSONArray classes = new JSONArray();
        JSONObject filterMap = new JSONObject();
        for (String[] root : ROOTS) {
            JSONObject category = new JSONObject();
            category.put("type_id", root[0]);
            category.put("type_name", root[1]);
            classes.put(category);
            try {
                filterMap.put(root[0], filters(root[0]));
            } catch (Exception ignored) {
            }
        }
        out.put("class", classes);
        out.put("filters", filterMap);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("type1", "1");
        params.put("pageNum", "1");
        params.put("pageSize", "24");
        params.put("sort", "3");
        JSONObject root = accountApi("/anonymous/video/list", params);
        JSONObject data = root.optJSONObject("data");
        out.put("list", videos(data == null ? null : data.optJSONArray("list")));
        out.put("page", 1);
        out.put("pagecount", 1);
        return out.toString();
    }

    @Override
    public String category(String categoryId, int page) throws Exception {
        return category(categoryId, page, Collections.emptyMap());
    }

    @Override
    public String category(String categoryId, int page, Map<String, String> selections)
            throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("type1", categoryId == null || categoryId.isEmpty() ? "1" : categoryId);
        params.put("pageNum", String.valueOf(Math.max(1, page)));
        params.put("pageSize", String.valueOf(PAGE_SIZE));
        params.put("sort", "3");
        if (selections != null) {
            for (Map.Entry<String, String> entry : selections.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (value == null || value.isEmpty()) continue;
                if ("genre".equals(key)) {
                    /* 电影用题材文本，剧集/综艺/动漫用 FILTER_TYPE 的数字 id。 */
                    if ("1".equals(categoryId)) params.put("v_class", value);
                    else params.put("type", value);
                } else if ("area".equals(key) || "year".equals(key)) {
                    params.put(key, value);
                }
            }
        }
        JSONObject root = accountApi("/anonymous/video/list", params);
        JSONObject data = root.optJSONObject("data");
        JSONArray rows = data == null ? null : data.optJSONArray("list");
        JSONArray list = videos(rows);
        int currentPage = Math.max(1, page);
        // Filtering may remove entries from a full provider page. It must not
        // turn that page into a false end-of-list (e.g. 30 raw -> 29 displayed).
        int declaredPages = data == null ? 0 : data.optInt("totalPage", 0);
        int inferredPages = rows != null && rows.length() >= PAGE_SIZE
                ? (currentPage == Integer.MAX_VALUE ? currentPage : currentPage + 1)
                : currentPage;
        JSONObject out = new JSONObject();
        out.put("list", list);
        out.put("page", currentPage);
        out.put("pagecount", declaredPages > 0 ? Math.max(currentPage, declaredPages) : inferredPages);
        return out.toString();
    }

    @Override
    public String search(String keyword, int page) throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("keyword", keyword == null ? "" : keyword);
        params.put("pageNum", String.valueOf(Math.max(1, page)));
        params.put("pageSize", "40");
        JSONObject root = accountApi("/anonymous/video/searchByWord", params);
        JSONObject data = root.optJSONObject("data");
        JSONArray rows = data == null ? null : data.optJSONArray("list");
        if (rows == null && data != null) {
            JSONObject result = data.optJSONObject("result");
            if (result != null) rows = result.optJSONArray("list");
        }
        JSONObject out = new JSONObject();
        out.put("list", videos(rows));
        out.put("page", Math.max(1, page));
        out.put("pagecount", Math.max(1, page));
        return out.toString();
    }

    @Override
    public String detail(String videoId) throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", videoId);
        JSONObject root = accountApi("/anonymous/video/detail", params);
        JSONObject data = root.optJSONObject("data");
        if (data == null) data = root;
        JSONObject item = video(data);
        item.put("vod_id", videoId);
        JSONArray episodes = data.optJSONArray("episodeList");
        List<JSONObject> list = new ArrayList<>();
        if (episodes != null) {
            for (int i = 0; i < episodes.length(); i++) {
                JSONObject episode = episodes.optJSONObject(i);
                if (episode == null) continue;
                String nid = episode.optString("nid");
                if (nid.isEmpty()) continue;
                String name = text(episode.optString("name"));
                if (name.isEmpty()) name = String.valueOf(i + 1);
                JSONObject entry = new JSONObject();
                entry.put("nid", nid);
                entry.put("name", name);
                list.add(entry);
            }
        }
        if (list.isEmpty()) {
            JSONObject entry = new JSONObject();
            entry.put("nid", "1");
            entry.put("name", "正片");
            list.add(entry);
        }
        /* 电影在站点上也只有一个 nid，名字就是清晰度（蓝光）；剧集是 1/2/3… */
        boolean movie = list.size() == 1 && isQuality(list.get(0).optString("name"));
        /* 站点对每个 nid 都返回蓝光/高清/标清三路，先把它们做成三条线路。 */
        List<String> qualities = qualities(videoId, list.get(0).optString("nid"));
        JSONArray from = new JSONArray();
        JSONArray urls = new JSONArray();
        for (int q = 0; q < qualities.size(); q++) {
            from.put(qualities.get(q));
            StringBuilder group = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                JSONObject entry = list.get(i);
                if (i > 0) group.append('#');
                String label = entry.optString("name");
                if (movie) label = "正片";
                else if (label.matches("[0-9]+")) label = "第" + label + "集";
                group.append(safe(label))
                        .append('$')
                        .append(entry.optString("nid"))
                        .append('|')
                        .append(q)
                        .append('|')
                        .append(videoId);
            }
            urls.put(group.toString());
        }
        item.put("vod_play_from", join("$$$", from));
        item.put("vod_play_url", join("$$$", urls));
        JSONObject out = new JSONObject();
        JSONArray single = new JSONArray();
        single.put(item);
        out.put("list", single);
        return out.toString();
    }

    private List<String> qualities(String videoId, String nid) {
        List<String> out = new ArrayList<>();
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("id", videoId);
            params.put("nid", nid);
            JSONObject root = accountApi("/anonymous/v2/video/episode/url", params);
            JSONObject data = root.optJSONObject("data");
            JSONArray lines = data == null ? null : data.optJSONArray("list");
            if (lines != null) {
                for (int i = 0; i < lines.length(); i++) {
                    JSONObject line = lines.optJSONObject(i);
                    if (line == null) continue;
                    String url = line.optString("url");
                    if (url == null || url.isEmpty()) continue;
                    String name = text(line.optString("resolutionName"));
                    if (name.isEmpty()) name = line.optInt("resolution") + "P";
                    if (!out.contains(name)) out.add(name);
                }
            }
        } catch (Exception ignored) {
        }
        if (out.isEmpty()) Collections.addAll(out, QUALITY);
        return out;
    }

    @Override
    public String player(String flag, String id) throws Exception {
        String raw = id == null ? "" : id.trim();
        String[] parts = raw.split("\\|", -1);
        String nid = parts.length > 0 ? parts[0] : raw;
        int quality = 0;
        String videoId = "";
        if (parts.length > 1) {
            try {
                quality = Integer.parseInt(parts[1].trim());
            } catch (Exception ignored) {
            }
        }
        if (parts.length > 2) videoId = parts[2].trim();
        if (videoId.isEmpty()) throw new java.io.IOException("缺少影片标识，请返回详情重试");
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", videoId);
        params.put("nid", nid.isEmpty() ? "1" : nid);
        JSONObject root = accountApi("/anonymous/v2/video/episode/url", params);
        JSONObject data = root.optJSONObject("data");
        JSONArray lines = data == null ? null : data.optJSONArray("list");
        if (lines == null || lines.length() == 0) throw new java.io.IOException("暂无播放地址");
        JSONObject chosen = null;
        if (flag != null && !flag.isEmpty()) {
            for (int i = 0; i < lines.length(); i++) {
                JSONObject line = lines.optJSONObject(i);
                if (line != null && flag.equals(text(line.optString("resolutionName")))) {
                    chosen = line;
                    break;
                }
            }
        }
        if (chosen == null && quality < lines.length()) {
            chosen = lines.optJSONObject(Math.max(0, quality));
        }
        if (chosen == null) chosen = lines.optJSONObject(0);
        String url = chosen.optString("url");
        if (url == null || url.isEmpty()) throw new java.io.IOException("暂无播放地址");
        JSONObject out = new JSONObject();
        out.put("parse", 0);
        out.put("url", url + "|User-Agent=" + UA + "&Referer=" + HOST + "/");
        JSONObject header = new JSONObject();
        header.put("User-Agent", UA);
        header.put("Referer", HOST + "/");
        out.put("header", header);
        bindMedia(out, account);
        return out.toString();
    }

    @Override
    public boolean requiresExternalRuntime() {
        return false;
    }

    private static boolean isQuality(String name) {
        if (name == null) return false;
        for (String q : QUALITY) if (q.equals(name.trim())) return true;
        return false;
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace('$', ' ').replace('#', ' ').replace('|', ' ').trim();
    }

    private static String join(String glue, JSONArray values) throws Exception {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.length(); i++) {
            if (i > 0) out.append(glue);
            out.append(values.getString(i));
        }
        return out.toString();
    }

    private static String join(String glue, List<String> values) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) out.append(glue);
            out.append(values.get(i));
        }
        return out.toString();
    }
}
