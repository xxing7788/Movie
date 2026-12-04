package com.pilipala.marcomovie;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.*;

/** Deterministic offline regressions; no plugin execution, account access or device. */
public final class GeneralBugChecks {
    static int checks;
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }
    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "all" : args[0];
        if (mode.equals("all") || mode.equals("search-listener")) searchListener();
        if (mode.equals("all") || mode.equals("search-empty")) searchEmpty();
        if (mode.equals("all")) { searchRecovery(); cacheIdentity(); cacheFiles(); merge(); }
        if (mode.equals("all") || mode.equals("config-delete")) configDelete();
        if (mode.equals("all") || mode.equals("config-reentrant")) configReentrant();
        System.out.println("PASS GeneralBugChecks (" + checks + " checks)");
    }
    static Cms.Site site(String key) {
        Cms.Site s = new Cms.Site(); s.key=key;s.name=key;s.api="https://fixture.invalid/api";s.type=1;return s;
    }
    static void searchListener() throws Exception {
        CountDownLatch next = new CountDownLatch(1);
        SearchCoordinator search = new SearchCoordinator((s,q)->Collections.emptyList(), (s,v,o)->{
            if (s.key.equals("first")) throw new IllegalStateException("synthetic callback failure");
            next.countDown();
        }, 3000, 5000, 24, 1);
        try {
            search.start(Arrays.asList(site("first"),site("second")),"synthetic");
            check(next.await(1500,TimeUnit.MILLISECONDS),"listener failure must not stall subsequent sources");
        } finally { search.close(); }
    }
    static void searchEmpty() {
        SearchCoordinator search = new SearchCoordinator((s,q)->Collections.emptyList(),(s,v,o)->{});
        try {
            search.start(Collections.emptyList(),"empty");
            boolean rejected=false;
            try { search.start(Collections.singletonList(site("new")),"another"); }
            catch (IllegalStateException expected) { rejected=true; }
            check(rejected,"empty search session cannot be started twice");
        } finally { search.close(); }
    }
    static void searchRecovery() throws Exception {
        CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1), timedOut=new CountDownLatch(1);
        Cms.Site nativeSite=site("general-wedged-native");nativeSite.api="csp_Fixture";nativeSite.type=3;
        SearchCoordinator search=new SearchCoordinator((s,q)->{
            entered.countDown();
            while(release.getCount()>0)try{release.await();}catch(InterruptedException ignored){}
            return Collections.emptyList();
        },(s,v,o)->{if(o==SearchCoordinator.Outcome.TIMEOUT)timedOut.countDown();},100,3000);
        try {
            search.start(Collections.singletonList(nativeSite),"synthetic");
            check(entered.await(1,TimeUnit.SECONDS),"native fixture started");
            check(timedOut.await(1,TimeUnit.SECONDS),"native fixture timed out");
            check(SearchCoordinator.isSiteWedged(nativeSite.key),"running timed-out source isolated");
            release.countDown();
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(SearchCoordinator.isSiteWedged(nativeSite.key)&&System.nanoTime()<end)Thread.sleep(1);
            check(!SearchCoordinator.isSiteWedged(nativeSite.key),"completed native source leaves isolation");
        } finally {release.countDown();search.close();}
    }
    static void cacheIdentity() throws Exception {
        Cms.Config one = new Cms.Config();one.origin="https://one.invalid/config";one.raw="one";one.spider="a.jar";
        Cms.Config two = new Cms.Config();two.origin="https://two.invalid/config";two.raw="two";two.spider="a.jar";
        Cms.Site s=site("same");s.ext="ext-one";
        String first=DetailCacheIdentity.key(one,s,"123");
        check(!first.equals(DetailCacheIdentity.key(two,s,"123")),"different subscriptions do not share details");
        one.raw="updated";check(!first.equals(DetailCacheIdentity.key(one,s,"123")),"changed subscription invalidates details");one.raw="one";
        s.api="https://other.invalid/api";check(!first.equals(DetailCacheIdentity.key(one,s,"123")),"effective API affects details");s.api="https://fixture.invalid/api";
        s.headers.put("Authorization","synthetic-one");String account=DetailCacheIdentity.key(one,s,"123");
        s.headers.put("Authorization","synthetic-two");check(!account.equals(DetailCacheIdentity.key(one,s,"123")),"different account headers isolate details");
        s.headers.clear();s.headers.put("X-B","b");s.headers.put("X-A","a");String ordered=DetailCacheIdentity.key(one,s,"123");
        s.headers.clear();s.headers.put("x-a","a");s.headers.put("x-b","b");check(ordered.equals(DetailCacheIdentity.key(one,s,"123")),"header case and insertion order are stable");
        check(first.matches("[0-9a-f]{64}"),"cache filename contains only a digest");
    }
    static void cacheFiles() throws Exception {
        Path root=Files.createTempDirectory("mm-general-cache-");File file=root.resolve("cache.bin").toFile();
        byte[] a=new byte[10000],b=new byte[10000];Arrays.fill(a,(byte)1);Arrays.fill(b,(byte)2);
        try {
            check(BoundedFileCache.write(file,a,20000),"atomic cache write succeeds");
            check(Arrays.equals(a,BoundedFileCache.read(file,20000,100000,System.currentTimeMillis())),"cache roundtrip");
            check(!BoundedFileCache.write(file,b,100),"oversized cache writes rejected");
            check(Arrays.equals(a,Files.readAllBytes(file.toPath())),"rejected write retains prior cache");
            check(BoundedFileCache.read(file,100,100000,System.currentTimeMillis())==null,"oversized cache read rejected");
            check(BoundedFileCache.read(file,20000,1,System.currentTimeMillis()+5000)==null,"expired cache rejected");
            check(BoundedFileCache.read(file,20000,10000,file.lastModified()-1)==null,"future timestamp rejected");
            AtomicReference<Throwable> failure=new AtomicReference<>();
            Thread writer=new Thread(()->{try{for(int i=0;i<50;i++)BoundedFileCache.write(file,(i&1)==0?b:a,20000);}catch(Throwable t){failure.set(t);}});
            writer.start();
            for(int i=0;i<300;i++){
                byte[] bytes=BoundedFileCache.read(file,20000,100000,System.currentTimeMillis());
                if(bytes!=null&&!Arrays.equals(a,bytes)&&!Arrays.equals(b,bytes))failure.set(new AssertionError("partial visible cache"));
            }
            writer.join(3000);check(!writer.isAlive()&&failure.get()==null,"concurrent readers never observe partial JPEG or JSON");
            Thread.currentThread().interrupt();boolean cancelled=BoundedFileCache.write(file,a,20000);Thread.interrupted();
            check(!cancelled,"cancelled operation does not publish a cache file");
            File directory=root.resolve("directory").toFile();directory.mkdir();Files.write(directory.toPath().resolve("keep"),new byte[]{1});
            check(!BoundedFileCache.write(directory,a,20000)&&directory.isDirectory(),"cache replacement never deletes directories");
            check(Arrays.stream(root.toFile().listFiles()).noneMatch(f->f.getName().endsWith(".tmp")),"temporary files cleaned");
        } finally { remove(root); }
    }
    static void merge() throws Exception {
        String baseRaw="{\"spider\":\"./old.jar\",\"sites\":[{\"key\":\"old\",\"type\":3,\"api\":\"csp_Shared\",\"ext\":\"old\"}]}";
        String incomingRaw="{\"spider\":\"./new.jar\",\"sites\":[{\"key\":\"new\",\"name\":\"New\",\"type\":3,\"api\":\"csp_Shared\",\"group\":\"G\",\"searchable\":0,\"playUrl\":\"./parse?url=\",\"headers\":{\"X-Fixture\":\"v\"},\"ext\":\"./rule.json\",\"filterable\":1,\"custom\":{\"flag\":true}}]}";
        Cms.Config base=Cms.parseConfig(baseRaw,"https://base.invalid/config.json");
        Cms.Config incoming=Cms.parseConfig(incomingRaw,"https://incoming.invalid/pack/config.json");
        check(SubscriptionMerge.preferredSite(incoming).equals("new"),"merge selects imported source instead of injected built-in");
        String merged=SubscriptionMerge.merge(base,incoming);JSONObject raw=new JSONObject(merged);JSONArray sites=raw.getJSONArray("sites");
        check(sites.length()==2,"same API with different key or ext must not delete existing source");
        JSONObject added=sites.getJSONObject(1);
        check(added.getInt("filterable")==1&&added.getJSONObject("custom").getBoolean("flag"),"unknown plugin capabilities retained");
        check(added.getJSONObject("headers").getString("X-Fixture").equals("v"),"merge retains request headers");
        check(added.getString("playUrl").equals("https://incoming.invalid/pack/parse?url="),"parser keeps incoming base URL");
        check(added.getString("jar").equals("https://incoming.invalid/pack/new.jar"),"new CSP keeps its own global spider as site jar");
        check(added.getString("ext").equals("https://incoming.invalid/pack/rule.json"),"extension keeps incoming base URL");
        check(added.getString("group").equals("G")&&added.getInt("searchable")==0,"source group and search flags retained");
        check(base.raw.equals(baseRaw),"merge does not mutate original raw configuration");
        Cms.Config reparsed=Cms.parseConfig(merged,base.origin);int gold=0;for(Cms.Site s:reparsed.sites)if(GoldEngine.isGold(s))gold++;
        check(gold==1,"virtual built-in source is not duplicated into imported raw sites");
        Cms.Config array=Cms.parseConfig("[{\"key\":\"array\",\"api\":\"https://array.invalid/api\"}]","https://array.invalid/config");
        check(new JSONObject(SubscriptionMerge.merge(array,incoming)).getJSONArray("sites").length()==2,"array-style base supports merge without overwrite");
        Cms.Config single=Cms.parseConfig("{\"key\":\"single\",\"api\":\"https://single.invalid/api\",\"customFlag\":9}","https://single.invalid/config");
        JSONArray singleResult=new JSONObject(SubscriptionMerge.merge(base,single)).getJSONArray("sites");
        check(singleResult.getJSONObject(1).optInt("customFlag")==9,"single-source JSON retains custom fields");
        JSONObject stringSource=new JSONObject().put("key","string-header").put("api","csp_String")
                .put("type",3).put("headers",new JSONObject().put("X-Custom","keep").toString());
        Cms.Config stringHeaders=Cms.parseConfig(new JSONObject().put("sites",new JSONArray().put(stringSource)).toString(),"https://string.invalid/config");
        JSONObject stringMerged=new JSONObject(SubscriptionMerge.merge(base,stringHeaders)).getJSONArray("sites").getJSONObject(1);
        check(stringMerged.opt("headers") instanceof String && stringMerged.getString("headers").contains("X-Custom"),"JSON-encoded header strings retain type and custom values");
        Cms.Config replacement=Cms.parseConfig("{\"sites\":[{\"key\":\"old\",\"api\":\"https://replace.invalid/api\"}]}","https://replace.invalid/config");
        check(new JSONObject(SubscriptionMerge.merge(base,replacement)).getJSONArray("sites").length()==1,"same-key import replaces rather than duplicates");
    }
    static void configDelete() throws Exception {
        Path root=Files.createTempDirectory("mm-general-delete-");Path target=root.resolve("config.json");Files.createDirectory(target);Files.write(target.resolve("keep"),new byte[]{1});
        try {
            ConfigStore store=new ConfigStore(root.toFile());boolean rejected=false;
            try{store.deleteSequenced();}catch(IOException expected){rejected=true;}
            check(rejected&&Files.exists(target.resolve("keep")),"config delete failure must be reported without erasing original state");
        } finally {remove(root);}
    }
    static void configReentrant() throws Exception {
        Path root=Files.createTempDirectory("mm-general-sequence-");
        try {
            ConfigStore store=new ConfigStore(root.toFile());
            Future<?> write=ConfigStore.WRITE_EXECUTOR.submit(()->{store.writeSequenced("{\"sites\":[]}",new ConfigStore.PointerSnapshot("origin","site"));return null;});
            boolean completed=false;
            try{write.get(1500,TimeUnit.MILLISECONDS);completed=true;}catch(TimeoutException timeout){write.cancel(true);}
            check(completed,"config writer must not wait for itself");
            check(Files.isRegularFile(root.resolve("config.json")),"reentrant config write persisted");
            Future<?> delete=ConfigStore.WRITE_EXECUTOR.submit(()->{store.deleteSequenced();return null;});
            delete.get(1500,TimeUnit.MILLISECONDS);check(!Files.exists(root.resolve("config.json")),"reentrant config delete completes");
        } finally {remove(root);}
    }
    static void remove(Path root) throws IOException {
        try(java.util.stream.Stream<Path> paths=Files.walk(root)){paths.sorted(Comparator.reverseOrder()).forEach(p->{try{Files.deleteIfExists(p);}catch(IOException ignored){}});}
    }
}
