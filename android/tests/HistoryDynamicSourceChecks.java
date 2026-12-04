package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;

/** Synthetic history + loopback Spider HTTP fixtures only; no subscription or TV access. */
public final class HistoryDynamicSourceChecks {
    private static int checks;
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
        System.out.println("PASS " + name);
    }
    private static WatchHistory.Entry entry(String site, String id, String title, String year,
            long time, int position, String episode) {
        WatchHistory.Entry e=new WatchHistory.Entry();
        e.site=site;e.id=id;e.title=title;e.year=year;e.poster="";e.line="fixture-line";
        e.updated=time;e.position=position;e.duration=100000;e.episode=episode;e.index=0;
        return e;
    }
    private static String json(WatchHistory.Entry... entries) throws Exception {
        JSONArray array=new JSONArray();for(WatchHistory.Entry e:entries)array.put(e.json());
        return array.toString();
    }
    private static void history() throws Exception {
        WatchHistory.setCorrupted(false);
        WatchHistory.Entry old=entry("a","id-a","测试影片","2024",10,80000,"第1集");
        WatchHistory.Entry recent=entry("b","id-b"," 测试影片 ","2024",20,12000,"第2集");
        List<WatchHistory.Entry> raw=WatchHistory.read(json(old,recent));
        List<WatchHistory.Entry> grouped=WatchHistory.grouped(raw);
        check(raw.size()==2 && grouped.size()==1,"cross-source same film becomes one display card without deleting originals");
        check(grouped.get(0).site.equals("b") && grouped.get(0).position==12000
                && grouped.get(0).episode.equals("第2集"),"latest complete bookmark wins, not maximum progress from another episode");
        check(grouped.get(0).sourceEntries().size()==2,"all source bookmarks retained for deletion and resume");
        check(raw.get(0).variants.isEmpty() && raw.get(1).variants.isEmpty(),"grouping never mutates stored entries");
        check(WatchHistory.cloneEntry(recent).year.equals("2024"),"year survives async storage snapshot");
        check(WatchHistory.read(json(old)).get(0).year.equals("2024"),"year round trips in history JSON");
        check(WatchHistory.grouped(Arrays.asList(old,entry("c","c","测试影片","2025",30,5,"正片"))).size()==2,
                "same-name remakes with different years never merge");
        check(WatchHistory.grouped(Arrays.asList(old,entry("c","c","测试影片","",30,5,"正片"))).size()==2,
                "unknown year is not guessed to match a known remake");
        check(WatchHistory.grouped(Arrays.asList(entry("a","1","剧集第一季","",1,1,"第1集"),
                entry("b","2","剧集第二季","",2,2,"第1集"))).size()==2,"different seasons remain separate");
        check(WatchHistory.grouped(Arrays.asList(entry("a","1","影片","",1,1,"正片"),
                entry("b","2","影片2","",2,2,"正片"))).size()==2,"sequels remain separate");
        check(WatchHistory.grouped(Arrays.asList(entry("a","1","ＡＢＣ 电影","",1,1,"正片"),
                entry("b","2","ABC电影","",2,2,"正片"))).size()==1,"full-width and spacing normalize conservatively");
        check(WatchHistory.grouped(Arrays.asList(entry("a","1","","",1,1,"正片"),
                entry("b","2","","",2,2,"正片"))).size()==2,"missing titles never merge unrelated films");
        WatchHistory.Entry duplicate=entry("a","id-a","测试影片","2024",40,3000,"第3集");
        check(WatchHistory.read(json(old,duplicate)).get(0).position==3000,"newest duplicate source key wins even when serialized later");
        WatchHistory.Entry other=entry("c","other","另一部影片","2024",15,7000,"正片");
        List<WatchHistory.Entry> after=WatchHistory.read(WatchHistory.remove(json(old,recent,other),old.key()));
        check(after.size()==1 && after.get(0).id.equals("other"),"removing grouped film removes all its source variants only");
        JSONObject tombstones=new JSONObject(CloudSync.Tombstones.recordHistoryClear("",grouped,100));
        check(tombstones.optLong("hist:"+old.key())==100 && tombstones.optLong("hist:"+recent.key())==100,
                "group deletion tombstones every source so cloud sync cannot resurrect duplicates");
        check(WatchHistory.validateBackupJson(json(old,recent))!=null && WatchHistory.read(json(old,recent)).size()==2,
                "backups retain original independent source positions");
        check(WatchHistory.remove("[invalid",old.key()).equals("[invalid"),"corrupt history stays protected");
        WatchHistory.setCorrupted(false);
    }
    private static void spider() throws Exception {
        AtomicInteger details=new AtomicInteger(), plays=new AtomicInteger();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/fixture/",exchange->{
            String action=exchange.getRequestURI().getPath();
            byte[] input=new byte[4096];int count=exchange.getRequestBody().read(input);
            try {
                JSONObject body=new JSONObject(count>0?new String(input,0,count,StandardCharsets.UTF_8):"{}");
                String response;
                if(action.endsWith("category")) {
                    String id=body.optString("t");
                    if(id.equals("parent"))response="{\"list\":[]}";
                    else response="{\"data\":{\"list\":[{\"vod_id\":\"fresh-child\",\"vod_name\":\"fixture film\"}]}}";
                } else if(action.endsWith("detail")) {
                    int version=details.incrementAndGet();
                    response="{\"list\":[{\"vod_id\":\"film\",\"vod_name\":\"fixture film\",\"vod_play_from\":\"fixture\",\"vod_play_url\":\"正片$opaque-"+version+"\"}]}";
                } else if(action.endsWith("play")) {
                    plays.incrementAndGet();
                    response=new JSONObject().put("url","http://127.0.0.1/fixture-media.m3u8?v="+plays.get())
                            .put("header",new JSONObject().put("Referer","https://fixture.invalid/")
                                    .put("User-Agent","fixture-agent").toString()).toString();
                } else response="{\"list\":[]}";
                byte[] output=response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,output.length);exchange.getResponseBody().write(output);
            } catch(Exception e) {throw new RuntimeException(e);} finally {exchange.close();}
        });
        server.start();
        try {
            Cms.Site site=new Cms.Site();site.key="fixture-spider";site.type=5;
            site.api="http://127.0.0.1:"+server.getAddress().getPort()+"/fixture";
            SpiderHttpEngine engine=new SpiderHttpEngine(site);
            Cms.Listing listing=Cms.listing(engine.category("parent|child",1));
            check(listing.videos.size()==1 && listing.videos.get(0).id.equals("fresh-child"),
                    "empty parent followed by populated wrapped child returns child, not initial empty payload");
            String first=engine.detail("film"),second=engine.detail("film");
            check(!first.equals(second) && details.get()==2,"details are obtained dynamically from the source");
            Cms.Episode ep=new Cms.Episode();ep.name="正片";ep.url="opaque-2";
            JSONObject player=new JSONObject(engine.player("fixture",ep.url));
            Cms.Episode resolved=MediaOptions.episode(site,ep,player);
            check(resolved.headers.get("Referer").equals("https://fixture.invalid/"),"JSON-string Referer survives Spider HTTP play response");
            check(resolved.headers.get("User-Agent").equals("fixture-agent"),"JSON-string User-Agent survives to media options");
            check(player.optInt("parse",-1)==0,"missing parse keeps direct-stream semantics");
            check(!engine.player("fixture",ep.url).equals(player.toString()) && plays.get()==2,
                    "repeated playback obtains fresh signed address instead of cached URL");
            RequestScope scope=new RequestScope();
            scope.call(()->{engine.detail("film");check(scope.connections.isEmpty(),"successful HTTP request detaches cancellation socket");return null;});
            scope.cancel();
            int before=details.get();boolean stopped=false;
            try {scope.call(()->engine.detail("film"));}catch(java.io.InterruptedIOException expected){stopped=true;}
            check(stopped&&details.get()==before,"cancelled scope cannot start another source request");
        } finally {server.stop(0);}
        for(int type:new int[]{3,4,5}) {Cms.Site s=new Cms.Site();s.type=type;s.api="https://fixture.invalid";
            check(DynamicSourcePolicy.freshDetail(s),"dynamic source type "+type+" bypasses persistent episode cache");}
        Cms.Site cat=new Cms.Site();cat.api="catpaw://"+String.join("",Collections.nCopies(64,"a"))+"/api";
        check(DynamicSourcePolicy.freshDetail(cat),"CatPaw logical source uses fresh detail policy");
        Cms.Site cms=new Cms.Site();cms.type=1;cms.api="https://fixture.invalid/api";
        check(!DynamicSourcePolicy.freshDetail(cms),"ordinary CMS keeps existing cache policy");
        String address=CatPawEngine.queryAddress(cat.api+"?pg=1&wd=old&source=fixture","pg","2","wd","新片 & 测试");
        check(address.contains("pg=2")&&!address.contains("pg=1")&&!address.contains("wd=old"),"CatPaw replaces stale action parameters instead of appending duplicates");
        check(address.contains("source=fixture")&&address.contains("%26"),"CatPaw preserves source selectors and escapes user query values");
    }
    public static void main(String[] args) throws Exception {
        history();spider();System.out.println("ALL PASS HistoryDynamicSourceChecks: "+checks+" checks; no TV or real subscription access");
    }
}
