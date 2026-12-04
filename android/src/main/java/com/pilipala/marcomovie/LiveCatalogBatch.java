package com.pilipala.marcomovie;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** All configured directories, at most six unconsumed child requests per load.
 * Separate finite HTTP and backend lanes prevent a plugin ignoring cancellation
 * from occupying every ordinary IPTV fetch worker. */
final class LiveCatalogBatch {
    interface Loader { LiveCatalog.Catalog load(LiveCatalog.Source source) throws Exception; }
    static final class Result {
        final List<LiveQualityPolicy.NamedCatalog> loaded;
        final int failed;
        final Exception first;
        Result(List<LiveQualityPolicy.NamedCatalog> loaded,int failed,Exception first){this.loaded=loaded;this.failed=failed;this.first=first;}
    }
    private static final ThreadPoolExecutor WORK = workers("live-http-catalog");
    private static final ThreadPoolExecutor BACKENDS = workers("live-backend-catalog");
    private static ThreadPoolExecutor workers(String name){ThreadPoolExecutor pool=new ThreadPoolExecutor(6,6,30,TimeUnit.SECONDS,new ArrayBlockingQueue<Runnable>(24),task->{Thread t=new Thread(task,name);t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());pool.allowCoreThreadTimeOut(true);return pool;}
    private interface Lane {ExecutorService target(LiveCatalog.Source source);}
    private static boolean backend(LiveCatalog.Source source){String url=source.url==null?"":source.url;return source.plugin!=null||source.isLocalProxy()||url.startsWith("catpaw://")||source.inline!=null&&source.origin!=null&&source.origin.startsWith("catpaw://")||url.startsWith(com.pilipala.emby.EmbyLibrary.LIVE_CATALOG_PREFIX);}
    private static final class Slot {final int index;final long end;Slot(int i,long end){index=i;this.end=end;}}
    private static LiveCatalog.Catalog completed(Future<LiveCatalog.Catalog> task)throws Exception{LiveCatalog.Catalog value=task.get();if(value==null||value.channelCount()==0)throw new IOException("直播目录没有有效频道");return value;}
    static Result load(List<LiveCatalog.Source> sources,Loader loader)throws Exception{return load(sources,loader,source->backend(source)?BACKENDS:WORK,6,8500);}
    static Result load(List<LiveCatalog.Source> sources,Loader loader,ExecutorService executor,int parallel,long timeoutMs)throws Exception{
        return load(sources,loader,source->executor,parallel,timeoutMs);
    }
    private static Result load(List<LiveCatalog.Source> sources,Loader loader,Lane lane,int parallel,long timeoutMs)throws Exception{
        RequestScope.checkCurrent();
        LiveCatalog.Catalog[] values=new LiveCatalog.Catalog[sources.size()];
        Map<Future<LiveCatalog.Catalog>,Slot> pending=new IdentityHashMap<>();
        int next=0,failed=0;Exception first=null;
        try(ScopedCompletionRace<LiveCatalog.Catalog> group=new ScopedCompletionRace<>(WORK,parallel)){
            while(next<sources.size()||!pending.isEmpty()){
                RequestScope.checkCurrent();
                if(group.isClosed())throw new IOException("直播目录请求已取消");
                while(next<sources.size()&&pending.size()<parallel){
                    RequestScope.checkCurrent();
                    int index=next++;
                    try{
                        LiveCatalog.Source source=sources.get(index).copy();
                        source.timeoutMs=Math.min(source.timeoutMs,8000);
                        Future<LiveCatalog.Catalog> task=group.submitOn(lane.target(source),()->{RequestScope.checkCurrent();LiveCatalog.Catalog result=loader.load(source);RequestScope.checkCurrent();return result;});
                        pending.put(task,new Slot(index,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)));
                    }catch(Exception error){failed++;if(first==null)first=error;}
                }
                if(pending.isEmpty())continue;
                long deadline=Long.MAX_VALUE;for(Slot slot:pending.values())deadline=Math.min(deadline,slot.end);
                Future<LiveCatalog.Catalog> done=group.poll(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
                if(done!=null){Slot slot=pending.remove(done);if(slot!=null){try{values[slot.index]=completed(done);}catch(Exception error){failed++;if(first==null)first=error;}}}
                long now=System.nanoTime();Iterator<Map.Entry<Future<LiveCatalog.Catalog>,Slot>> it=pending.entrySet().iterator();
                while(it.hasNext()){
                    Map.Entry<Future<LiveCatalog.Catalog>,Slot> entry=it.next();Slot slot=entry.getValue();
                    if(now>=slot.end){
                        Future<LiveCatalog.Catalog> expired=entry.getKey();it.remove();boolean ready=expired.isDone();group.discard(expired);
                        if(ready){try{values[slot.index]=completed(expired);}catch(Exception error){failed++;if(first==null)first=error;}}
                        else{failed++;if(first==null)first=new java.net.SocketTimeoutException("直播目录读取超时");}
                    }
                }
            }
        }
        RequestScope.checkCurrent();
        List<LiveQualityPolicy.NamedCatalog> loaded=new ArrayList<>();
        for(int i=0;i<values.length;i++)if(values[i]!=null)loaded.add(new LiveQualityPolicy.NamedCatalog(sources.get(i).name,values[i]));
        if(loaded.isEmpty()){if(first!=null)throw first;throw new IOException("未能从任何直播源读取到有效频道");}
        return new Result(loaded,failed,first);
    }
}
