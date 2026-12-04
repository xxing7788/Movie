package com.pilipala.marcomovie;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Pure local lifecycle/filesystem checks. No real providers, television or benchmark claims. */
public final class ResourceLifecycleChecks {
    static int checks;
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;}
    static void registry(){
        ArtworkRequestRegistry<Object> a=new ArtworkRequestRegistry<>(),b=new ArtworkRequestRegistry<>();
        Object first=new Object(),second=new Object();
        ArtworkRequestRegistry.Registration<Object> one=a.register("same",first),two=a.register("same",second);
        check(one.start&&!two.start&&one.flight==two.flight,"same-owner request coalesces");
        a.register("same",first);check(a.complete(one.flight).size()==2,"targets are not duplicated");
        ArtworkRequestRegistry.Registration<Object> old=a.register("same",first);a.clear();
        ArtworkRequestRegistry.Registration<Object> next=a.register("same",second);
        a.release(old.flight);check(a.pendingCount()==1&&a.complete(next.flight).size()==1,"late release cannot remove replacement");
        one=a.register("same",first);b.register("same",second);a.clear();
        check(b.pendingCount()==1,"owner cancellation cannot clear another owner");
        ArtworkRequestRegistry.Registration<Object> low=a.register("low",first);
        a.bind(first,"high");check(a.complete(low.flight).isEmpty()&&!a.isBound(first,"low"),"rebound view rejects old-size work");
        check(a.isBound(first,"high"),"latest binding retained until delivery");
        ArtworkRequestRegistry.Registration<Object> shared=a.register("shared",first);
        a.register("shared",second);
        check(a.unbind(first)&&!a.isBound(first,"shared"),"explicit blank-image unbind releases only that binding");
        List<Object> neighbors=a.complete(shared.flight);
        check(neighbors.size()==1&&neighbors.get(0)==second,"unbind preserves an in-flight neighbor without canceling the shared producer");
        check(!a.unbind(first),"repeated unbind is harmless and does not fabricate ownership");
        for(int i=0;i<10000;i++){ArtworkRequestRegistry.Registration<Object> job=a.register("loop",first);a.release(job.flight);}
        check(a.pendingCount()==0,"ten thousand completion cycles retain no pending entries");
    }
    static void scope()throws Exception{
        ExecutorService pool=Executors.newSingleThreadExecutor();CountDownLatch gate=new CountDownLatch(1),entered=new CountDownLatch(1);
        AtomicInteger completed=new AtomicInteger(),executed=new AtomicInteger();
        try{
            pool.submit(()->{entered.countDown();try{gate.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            check(entered.await(2,TimeUnit.SECONDS),"fixture blocks queue");
            Future<?> pending=RequestScope.submit(pool,executed::incrementAndGet,completed::incrementAndGet);
            check(pending.cancel(true)&&completed.get()==1&&executed.get()==0,"queued cancellation completes cleanup without running body");
            pending.cancel(true);check(completed.get()==1,"cleanup executes once");
            gate.countDown();RequestScope.submit(pool,executed::incrementAndGet,completed::incrementAndGet).get(2,TimeUnit.SECONDS);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(completed.get()<2&&System.nanoTime()<deadline)Thread.sleep(5);
            check(executed.get()==1&&completed.get()==2,"successful work completes cleanup");
            Future<?> failure=RequestScope.submit(pool,()->{throw new IllegalStateException("fixture");},completed::incrementAndGet);
            try{failure.get(2,TimeUnit.SECONDS);throw new AssertionError("failure lost");}catch(ExecutionException expected){check(expected.getCause() instanceof IllegalStateException,"body failure retained");}
            Future<?> harmless=RequestScope.submit(pool,()->{},()->{throw new IllegalStateException("cleanup fixture");});
            harmless.get(2,TimeUnit.SECONDS);check(true,"cleanup exception does not replace successful result");
        }finally{gate.countDown();pool.shutdownNow();}
        AtomicInteger rejected=new AtomicInteger();boolean saw=false;
        try{RequestScope.submit(pool,()->{},rejected::incrementAndGet);}catch(RejectedExecutionException expected){saw=true;}
        check(saw&&rejected.get()==1,"submission rejection also releases ownership");
    }
    static File cacheFile(Path root,int id)throws Exception{
        Path file=root.resolve(String.format(Locale.ROOT,"%032x.img",id));Files.write(file,new byte[1024]);return file.toFile();
    }
    static void disk()throws Exception{
        Path root=Files.createTempDirectory("poster-resource-test"),outside=Files.createTempDirectory("poster-outside-test");
        long now=System.currentTimeMillis();PosterDiskCache cache=new PosterDiskCache(root.toFile(),4*1024,3,10000,false);
        for(int i=0;i<8;i++)cacheFile(root,i).setLastModified(now-900+i);
        File expired=cacheFile(root,20);expired.setLastModified(now-20000);
        Path foreign=root.resolve("config.json");Files.write(foreign,"user data fixture".getBytes("UTF-8"));
        Path folder=root.resolve(String.format(Locale.ROOT,"%032x.img",40));Files.createDirectories(folder);Files.write(folder.resolve("state"),new byte[]{1});
        File external=cacheFile(outside,1);check(!cache.write(external,new byte[200]),"cache cannot publish outside owned folder");
        Path temporary=root.resolve("cache-orphan.tmp");Files.write(temporary,new byte[]{1});temporary.toFile().setLastModified(now-TimeUnit.DAYS.toMillis(2));
        Path freshTemporary=root.resolve("cache-current.tmp");Files.write(freshTemporary,new byte[]{1});
        PosterDiskCache.Stats stats=cache.trim(now);
        check(!expired.exists(),"expired poster removed");
        check(stats.remainingFiles<=3&&stats.remainingBytes<=4096,"post-sweep quota bounds both count and size");
        check(Files.exists(foreign)&&Files.exists(folder.resolve("state"))&&external.exists(),"foreign data and directories untouched");
        check(!Files.exists(temporary)&&Files.exists(freshTemporary),"only old orphaned temporary files removed");
        check(!Files.exists(root.resolve(String.format(Locale.ROOT,"%032x.img",0)))&&Files.exists(root.resolve(String.format(Locale.ROOT,"%032x.img",7))),"oldest posters evicted first");
        File valid=root.resolve(String.format(Locale.ROOT,"%032x.img",60)).toFile();byte[] bytes=new byte[200];Arrays.fill(bytes,(byte)7);
        check(cache.write(valid,bytes)&&Arrays.equals(cache.read(valid),bytes),"normal cache content byte-exact");
        check(!cache.write(valid,new byte[PosterDiskCache.MAX_FILE_BYTES+1]),"oversized cache write rejected");
        check(Arrays.equals(cache.read(valid),bytes),"rejected write leaves previous value intact");
        check(PosterDiskCache.forDirectory(root.toFile())==PosterDiskCache.forDirectory(root.toFile()),"same folder shares maintenance budget");
    }
    public static void main(String[] args)throws Exception{
        registry();scope();disk();System.out.println("ALL PASS ResourceLifecycleChecks: "+checks+"; local fixtures only");
    }
}
