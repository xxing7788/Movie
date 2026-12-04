package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawHost;
import java.io.*;
import java.util.*;
import org.json.*;

/** Read live metadata from already imported bundles; no saved-config rewrite or invented channels. */
final class CatPawLiveCatalog {
    private static final Map<Cms.Config,Snapshot> CACHE=Collections.synchronizedMap(new WeakHashMap<>());
    private static final class Snapshot {
        final long time=android.os.SystemClock.elapsedRealtime();final int epoch;final List<LiveCatalog.Source> sources;
        Snapshot(int epoch,List<LiveCatalog.Source> sources){this.epoch=epoch;this.sources=sources;}
    }
    static boolean prepare(MainActivity a,Runnable ready) {
        if(a.config==null||!CatPawSettings.available(a))return false;
        Snapshot previous=CACHE.get(a.config);
        if(previous!=null&&previous.epoch==a.engineEpoch&&android.os.SystemClock.elapsedRealtime()-previous.time<120000)return false;
        final Cms.Config config=a.config;final int epoch=a.engineEpoch;
        final MainActivity.Screen page=a.current;
        // Do not hold the user's normal TV channels hostage to a slow/unavailable
        // plugin. Start after the live page has rendered and bind cancellation to it.
        CACHE.put(config,new Snapshot(epoch,Collections.emptyList()));
        a.ui.post(()->{
            if(a.config!=config||a.current!=page||a.isDestroyed())return;
            a.submitPage(()->{
                try {
                    List<LiveCatalog.Source> sources=discover(a,config);
                    a.ui.post(()->{
                        if(a.config!=config||a.engineEpoch!=epoch||a.isDestroyed())return;
                        CACHE.put(config,new Snapshot(epoch,sources));
                        if(!sources.isEmpty()&&a.current==page&&a.player==null)ready.run();
                    });
                }catch(Exception cancelled){/* Navigation cancellation is not a source failure. */}
            });
        });return false;
    }
    static List<LiveCatalog.Source> cached(Cms.Config config) {
        Snapshot snapshot=CACHE.get(config);return snapshot==null?Collections.emptyList():snapshot.sources;
    }
    static String read(CatPawHost host,String address)throws Exception {
        return host.read(address,new CatPawHost.ConnectionObserver(){
            public void opened(java.net.HttpURLConnection c)throws IOException{RequestScope.attach(c);}
            public void closed(java.net.HttpURLConnection c){RequestScope.detach(c);}
        });
    }
    private static List<LiveCatalog.Source> discover(MainActivity a,Cms.Config config)throws Exception {
        List<LiveCatalog.Source> result=new ArrayList<>();Set<String> hashes=new LinkedHashSet<>();
        for(Cms.Site site:config.sites){String h=CatSubscriptionUpdate.hash(site.api);
            if(!h.isEmpty()&&new File(a.getFilesDir(),"catpaw/"+h+"/index.cjs").isFile())hashes.add(h);}
        CatPawHost host=new CatPawHost(a);int count=0;
        for(String hash:hashes) {
            RequestScope.checkCurrent();if(++count>6)break;
            String origin="catpaw://"+hash+"/t4";
            try {
                String metadata=read(host,origin);
                List<LiveCatalog.Source> sources=LiveCatalog.sources(metadata,origin);
                if(!sources.isEmpty()){result.addAll(sources);continue;}
                String raw=read(host,"catpaw://"+hash+"/_live");
                sources=declared(raw,origin);
                if(!sources.isEmpty()){result.addAll(sources);continue;}
                LiveCatalog.Catalog channels=LiveCatalog.parse(raw,origin,null);
                if(channels.channelCount()>0){
                    LiveCatalog.Source source=new LiveCatalog.Source();source.name="猫源电视直播";
                    source.url="catpaw-live://"+hash;source.origin=origin;source.inline=raw;result.add(source);
                }
            }catch(InterruptedIOException interrupted){throw interrupted;}
            catch(Exception unavailable){RequestScope.checkCurrent();/* One unavailable bundle cannot hide the other lists. */}
        }
        return result;
    }
    private static List<LiveCatalog.Source> declared(String raw,String origin)throws Exception {
        if(raw.trim().startsWith("{")) {
            JSONObject object=new JSONObject(raw);
            if(object.has("lives"))return LiveCatalog.sources(raw,origin);
        }
        return Collections.emptyList();
    }
    static String materialize(CatPawHost host,String raw)throws Exception {
        if(raw.trim().startsWith("{")||raw.trim().startsWith("["))return resolve(host,new JSONTokener(raw).nextValue()).toString();
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("catpaw://[a-f0-9]{64}/[^\\s\\\"<>,'\\\\]+").matcher(raw);
        StringBuffer result=new StringBuffer();while(m.find())m.appendReplacement(result,java.util.regex.Matcher.quoteReplacement(host.resolve(m.group())));m.appendTail(result);return result.toString();
    }
    private static Object resolve(CatPawHost host,Object value)throws Exception {
        if(value instanceof String&&((String)value).startsWith("catpaw://"))return host.resolve((String)value);
        if(value instanceof JSONObject){JSONObject j=(JSONObject)value;Iterator<String> keys=j.keys();while(keys.hasNext()){String key=keys.next();j.put(key,resolve(host,j.opt(key)));}}
        if(value instanceof JSONArray){JSONArray j=(JSONArray)value;for(int i=0;i<j.length();i++)j.put(i,resolve(host,j.opt(i)));}
        return value;
    }
}
