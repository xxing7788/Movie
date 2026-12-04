package com.pilipala.marcomovie;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/**
 * TVBox 源解析内核适配层。
 *
 * <p>本类复刻 TVBox {@code SourceViewModel} 对 TVBox type-1 / type-0 CMS 站点的请求语义：
 *
 * <ul>
 *   <li>首页 / 分类目录：直接 GET 站点 api（TVBox getSort），返回 class + list；</li>
 *   <li>分类列表：{@code ac=videolist|detail & t=<type_id> & pg=<page> & f=<filters>}；</li>
 *   <li>详情：{@code ac=videolist|detail & ids=<vod_id>}；</li>
 *   <li>搜索：{@code wd=<keyword> & ac=detail}（type 1）。</li>
 * </ul>
 *
 * <p>响应按 TVBox {@code AbsJson} / {@code AbsJsonVod} 的字段模型进行归一化，然后以 CMS
 * 形状 JSON 交回 MarcoMovie 的 UI 层。UI、播放器菜单样式均不经过本类修改。
 */
public final class TvboxCoreEngine implements SourceEngine {
    private final Cms.Site site;
    private final JsonCmsEngine legacyFallback;

    public TvboxCoreEngine(Cms.Site site) {
        if (!eligible(site)) throw new IllegalArgumentException("Unsupported source type");
        this.site = site;
        this.legacyFallback = new JsonCmsEngine(site);
    }

    /** TVBox 内核只接管标准 HTTP CMS 站点；其它协议仍由各自的引擎处理。 */
    public static boolean eligible(Cms.Site s) {
        return s != null && s.supported();
    }

    /** TVBox SourceViewModel: type 0 -> videolist, type 1 -> detail. */
    private String action() {
        return site.type == 0 ? "videolist" : "detail";
    }

    private String separator() {
        return site.api.contains("?") ? "&" : "?";
    }

    private String fetch(String url) throws Exception {
        String raw = Cms.fetch(url, site.headers);
        return TvboxCms.hasCmsPayload(raw) ? TvboxCms.normalize(raw) : raw;
    }

    @Override
    public String home() throws Exception {
        // 裸 api 返回 class 分类表，但"最新更新"列表通常不带 vod_pic（海报全空）；
        // ac=detail&pg=1 返回完整列表（含封面）却不带 class。两者合并：分类用裸 api、
        // 影片用完整列表，再交给 TVBox 字段模型归一化。
        String sortRaw = tryFetch(site.api);
        String detailRaw = tryFetch(Cms.query(site.api, "ac", action(), "pg", "1"));
        String base = TvboxCms.hasCmsPayload(detailRaw) ? detailRaw : sortRaw;
        if (!TvboxCms.hasCmsPayload(base)) {
            String fallback = legacyFallback.home();
            base = TvboxCms.hasCmsPayload(fallback) ? fallback : null;
        }
        if (base == null) return "{}";
        String merged = TvboxCms.mergeHome(base, sortRaw);
        return TvboxCms.normalize(merged);
    }

