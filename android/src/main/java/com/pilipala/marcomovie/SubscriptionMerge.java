package com.pilipala.marcomovie;

import java.util.*;
import org.json.*;

/** Preserve source capabilities and origin-dependent values when appending a subscription. */
final class SubscriptionMerge {
    static String preferredSite(Cms.Config incoming) {
        for (Cms.Site site : incoming.sites) if (!GoldEngine.isGold(site)) return site.key;
        return "";
    }

    static String merge(Cms.Config base, Cms.Config incoming) throws Exception {
        JSONObject root = root(base.raw);
        JSONArray sites = root.optJSONArray("sites");
        if (sites == null) { sites = new JSONArray(); root.put("sites", sites); }
        Map<String, JSONObject> originals = originals(incoming.raw);
        for (Cms.Site site : incoming.sites) {
            JSONObject original = originals.get(site.originalKey);
            if (original == null) original = originals.get(site.key);
            // The built-in source is injected by parseConfig, not an imported source record.
            if (original == null && GoldEngine.isGold(site)) continue;
            for (int i = sites.length() - 1; i >= 0; i--) {
                JSONObject existing = sites.optJSONObject(i);
                // One CSP/API commonly backs many sources with different ext/account settings.
                if (existing != null && site.key.equals(existing.optString("key"))) sites.remove(i);
            }
            JSONObject value = original == null ? new JSONObject()
                    : new JSONObject(original.toString());
            value.put("key", site.key).put("name", site.name).put("type", site.type)
                    .put("api", site.api).put("group", site.group)
                    .put("searchable", site.searchable ? 1 : 0);
            // Some plugins consume JSON-encoded header strings themselves; preserve that type.
            if (!value.has("headers") || value.opt("headers") instanceof JSONObject) {
                JSONObject headers = value.optJSONObject("headers");
                if (headers == null) headers = new JSONObject();
                for (Map.Entry<String, String> header : site.headers.entrySet())
                    headers.put(header.getKey(), header.getValue());
                value.put("headers", headers);
            }
            value.put("playUrl", Cms.resolve(incoming.origin, site.playUrl));
            if (site.requiresParser) value.put("parse", 1);
            String jar = site.jar;
            if ((jar == null || jar.isEmpty()) && site.type == 3) jar = incoming.spider;
            if (jar != null && !jar.isEmpty()) value.put("jar", jar);
            if (site.ext != null) value.put("ext", site.ext);
            else value.remove("ext");
            sites.put(value);
        }
        mergeLives(root, root(incoming.raw), incoming.origin);
        return root.toString(2);
    }

    static void mergeLives(JSONObject base, JSONObject incoming, String origin) throws Exception {
        Object supplied = incoming.opt("lives");
        if (supplied == null || supplied == JSONObject.NULL) return;
        JSONArray added = supplied instanceof JSONArray ? (JSONArray)supplied : new JSONArray().put(supplied);
        Object previous = base.opt("lives");
        JSONArray lives = previous instanceof JSONArray ? (JSONArray)previous : new JSONArray();
        if (previous != null && previous != JSONObject.NULL && !(previous instanceof JSONArray)) lives.put(previous);
        Set<String> identities = new HashSet<>();
        for (int i=0;i<lives.length();i++) identities.add(liveIdentity(lives.opt(i)));
        for (int i=0;i<added.length();i++) {
            Object item=added.opt(i);
            JSONObject value=item instanceof JSONObject ? new JSONObject(item.toString())
                    : item instanceof String ? new JSONObject().put("url",item) : null;
            if(value==null)continue;
            if(!value.has("_mm_origin"))value.put("_mm_origin",origin==null?"":origin);
            if(identities.add(liveIdentity(value)))lives.put(value);
        }
        base.put("lives",lives);
    }

    static String liveIdentity(Object item) {
        if(item instanceof String)return "url:"+item;
        if(!(item instanceof JSONObject))return String.valueOf(item);
        JSONObject j=(JSONObject)item;
        String api=j.optString("api","");String url=j.optString("url","");
        if(!api.isEmpty()||!url.isEmpty())return api+"|"+url+"|"+j.optString("_mm_origin","");
        return j.toString();
    }

    private static Map<String, JSONObject> originals(String raw) throws Exception {
        JSONArray entries = root(raw).optJSONArray("sites");
        Map<String, JSONObject> result = new LinkedHashMap<>();
        if (entries == null) return result;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject value = entries.optJSONObject(i);
            if (value == null) continue;
            String key = Cms.optSafeString(value, "key", "").trim();
            if (key.isEmpty()) key = "site-" + i;
            if (result.containsKey(key)) key += "-" + i;
            result.put(key, value);
        }
        return result;
    }

    private static JSONObject root(String raw) throws Exception {
        Object parsed = new JSONTokener(Cms.withoutComments(raw)).nextValue();
        if (parsed instanceof JSONArray) return new JSONObject().put("sites", parsed);
        if (!(parsed instanceof JSONObject)) throw new JSONException("订阅不是对象或站点数组");
        JSONObject value = (JSONObject) parsed;
        if (value.optJSONArray("sites") == null && value.has("api"))
            value.put("sites", new JSONArray().put(new JSONObject(value.toString())));
        return value;
    }
}
