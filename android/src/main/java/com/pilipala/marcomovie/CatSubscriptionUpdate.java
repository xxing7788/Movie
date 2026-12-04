package com.pilipala.marcomovie;

import java.io.IOException;
import java.net.URI;
import java.util.*;
import org.json.*;

/** Replace exactly one selected bundle; never append stale hash versions or remove other subscriptions. */
final class CatSubscriptionUpdate {
    static String hash(String api) {
        try {URI uri=new URI(api);String h=uri.getHost();return "catpaw".equals(uri.getScheme())&&h!=null&&h.matches("[a-f0-9]{64}")?h:"";}
        catch(Exception invalid){return "";}
    }
    /** Prefer this bundle's recorded import URL. Legacy recovery must be unambiguous. */
    static String originalAddress(String bundleHash, String remembered, Collection<Cms.Config> saved) {
        if (bundleHash == null || !bundleHash.matches("[a-f0-9]{64}")) return "";
        if (remembered != null && Cms.isHttp(remembered.trim())) return remembered.trim();
        Set<String> candidates = new LinkedHashSet<>();
        for (Cms.Config config : saved) {
            if (config == null || !Cms.isHttp(config.origin)) continue;
            boolean found = false, ownSubscription = true;
            for (Cms.Site site : config.sites) {
                if (bundleHash.equals(hash(site.api))) found = true;
                else if (!GoldEngine.isGold(site)) { ownSubscription = false; break; }
            }
            // A merged configuration's origin may belong to an unrelated subscription.
            if (found && ownSubscription) candidates.add(config.origin.trim());
        }
        return candidates.size() == 1 ? candidates.iterator().next() : "";
    }
    static String replace(Cms.Config base,Cms.Config incoming,String oldHash)throws Exception {
        if(!oldHash.matches("[a-f0-9]{64}"))throw new IOException("猫源标识无效");
        Set<String> hashes=new HashSet<>();
        for(Cms.Site site:incoming.sites){String h=hash(site.api);if(!h.isEmpty())hashes.add(h);else if(!GoldEngine.isGold(site))throw new IOException("更新地址不是同类猫源订阅，原配置已保留");}
        if(hashes.size()!=1)throw new IOException("请提供这个猫源的原始订阅地址，不能用多份订阅替换一个服务包");
        String newHash=hashes.iterator().next();
        JSONObject root=new JSONObject(base.raw), fresh=new JSONObject(incoming.raw);
        JSONArray old=root.optJSONArray("sites"), added=fresh.optJSONArray("sites"), result=new JSONArray();
        if(old==null||added==null||added.length()==0)throw new IOException("更新结果没有有效线路，原配置已保留");
        int previousCount=0,incomingCount=0;boolean homepageOnly=true,previousOther=false;
        for(Cms.Site site:base.sites)if(oldHash.equals(hash(site.api))){previousCount++;if(!homepage(site))previousOther=true;}
        for(Cms.Site site:incoming.sites)if(newHash.equals(hash(site.api))){
            incomingCount++;
            if(!homepage(site))homepageOnly=false;
        }
        if(previousCount>1&&previousOther&&incomingCount==1&&homepageOnly)
            throw new IOException("订阅只返回了豆瓣首页，未取得完整片源目录；原有片源已保留，未将其当作整份更新成功");
        Set<String> keptKeys=new HashSet<>();Map<String,List<JSONObject>> previousByRoute=new HashMap<>();boolean found=false;
        for(int i=0;i<old.length();i++) {
            JSONObject item=old.optJSONObject(i);if(item==null)continue;
            if(oldHash.equals(hash(item.optString("api","")))){
                found=true;String route=route(item.optString("api"));
                List<JSONObject> previous=previousByRoute.get(route);if(previous==null){previous=new ArrayList<>();previousByRoute.put(route,previous);}previous.add(item);continue;
            }
            if(!newHash.equals(oldHash)&&newHash.equals(hash(item.optString("api",""))))throw new IOException("更新结果与另一份现有猫源使用同一服务包，原配置已保留，请先在来源管理中确认合并关系");
            keptKeys.add(item.optString("key",""));result.put(item);
        }
        if(!found)throw new IOException("当前猫源已变化，请重新打开更新面板");
        for(int i=0;i<added.length();i++) {
            JSONObject item=added.optJSONObject(i);if(item==null||!newHash.equals(hash(item.optString("api",""))))continue;
            String key=item.optString("key","").trim();if(key.isEmpty())throw new IOException("新线路缺少标识，原配置已保留");
            List<JSONObject> previous=previousByRoute.get(route(item.optString("api")));JSONObject match=null;
            if(previous!=null){
                for(JSONObject candidate:previous)if(key.equals(candidate.optString("key"))){match=candidate;break;}
                if(match==null&&previous.size()==1)match=previous.get(0);
            }
            // Stable route identity survives bundle hash/version changes and renamed display keys.
            if(match!=null&&!match.optString("key").isEmpty())key=match.optString("key");
            if(keptKeys.contains(key)){
                String stem=key+"~cat-"+oldHash.substring(0,12);key=stem;int suffix=2;
                while(keptKeys.contains(key))key=stem+"-"+(suffix++);
            }
            keptKeys.add(key);result.put(new JSONObject(item.toString()).put("key",key));
        }
        root.put("sites",result);
        Object liveValue=root.opt("lives");
        JSONArray lives=liveValue instanceof JSONArray?(JSONArray)liveValue
                :liveValue!=null&&liveValue!=JSONObject.NULL?new JSONArray().put(liveValue):null, kept=new JSONArray();
        if(lives!=null)for(int i=0;i<lives.length();i++) {
            Object live=lives.opt(i);
            if(live!=null&&!usesHash(live,oldHash))kept.put(live);
        }
        if(lives!=null)root.put("lives",kept);
        SubscriptionMerge.mergeLives(root,fresh,incoming.origin);
        return root.toString(2);
    }
    private static boolean homepage(Cms.Site site) {
        String api=site.api==null?"":site.api.toLowerCase(Locale.ROOT),key=site.key==null?"":site.key.toLowerCase(Locale.ROOT);
        return api.contains("/douban/")||key.contains("nodejs_douban")||"豆瓣首页".equals(site.name);
    }
    static final class Summary {
        int before,after,added,removed,changed;
        String describe(){return "片源："+before+" → "+after+" 个；新增 "+added+"，配置变更 "+changed+"，移除 "+removed;}
    }
    /** Count only the selected service packages, not Gold or unrelated subscriptions. */
    static Summary summarize(Cms.Config before,Cms.Config after,Collection<String> oldHashes,Collection<String> newHashes)throws Exception {
        Map<String,String> previous=ownedSites(before,oldHashes),next=ownedSites(after,newHashes);
        Summary summary=new Summary();summary.before=previous.size();summary.after=next.size();
        for(String key:previous.keySet())if(!next.containsKey(key))summary.removed++;
        for(Map.Entry<String,String> entry:next.entrySet()){
            if(!previous.containsKey(entry.getKey()))summary.added++;
            else if(!entry.getValue().equals(previous.get(entry.getKey())))summary.changed++;
        }
        return summary;
    }
    private static Map<String,String> ownedSites(Cms.Config config,Collection<String> hashes)throws Exception {
        Map<String,String> result=new LinkedHashMap<>();JSONArray sites=new JSONObject(config.raw).optJSONArray("sites");
        if(sites==null)throw new IOException("片源目录缺少 sites，原配置已保留");
        for(int i=0;i<sites.length();i++){
            JSONObject site=sites.optJSONObject(i);
            if(site!=null&&hashes.contains(hash(site.optString("api"))))result.put(site.optString("key"),canonical(site));
        }
        return result;
    }
    private static String canonical(Object value)throws Exception {
        if(value instanceof JSONObject){
            JSONObject object=(JSONObject)value;List<String> keys=new ArrayList<>();Iterator<String> it=object.keys();
            while(it.hasNext())keys.add(it.next());Collections.sort(keys);
            StringBuilder out=new StringBuilder("{");
            for(String key:keys)out.append(JSONObject.quote(key)).append(':').append(canonical(object.opt(key))).append(',');
            return out.append('}').toString();
        }
        if(value instanceof JSONArray){StringBuilder out=new StringBuilder("[");JSONArray array=(JSONArray)value;
            for(int i=0;i<array.length();i++)out.append(canonical(array.opt(i))).append(',');return out.append(']').toString();}
        if(value==null||value==JSONObject.NULL)return "null";
        return value instanceof String?JSONObject.quote((String)value):String.valueOf(value);
    }
    private static String route(String api)throws Exception {
        URI uri=new URI(api);return uri.getRawPath()+(uri.getRawQuery()==null?"":"?"+uri.getRawQuery());
    }
    static boolean usesHash(Object value,String hash) {
        if(value instanceof String)return ((String)value).contains("catpaw://"+hash+"/");
        if(value instanceof JSONObject){JSONObject j=(JSONObject)value;Iterator<String> keys=j.keys();while(keys.hasNext())if(usesHash(j.opt(keys.next()),hash))return true;}
        if(value instanceof JSONArray){JSONArray j=(JSONArray)value;for(int i=0;i<j.length();i++)if(usesHash(j.opt(i),hash))return true;}
        return false;
    }
}