    private String tryFetch(String url) {
        try {
            return Cms.fetch(url, site.headers);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public String category(String categoryId, int page) throws Exception {
        return category(categoryId, page, java.util.Collections.<String, String>emptyMap());
    }

    @Override
    public String category(String categoryId, int page, Map<String, String> filters)
            throws Exception {
        // 统一后的 type_id 可能是「父分类|子分类1|子分类2|…」的候选列表：多数采集站
        // 的父分类（1/2/3/4）请求返回空，只有子分类有数据。逐个探测，取第一个
        // 返回非空列表的结果；全部为空时退回首个候选的响应。
        String[] candidates =
                categoryId == null ? new String[0] : categoryId.split("\\|");
        if (candidates.length <= 1) return fetchCategory(categoryId, page, filters);
        String fallback = null;
        for (String id : candidates) {
            String key = id == null ? "" : id.trim();
            if (key.isEmpty()) continue;
            String raw = fetchCategory(key, page, filters);
            if (fallback == null) fallback = raw;
            if (hasList(raw)) return raw;
        }
        return fallback != null ? fallback : fetchCategory(categoryId, page, filters);
    }

    private String fetchCategory(String categoryId, int page, Map<String, String> filters)
            throws Exception {
        String url = Cms.query(
                site.api, "ac", action(), "t", categoryId, "pg", String.valueOf(page));
        if (filters != null && !filters.isEmpty()) {
            JSONObject selected = new JSONObject();
            for (Map.Entry<String, String> entry : filters.entrySet()) {
                // Remote filter schemas must not replace request routing or auth headers.
                if (!VideoFilters.allowedKey(entry.getKey())) continue;
                selected.put(entry.getKey(), entry.getValue());
                url = Cms.query(url, entry.getKey(), entry.getValue());
            }
            // TVBox sends the same selection back as a compact JSON object in "f".
            url = Cms.query(url, "f", selected.toString());
        } else {
            url = Cms.query(url, "f", "");
        }
        return fetch(url);
    }

    private static boolean hasList(String raw) {
        try {
            JSONArray list = new JSONObject(raw).optJSONArray("list");
            return list != null && list.length() > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public String detail(String videoId) throws Exception {
        return fetch(Cms.query(site.api, "ac", action(), "ids", videoId));
    }

    @Override
    public String search(String keyword, int page) throws Exception {
        String url = Cms.query(site.api, "wd", keyword);
        // TVBox only adds ac=detail for type-1 sources during search.
        if (site.type == 1) url = Cms.query(url, "ac", "detail");
        url = Cms.query(url, "pg", String.valueOf(page));
        return fetch(url);
    }

    @Override
    public boolean requiresExternalRuntime() {
        return false;
    }

    /**
     * TVBox AbsJson / AbsJsonVod 字段模型的归一化实现。
     *
     * <p>保留服务端返回的原始字段（避免丢失 MarcoMovie 需要的扩展字段），只把 TVBox 模型中
     * 声明为 String 的字段统一成字符串、把分页字段统一成整数，并校验线路分段。
     */
    static final class TvboxCms {
        private static final String[] VOD_STRING_FIELDS = {
            "vod_id", "type_id", "type_id_1", "type_name", "vod_name", "vod_en",
            "vod_pic", "vod_pic_thumb", "vod_pic_slide", "vod_remarks", "vod_year",
            "vod_area", "vod_lang", "vod_actor", "vod_director", "vod_writer",
            "vod_class", "vod_content", "vod_play_from", "vod_play_url",
            "vod_play_note", "vod_play_server", "vod_down_from", "vod_down_url",
            "vod_time", "vod_pubdate", "vod_score", "vod_tag", "vod_state",
            "vod_author", "vod_blurb", "vod_sub", "vod_duration", "vod_serial",
            "vod_total", "vod_letter", "vod_level", "vod_lock", "vod_hits",
            "vod_hits_day", "vod_hits_week", "vod_hits_month", "vod_up", "vod_down",
            "vod_isend", "vod_trysee", "vod_points", "vod_points_play",
            "vod_points_down", "vod_jumpurl", "vod_reurl", "vod_pwd",
            "vod_pwd_url", "vod_pwd_play", "vod_pwd_play_url", "vod_pwd_down",
            "vod_pwd_down_url", "vod_rel_vod", "vod_rel_art", "vod_tpl",
            "vod_tpl_play", "vod_tpl_down", "vod_plot", "vod_plot_name",
            "vod_plot_detail", "vod_copyright", "vod_color", "vod_version"
        };

        private TvboxCms() {}

        static boolean hasCmsPayload(String raw) {
            if (raw == null) return false;
            String t = raw.trim();
            if (t.isEmpty() || t.charAt(0) != '{') return false;
            try {
                JSONObject o = new JSONObject(t);
                return o.has("list") || o.has("class") || o.optJSONObject("data") != null;
            } catch (Throwable ignored) {
                return false;
            }
        }

        /** 把分类表(class)从裸 api 合并到带封面的列表响应中。 */
        static String mergeHome(String base, String sortRaw) {
            try {
                JSONObject out = new JSONObject(base);
                JSONObject sort = sortRaw == null ? null : new JSONObject(sortRaw);
                if (sort != null && sort.optJSONObject("data") != null && !sort.has("class")) {
                    sort = sort.getJSONObject("data");
                }
                if (!out.has("class") && sort != null && sort.optJSONArray("class") != null) {
                    out.put("class", sort.getJSONArray("class"));
                }
                return out.toString();
            } catch (Throwable ignored) {
                return base;
            }
        }

        static String normalize(String raw) throws Exception {
            JSONObject root = new JSONObject(raw);
            // Some CMS variants wrap the payload in "data"; TVBox's json() handles
            // that shape as well, so unwrap it for the UI parser.
            if (!root.has("list") && root.optJSONObject("data") != null) {
                root = root.getJSONObject("data");
            }
            asInt(root, "code");
            asInt(root, "page");
            asInt(root, "pagecount");
            asInt(root, "total");
            asString(root, "limit");
            asString(root, "msg");

            JSONArray classes = root.optJSONArray("class");
            if (classes != null) {
                for (int i = 0; i < classes.length(); i++) {
                    JSONObject c = classes.optJSONObject(i);
                    if (c == null) continue;
                    asString(c, "type_id");
                    asString(c, "type_name");
                }
                unifyCategories(root, classes);
            }

            JSONArray list = root.optJSONArray("list");
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject v = list.optJSONObject(i);
                    if (v == null) continue;
                    normalizeVod(v);
                }
            }
            return root.toString();
        }

        /**
         * 把各站点千差万别的分类名统一成金牌影院的四个一级分类：电影 / 剧集 / 综艺 / 动漫。
         *
         * <p>多数采集站只给「子分类」（动作片=6、国产剧=13…）挂了影片，父分类（1/2/3/4）
         * 请求会返回空列表，所以这里把每个标准类下<b>全部</b>匹配到的分类 id 编码成
         * {@code type_id}（用 "|" 分隔，父/主类在前），分类请求时逐个探测直到出数据，
         * 保证每个源每个分类都能用。显示名与请求细节见 {@link #standardCategory}。
         */
        private static void unifyCategories(JSONObject root, JSONArray classes) throws Exception {
            final String[] STANDARD = {"电影", "剧集", "综艺", "动漫"};
            LinkedHashMap<String, LinkedHashSet<String>> buckets = new LinkedHashMap<>();
            for (String name : STANDARD) buckets.put(name, new LinkedHashSet<String>());
            for (int i = 0; i < classes.length(); i++) {
                JSONObject c = classes.optJSONObject(i);
                if (c == null) continue;
                String standard = standardCategory(c.optString("type_name", ""));
                if (standard == null) continue;
                String id = c.optString("type_id", "").trim();
                if (id.isEmpty() || id.contains("|")) continue;
                buckets.get(standard).add(id);
            }
            JSONArray unified = new JSONArray();
            for (String name : STANDARD) {
                LinkedHashSet<String> ids = buckets.get(name);
                if (ids.isEmpty()) continue;
                StringBuilder joined = new StringBuilder();
                for (String id : ids) {
                    if (joined.length() > 0) joined.append('|');
                    joined.append(id);
                }
                JSONObject c = new JSONObject();
                c.put("type_id", joined.toString());
                c.put("type_name", name);
                unified.put(c);
            }
            // 至少匹配到一个标准分类才替换，避免误伤分类体系完全不同的源。
            if (unified.length() > 0) root.put("class", unified);
        }

        /** 名称归一：以金牌影院四个一级分类为准，细分类型(动作片等)归到最接近的父类。 */
        private static String standardCategory(String raw) {
            if (raw == null) return null;
            String n = raw.trim();
            if (n.isEmpty()) return null;
            if (n.contains("动漫") || n.contains("动画") || n.contains("卡通")) return "动漫";
            if (n.contains("综艺")) return "综艺";
            // 「喜剧片/动作片/纪录片/电影」归电影；「连续剧/国产剧/电视剧」归剧集。
            // 必须先判「片」再判「剧」：喜剧片同时含「剧」和「片」，先判剧会误归剧集。
            if (n.endsWith("片") || n.contains("电影")) return "电影";
            if (n.contains("剧")) return "剧集";
            if (n.contains("纪录")) return "电影";
            return null;
        }

        private static void normalizeVod(JSONObject v) throws Exception {
            for (String key : VOD_STRING_FIELDS) asString(v, key);
            // TVBox splits play flags and play urls by "$$$" and pairs them by index.
            // Normalize only surrounding whitespace so flag names stay stable in UI.
            trimSegments(v, "vod_play_from");
            trimSegments(v, "vod_play_note");
        }

        private static void trimSegments(JSONObject o, String key) throws Exception {
            String value = o.optString(key, "");
            if (value.isEmpty() || value.indexOf("$$$") < 0) return;
            String[] parts = value.split("\\$\\$\\$", -1);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append("$$$");
                sb.append(parts[i].trim());
            }
            o.put(key, sb.toString());
        }

        private static void asString(JSONObject o, String key) throws Exception {
            if (!o.has(key) || o.isNull(key)) return;
            Object value = o.opt(key);
            if (value instanceof String) return;
            if (value instanceof Number || value instanceof Boolean) {
                o.put(key, String.valueOf(value));
            }
        }

        private static void asInt(JSONObject o, String key) throws Exception {
            if (!o.has(key) || o.isNull(key)) return;
            Object value = o.opt(key);
            if (value instanceof Number) return;
            if (value instanceof String) {
                try {
                    o.put(key, Integer.parseInt(((String) value).trim()));
                } catch (NumberFormatException ignored) {
                    // Keep the original value; the UI parser falls back safely.
                }
            }
        }
    }
    @Override public boolean supportsCustomAction() { return true; }
}
