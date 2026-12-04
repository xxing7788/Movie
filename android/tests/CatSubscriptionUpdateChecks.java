package com.pilipala.marcomovie;

import java.util.*;
import java.nio.file.*;
import org.json.*;

public final class CatSubscriptionUpdateChecks {
    static int checks;
    static final String OLD=String.join("",Collections.nCopies(64,"a")), NEXT=String.join("",Collections.nCopies(64,"b"));
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
    static JSONObject site(String key,String hash)throws Exception{return new JSONObject().put("key",key).put("name",key).put("type",4).put("api","catpaw://"+hash+"/api/spider/fixture/1");}
    static Cms.Config config(JSONObject root)throws Exception{return Cms.parseConfig(root.toString(),"https://fixture.invalid/config.json");}
    static void currentSource(Path root)throws Exception {
        Cms.Config owned=Cms.parseConfig(new JSONObject().put("sites",new JSONArray().put(site("one",OLD)).put(site("two",OLD))).toString(),"https://fixture.invalid/current.js.md5?test=synthetic");
        String explicit="https://fixture.invalid/original.js?key=synthetic%2Fvalue";
        check(explicit.equals(CatSubscriptionUpdate.originalAddress(OLD,"  "+explicit+"  ",Collections.singletonList(owned))),"recorded original URL wins and preserves path/query bytes");
        check(owned.origin.equals(CatSubscriptionUpdate.originalAddress(OLD,"",Collections.singletonList(owned))),"legacy single-bundle subscription recovers its own original URL");
        check(owned.origin.equals(CatSubscriptionUpdate.originalAddress(OLD,"",Arrays.asList(owned,owned))),"duplicate historical entries are not a false ambiguity");
        Cms.Config second=Cms.parseConfig(owned.raw,"https://fixture.invalid/another.js");
        check(CatSubscriptionUpdate.originalAddress(OLD,"",Arrays.asList(owned,second)).isEmpty(),"ambiguous legacy origins refresh installed source instead of guessing an address");
        Cms.Config merged=config(new JSONObject().put("sites",new JSONArray().put(site("cat",OLD)).put(new JSONObject().put("key","other").put("type",1).put("api","https://other.invalid/api"))));
        check(CatSubscriptionUpdate.originalAddress(OLD,"",Collections.singletonList(merged)).isEmpty(),"merged config origin cannot be mistaken for original CatPaw subscription");
        Cms.Config multiple=config(new JSONObject().put("sites",new JSONArray().put(site("cat",OLD)).put(site("different",NEXT))));
        check(CatSubscriptionUpdate.originalAddress(OLD,"",Collections.singletonList(multiple)).isEmpty(),"multi-bundle config cannot be guessed as a per-bundle original");
        check(CatSubscriptionUpdate.originalAddress(NEXT,"",Collections.singletonList(owned)).isEmpty(),"another bundle's original is never reused");
        check(CatSubscriptionUpdate.originalAddress(OLD,"file:///private",Collections.emptyList()).isEmpty(),"non-HTTP metadata is not fetched");
        check(CatSubscriptionUpdate.originalAddress("../escape",explicit,Collections.singletonList(owned)).isEmpty(),"invalid bundle identity cannot acquire an update URL");
        java.lang.reflect.Method installed=com.pilipala.catpaw.CatPawHost.class.getDeclaredMethod("installedBundle",java.io.File.class,String.class);installed.setAccessible(true);
        Path folder=Files.createTempDirectory("cat-current-source-check");
        byte[] code="exports.start=async()=>{catServerFactory(()=>{});catDartServerPort();};".getBytes("UTF-8");
        String id=ConfigLibrary.hash(new String(code,"UTF-8"));Files.createDirectories(folder.resolve(id));Files.write(folder.resolve(id).resolve("index.cjs"),code);
        check(new String(code,"UTF-8").equals(installed.invoke(null,folder.toFile(),id)),"installed-only refresh reads the exact hash-verified current bundle");
        Files.write(folder.resolve(id).resolve("index.cjs"),"corrupt".getBytes("UTF-8"));boolean rejected=false;
        try{installed.invoke(null,folder.toFile(),id);}catch(java.lang.reflect.InvocationTargetException expected){rejected=expected.getCause() instanceof java.io.IOException;}
        check(rejected,"corrupted installed bundle is rejected before restart/execution");
        rejected=false;try{installed.invoke(null,folder.toFile(),"../escape");}catch(java.lang.reflect.InvocationTargetException expected){rejected=expected.getCause() instanceof java.io.IOException;}
        check(rejected,"installed refresh cannot traverse outside bundle directory");
        String updater=new String(Files.readAllBytes(root.resolve("android/src/main/java/com/pilipala/marcomovie/CatPawUpdater.java")),"UTF-8");
        check(!updater.contains("AddressInput")&&!updater.contains("input.value()"),"normal manual update never asks user to re-enter a source URL");
        check(updater.contains("if(hashes.size()==1){update(a,hashes.get(0));return;}"),"one configured bundle updates directly without a redundant chooser");
        check(updater.contains("host.refreshInstalled(hash)")&&updater.contains("SourceController.fetchImport(a,address,hash)"),"missing legacy URL uses installed refresh; known original uses existing checked download path");
        check(updater.contains("a.config!=before")&&updater.contains("a.prefs!=prefs")&&updater.contains("a.configStore!=store"),"configuration/profile changes prevent stale asynchronous update commit");
        String repository=new String(Files.readAllBytes(root.resolve("android/src/main/java/com/pilipala/marcomovie/CatSubscriptionRepository.java")),"UTF-8");
        check(updater.contains("repository.prepare(before,origin,hashes")&&repository.contains("部分旧配置未保存原订阅地址")&&repository.contains("未检查远端服务包/规则更新"),"legacy local refresh is not misreported as a remote package update");
        for(String name:new String[]{"TvLiveAcceptanceProbe","TvExoLiveAcceptanceProbe"}){
            String probe=new String(Files.readAllBytes(root.resolve("android/tests/device/"+name+".java")),"UTF-8");
            int start=probe.indexOf("settings-catpaw-update"),end=probe.indexOf("List<LiveCatalog.Source>",start);
            check(start>0&&end>start&&!probe.substring(start,end).contains("performClick"),"playback-only acceptance does not accidentally refresh subscriptions: "+name);
        }
    }
    static JSONObject homepage(String hash)throws Exception {
        return site("paw_nodejs_douban",hash).put("name","豆瓣首页").put("api","catpaw://"+hash+"/api/spider/douban/3");
    }
    static void collapse()throws Exception {
        Cms.Config before=config(new JSONObject().put("sites",new JSONArray().put(homepage(OLD)).put(site("movie",OLD))));
        Cms.Config onlyHomepage=config(new JSONObject().put("sites",new JSONArray().put(homepage(NEXT))));
        boolean refused=false;try{CatSubscriptionUpdate.replace(before,onlyHomepage,OLD);}catch(java.io.IOException expected){refused=expected.getMessage().contains("豆瓣首页");}
        check(refused,"homepage-only response must not replace whole source catalog");
        check(before.raw.contains("movie")&&before.raw.contains(OLD),"incomplete directory leaves old routes intact");
    }
    static void directorySummary()throws Exception {
        JSONObject alpha=site("alpha",OLD).put("name","old alpha");
        JSONObject beta=site("beta",OLD).put("api","catpaw://"+OLD+"/api/spider/beta/1");
        JSONObject other=new JSONObject().put("key","external").put("type",1).put("api","https://fixture.invalid/api");
        Cms.Config before=config(new JSONObject().put("sites",new JSONArray().put(alpha).put(beta).put(other)));
        JSONObject changed=site("alpha",NEXT).put("name","new alpha");
        JSONObject gamma=site("gamma",NEXT).put("api","catpaw://"+NEXT+"/api/spider/gamma/1");
        Cms.Config incoming=config(new JSONObject().put("sites",new JSONArray().put(changed).put(gamma)));
        Cms.Config after=config(new JSONObject(CatSubscriptionUpdate.replace(before,incoming,OLD)));
        CatSubscriptionUpdate.Summary stats=CatSubscriptionUpdate.summarize(before,after,Collections.singleton(OLD),Collections.singleton(NEXT));
        check(stats.before==2&&stats.after==2,"directory counts exclude unrelated subscriptions and built-in Gold");
        check(stats.added==1&&stats.removed==1&&stats.changed==1,"directory statistics report actual added changed and removed stable keys");
        check(stats.describe().contains("新增 1")&&stats.describe().contains("移除 1"),"visible result distinguishes a directory update from refreshing recommendations");
        JSONObject reordered=new JSONObject().put("api",alpha.getString("api")).put("name","old alpha").put("type",4).put("key","alpha");
        Cms.Config same=config(new JSONObject().put("sites",new JSONArray().put(reordered).put(beta).put(other)));
        CatSubscriptionUpdate.Summary identical=CatSubscriptionUpdate.summarize(before,same,Collections.singleton(OLD),Collections.singleton(OLD));
        check(identical.changed==0&&identical.added==0&&identical.removed==0,"JSON field order cannot invent site updates");
        Cms.Config onlyMovie=config(new JSONObject().put("sites",new JSONArray().put(changed)));
        check(Cms.parseConfig(CatSubscriptionUpdate.replace(before,onlyMovie,OLD),before.origin).sites.stream().anyMatch(site->"alpha".equals(site.key)),"legitimate deletion to one real source remains allowed");
        Cms.Config duplicateHome=config(new JSONObject().put("sites",new JSONArray().put(homepage(OLD)).put(homepage(OLD).put("key","duplicate_douban"))));
        CatSubscriptionUpdate.replace(duplicateHome,config(new JSONObject().put("sites",new JSONArray().put(homepage(NEXT)))),OLD);
        check(true,"removing duplicate recommendation-only aliases remains allowed");
    }
    public static void main(String[] args)throws Exception {
        if(args.length>0&&args[0].equals("--baseline-homepage-collapse")){collapse();return;}
        collapse();directorySummary();currentSource(Paths.get(args[0]));
        JSONObject old=new JSONObject().put("sites",new JSONArray().put(site("owned",OLD)).put(new JSONObject().put("key","other").put("type",1).put("api","https://other.invalid/api")))
                .put("lives",new JSONArray().put(new JSONObject().put("name","other tv").put("url","https://other.invalid/live.m3u"))
                        .put(new JSONObject().put("name","old live").put("api","catpaw://"+OLD+"/api/spider/fixture/1")))
                .put("custom_root_setting","retained");
        JSONObject fresh=new JSONObject().put("sites",new JSONArray().put(site("owned",NEXT)))
                .put("lives",new JSONArray().put(new JSONObject().put("name","new live").put("api","catpaw://"+NEXT+"/api/spider/fixture/1")));
        Cms.Config before=config(old),incoming=config(fresh);
        String raw=CatSubscriptionUpdate.replace(before,incoming,OLD);JSONObject result=new JSONObject(raw);
        check(!CatSubscriptionUpdate.usesHash(result,OLD),"obsolete bundle sites and declared lives are replaced, not appended");
        boolean otherRetained=false;
        for(Cms.Site s:Cms.parseConfig(raw,before.origin).sites)if("other".equals(s.key)&&"https://other.invalid/api".equals(s.api))otherRetained=true;
        check(otherRetained,"unrelated subscription retained");
        check("retained".equals(result.optString("custom_root_setting")),"unrelated root settings retained");
        check(result.getJSONArray("lives").length()==2&&"https://other.invalid/live.m3u".equals(result.getJSONArray("lives").getJSONObject(0).getString("url")),"unrelated TV source retained");
        check(CatSubscriptionUpdate.replace(config(result),incoming,NEXT).equals(raw),"same-version update is idempotent");
        Cms.Config collision=config(new JSONObject().put("sites",new JSONArray().put(site("other",NEXT))));
        Cms.Config scoped=Cms.parseConfig(CatSubscriptionUpdate.replace(before,collision,OLD),before.origin);
        check(scoped.sites.stream().anyMatch(s->"other".equals(s.key)&&"https://other.invalid/api".equals(s.api)),"key collision never overwrites the other subscription");
        check(scoped.sites.stream().anyMatch(s->"owned".equals(s.key)&&s.api.startsWith("catpaw://"+NEXT)),"known route retains its old key even if incoming source key is renamed or colliding");
        JSONObject extra=new JSONObject().put("sites",new JSONArray().put(site("owned",NEXT)).put(site("other",NEXT).put("api","catpaw://"+NEXT+"/api/spider/new-route/1")));
        Cms.Config withExtra=Cms.parseConfig(CatSubscriptionUpdate.replace(before,config(extra),OLD),before.origin);
        String scopedKey="other~cat-"+OLD.substring(0,12);
        check(withExtra.sites.stream().anyMatch(s->scopedKey.equals(s.key)&&s.api.contains("/new-route/")),"new colliding route gets its own deterministic namespace");
        check(withExtra.sites.stream().anyMatch(s->"other".equals(s.key)&&s.api.equals("https://other.invalid/api")),"new route namespace leaves original other source byte identity intact");
        String repeated=CatSubscriptionUpdate.replace(withExtra,config(extra),NEXT);
        check(Cms.parseConfig(repeated,before.origin).sites.stream().anyMatch(s->scopedKey.equals(s.key)),"namespaced source key remains stable on the next update");
        String third=String.join("",Collections.nCopies(64,"c"));
        String versioned=CatSubscriptionUpdate.replace(withExtra,Cms.parseConfig(extra.toString().replace(NEXT,third),before.origin),NEXT);
        check(Cms.parseConfig(versioned,before.origin).sites.stream().anyMatch(s->scopedKey.equals(s.key)&&s.api.contains(third)),"namespaced source key survives a service bundle version/hash change");
        JSONObject occupied=new JSONObject(old.toString());occupied.getJSONArray("sites").put(new JSONObject().put("key",scopedKey).put("type",1).put("api","https://occupied.invalid/api"));
        Cms.Config suffix=Cms.parseConfig(CatSubscriptionUpdate.replace(config(occupied),config(extra),OLD),before.origin);
        check(suffix.sites.stream().anyMatch(s->(scopedKey+"-2").equals(s.key)),"preoccupied namespace is disambiguated without overwriting anyone");
        check(before.raw.contains(OLD)&&!before.raw.contains(NEXT),"preparation never mutates current config");
        JSONObject mixed=new JSONObject(SubscriptionMerge.merge(config(new JSONObject().put("sites",new JSONArray().put(site("base",OLD)))),incoming));
        check(mixed.getJSONArray("lives").length()==1,"normal append import also keeps live declarations");
        JSONObject relative=new JSONObject().put("sites",new JSONArray().put(site("remote",NEXT)))
                .put("lives",new JSONArray().put(new JSONObject().put("name","relative").put("url","./live.m3u")));
        Cms.Config relativeConfig=Cms.parseConfig(relative.toString(),"https://incoming.invalid/dir/config.json");
        String merged=SubscriptionMerge.merge(before,relativeConfig);
        List<LiveCatalog.Source> liveSources=LiveCatalog.sources(merged,"https://base.invalid/base/config.json");
        check(liveSources.stream().anyMatch(s->s.url.equals("https://incoming.invalid/dir/live.m3u")),"appended relative live list keeps its own origin");
        List<LiveCatalog.Source> television=new ArrayList<>();UserTelevisionSource.addTo(television);UserTelevisionSource.addTo(television);
        check(television.size()==1&&television.get(0).url.contains("RaycornM/TVbox-IPTV"),"original user TV source is added once without preference writes");
        check(UserTelevisionSource.requiresExternalService("http://127.0.0.1:35455/itv/fixture.m3u8?cdn=fixture"),"external helper dependency is detected explicitly");
        check(!UserTelevisionSource.requiresExternalService("http://127.0.0.1:12345/proxy/fixture"),"owned and unrelated loopback proxies are not blanket-rejected");
        LiveCatalog.Catalog channels=LiveCatalog.parse("央视频道,#genre#\nCCTV1,http://fixture.invalid/a.m3u8\nCCTV-1,http://fixture.invalid/b.m3u8\n卫视频道,#genre#\n浙江卫视,http://fixture.invalid/z.m3u8\n地方台,#genre#\n地方新闻,http://fixture.invalid/n.m3u8\n","",null);
        LiveCatalog.Catalog grouped=LiveQualityPolicy.mergeCatalogs(Collections.singletonList(new LiveQualityPolicy.NamedCatalog("fixture",channels)),"",false,Collections.emptyMap(),true);
        check(grouped.channelCount()==3&&grouped.streamCount()==4,"one TV subscription merges duplicate channels without losing fallback streams");
        Path actual=Paths.get(args[0],"android/build/cat-bridge-20261128/live-source/Tivi.txt");
        if(Files.isRegularFile(actual)) {
            LiveCatalog.Catalog parsed=LiveCatalog.parse(new String(Files.readAllBytes(actual),"UTF-8"),UserTelevisionSource.ADDRESS,null);
            check(parsed.streamCount()==307&&parsed.groups.size()==15,"historical user-provided 15-group 307-route list parses in current app");
            System.out.println("OBSERVED supplied playlist channels="+parsed.channelCount()+", routes="+parsed.streamCount()+"; not a playback assertion");
            int hints=0;
            for(LiveCatalog.Group group:parsed.groups)for(LiveCatalog.Channel channel:group.channels)for(LiveCatalog.Stream stream:channel.streams)
                if(UserTelevisionHealth.known(stream.url,UserTelevisionHealth.CHECKED_AT))hints++;
            check(hints==52,"expiring network-prefix hints match actual parsed source URLs");
            check(!UserTelevisionHealth.known(parsed.groups.get(0).channels.get(0).streams.get(0).url,UserTelevisionHealth.CHECKED_AT+8L*86400000),"network-prefix hints cannot become a permanent availability claim");
        }
        System.out.println("ALL PASS CatSubscriptionUpdateChecks: "+checks);
    }
}
