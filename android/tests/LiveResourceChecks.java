package com.pilipala.marcomovie;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.sun.net.httpserver.*;
import java.nio.charset.StandardCharsets;

/** Real cache/group/LiveCatalogBatch, synthetic loaders and real catalogue parser.
 * No Android UI, provider, account or TV. */
public final class LiveResourceChecks {
    static int checks;
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
    static void await(Callable<Boolean> condition)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!condition.call()&&System.nanoTime()<until)Thread.sleep(5);if(!condition.call())throw new AssertionError("timed out");}
    static void ignoreInterrupt(CountDownLatch latch){for(;;)try{latch.await();return;}catch(InterruptedException ignored){}}
    static ThreadPoolExecutor pool(int n,int queue){ThreadPoolExecutor pool=new ThreadPoolExecutor(n,n,50,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<Runnable>(queue),task->{Thread t=new Thread(task,"live-synthetic-worker");t.setDaemon(true);return t;});pool.allowCoreThreadTimeOut(true);return pool;}
    static List<LiveCatalog.Source> sources(int count){List<LiveCatalog.Source> out=new ArrayList<>();for(int i=0;i<count;i++){LiveCatalog.Source source=new LiveCatalog.Source();source.name="source-"+i;source.url="http://127.0.0.1/fixture-"+i;source.headers.put("X-Fixture","synthetic");out.add(source);}return out;}
    static LiveCatalog.Catalog catalog(LiveCatalog.Source source)throws Exception{return LiveCatalog.parse(source.name+",http://127.0.0.1/stream.m3u8",source.url,source.headers);}

    static void cache()throws Exception{
        LiveCatalogCache<String> cache=new LiveCatalogCache<>(2,5000);LiveCatalogCache.Owner a=new LiveCatalogCache.Owner(),b=new LiveCatalogCache.Owner();
        Object sameEqualsA=new Object(){@Override public int hashCode(){return 0;}@Override public boolean equals(Object other){return true;}},sameEqualsB=new Object(){@Override public int hashCode(){return 0;}@Override public boolean equals(Object other){return true;}};
        check(a.contextId(sameEqualsA)==a.contextId(sameEqualsA),"same configuration object keeps a stable weak identity namespace");
        check(a.contextId(sameEqualsA)!=a.contextId(sameEqualsB),"distinct configurations never share namespace because of equal/hashCode collisions");
        try(LiveCatalogCache<String>.Ticket one=cache.open(a,"same");LiveCatalogCache<String>.Ticket two=cache.open(b,"same")){
            check(one.commit("normal",()->true)&&two.commit("private",()->true),"separate live owners can cache the same selector independently");check(one.get().equals("normal")&&two.get().equals("private"),"opaque owner identity prevents cross-Activity/private cache reuse");
        }
        try(LiveCatalogCache<String>.Ticket ticket=cache.open(a,"refused")){check(!ticket.commit("bad",()->false)&&ticket.get()==null,"invalid configuration guard cannot populate live cache");}
        try(LiveCatalogCache<String>.Ticket ticket=cache.open(a,"new")){ticket.commit("new",()->true);check(cache.size()==2,"live cache retains finite LRU entry count");}
        LiveCatalogCache<String> expiring=new LiveCatalogCache<>(1,10);try(LiveCatalogCache<String>.Ticket ticket=expiring.open(b,"ttl")){ticket.commit("value",()->true);Thread.sleep(30);check(ticket.get()==null,"live cache expires by configured TTL");}
        RequestScope owner=new RequestScope();AtomicReference<LiveCatalogCache<String>.Ticket> pending=new AtomicReference<>();
        owner.call(()->{pending.set(cache.open(a,"late"));check(owner.cancelListeners.size()==1,"cache ticket attaches one parent cancellation hook");return null;});owner.cancel();
        check(!pending.get().commit("late",()->true)&&cache.requests()==0&&owner.cancelListeners.isEmpty(),"parent cancel revokes ticket and prevents a late live-cache commit");
        RequestScope another=new RequestScope();AtomicBoolean unlocked=new AtomicBoolean();another.call(()->{cache.open(a,"clear");RequestScope.onCancel(()->{Thread reader=new Thread(()->{cache.size();unlocked.set(true);});reader.start();try{reader.join(500);}catch(InterruptedException ignored){}});return null;});cache.clear();check(another.cancelled&&unlocked.get(),"cache invalidation cancels parents outside the cache monitor");
        LiveCatalogCache<String>.Ticket old=cache.open(a,"clear-race");cache.clear();check(!old.commit("old",()->true),"cache clear revokes pre-clear tickets even when selector is unchanged");old.close();
        try(LiveCatalogCache<String>.Ticket keep=cache.open(b,"keep")){keep.commit("keep",()->true);cache.closeOwner(a);check(keep.get().equals("keep"),"destroying one live owner preserves another owner's cache");}
        try(LiveCatalogCache<String>.Ticket closed=cache.open(a,"closed")){check(!closed.commit("bad",()->true),"destroyed Activity owner cannot refill cache");}
        RequestScope normal=new RequestScope();normal.call(()->{try(LiveCatalogCache<String>.Ticket ticket=cache.open(b,"ordinary")){ticket.commit("ok",()->true);}check(normal.cancelListeners.isEmpty()&&!normal.cancelled,"normal cache completion detaches hook without canceling its parent");return null;});
        for(int i=0;i<100;i++){LiveCatalogCache<String> raced=new LiveCatalogCache<>();LiveCatalogCache.Owner token=new LiveCatalogCache.Owner();RequestScope scope=new RequestScope();LiveCatalogCache<String>.Ticket ticket=scope.call(()->raced.open(token,"race"));Thread writer=new Thread(()->ticket.commit("value",()->true));writer.start();scope.cancel();writer.join();check(!ticket.commit("after",()->true),"post-cancel commit remains revoked in schedule "+i);ticket.close();}
        check(cache.requests()==0,"all live ticket ownership released after terminal paths");
    }
    static void discard()throws Exception{
        ThreadPoolExecutor executor=pool(2,4);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AtomicReference<RequestScope> scoped=new AtomicReference<>();
        try(ScopedCompletionRace<String> group=new ScopedCompletionRace<>(executor,2)){
            Future<String> slow=group.submit(()->{scoped.set(RequestScope.current());entered.countDown();ignoreInterrupt(release);return "late";});entered.await();
            Future<String> first=group.submit(()->"ready");await(first::isDone);group.discard(first);group.discard(slow);
            check(scoped.get().cancelled&&group.pending()==0,"per-item retirement cancels exact child scope and frees ownership");
            Future<String> next=group.submit(()->"next");check(group.poll(1,TimeUnit.SECONDS)==next&&next.get().equals("next"),"retired completions cannot consume a replacement task's poll or capacity");
            Future<String> foreign=executor.submit(()->{ignoreInterrupt(release);return "foreign";});group.discard(foreign);check(!foreign.isCancelled(),"completion group cannot discard another owner's Future");
        }finally{release.countDown();executor.shutdownNow();}
    }
    static void batch()throws Exception{
        ThreadPoolExecutor executor=pool(3,12);List<LiveCatalog.Source> inputs=sources(19);AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger(),calls=new AtomicInteger();AtomicBoolean bounded=new AtomicBoolean(true);RequestScope root=new RequestScope();
        try{
            LiveCatalogBatch.Result all=root.call(()->LiveCatalogBatch.load(inputs,source->{int n=active.incrementAndGet();peak.accumulateAndGet(n,Math::max);try{bounded.compareAndSet(true,source.timeoutMs<=8000&&RequestScope.current()!=null&&RequestScope.current()!=root);calls.incrementAndGet();Thread.sleep(3);return catalog(source);}finally{active.decrementAndGet();}},executor,3,500));
            check(all.loaded.size()==19&&calls.get()==19,"live batch attempts every configured directory beyond the first six");boolean order=true;for(int i=0;i<19;i++)order&=all.loaded.get(i).sourceName.equals("source-"+i);check(order,"out-of-order completions preserve configured source priority");
            check(peak.get()<=3&&bounded.get(),"live children obey parallel cap, eight-second IO ceiling and independent scopes");check(inputs.get(0).timeoutMs==15000,"bounded child copies do not overwrite saved source timeout");
            ThreadPoolExecutor delayedCaller=new ThreadPoolExecutor(3,3,1,TimeUnit.SECONDS,new LinkedBlockingQueue<Runnable>(),task->{Thread t=new Thread(task,"live-ready-before-poll");t.setDaemon(true);return t;}){int submissions;@Override public void execute(Runnable task){super.execute(task);if(++submissions==3)try{Thread.sleep(250);}catch(InterruptedException e){Thread.currentThread().interrupt();}}};
            try{LiveCatalogBatch.Result ready=LiveCatalogBatch.load(sources(3),LiveResourceChecks::catalog,delayedCaller,3,100);check(ready.loaded.size()==3&&ready.failed==0,"already completed live results survive delayed caller scheduling past their poll deadline");}finally{delayedCaller.shutdownNow();}
            CountDownLatch release=new CountDownLatch(1);AtomicReference<RequestScope> slowScope=new AtomicReference<>();
            try{LiveCatalogBatch.Result partial=LiveCatalogBatch.load(inputs,source->{if(source.name.equals("source-0")){slowScope.set(RequestScope.current());ignoreInterrupt(release);}return catalog(source);},executor,3,200);
                check(partial.loaded.size()==18&&partial.failed==1,"one timed-out directory does not drop later valid directories");check(slowScope.get().cancelled,"live per-directory deadline cancels the actual child scope");}
            finally{release.countDown();await(()->executor.getActiveCount()==0);}
            CountDownLatch started=new CountDownLatch(3),unblock=new CountDownLatch(1),disconnected=new CountDownLatch(3);RequestScope parent=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> error=new AtomicReference<>();
            Thread caller=new Thread(()->{try{result.set(parent.call(()->LiveCatalogBatch.load(inputs,source->{HttpURLConnection connection=new HttpURLConnection(new URL("http://127.0.0.1/synthetic")){public void disconnect(){disconnected.countDown();}public boolean usingProxy(){return false;}public void connect(){}};RequestScope.attach(connection);started.countDown();ignoreInterrupt(unblock);return catalog(source);},executor,3,2000)));}catch(Throwable failed){error.set(failed);}});caller.start();started.await();parent.cancel();caller.join(700);
            try{check(!caller.isAlive()&&result.get()==null&&error.get()!=null,"page cancellation wakes live batch without publishing partial old results");check(disconnected.await(1,TimeUnit.SECONDS),"live parent cancellation reaches every mock active HTTP connection");}
            finally{unblock.countDown();caller.interrupt();caller.join(3000);await(()->executor.getActiveCount()==0);}
            CountDownLatch block=new CountDownLatch(1),busy=new CountDownLatch(3);try{for(int i=0;i<3;i++)executor.execute(()->{busy.countDown();ignoreInterrupt(block);});busy.await();for(int i=0;i<12;i++)executor.execute(()->{});AtomicBoolean ran=new AtomicBoolean();boolean rejected=false;try{LiveCatalogBatch.load(inputs,source->{ran.set(true);return catalog(source);},executor,3,100);}catch(RejectedExecutionException expected){rejected=true;}check(rejected&&!ran.get(),"saturated live domain reports failure without CallerRuns on UI");}
            finally{block.countDown();await(()->executor.getActiveCount()==0&&executor.getQueue().isEmpty());}
            java.lang.reflect.Field field=LiveCatalogBatch.class.getDeclaredField("WORK");field.setAccessible(true);ThreadPoolExecutor production=(ThreadPoolExecutor)field.get(null);check(production.getCorePoolSize()==6&&production.getQueue().remainingCapacity()==24&&production.allowsCoreThreadTimeOut(),"production live domain is six workers plus twenty-four queued with idle retirement");
            java.lang.reflect.Field backendField=LiveCatalogBatch.class.getDeclaredField("BACKENDS");backendField.setAccessible(true);ThreadPoolExecutor backends=(ThreadPoolExecutor)backendField.get(null);check(backends.getCorePoolSize()==6&&backends.getQueue().remainingCapacity()==24&&backends.allowsCoreThreadTimeOut(),"backend/account live lane keeps its own six-plus-twenty-four budget");
            CountDownLatch nativeRelease=new CountDownLatch(1);AtomicReference<RequestScope> nativeScope=new AtomicReference<>();long began=System.nanoTime();
            List<LiveCatalog.Source> nativeInputs=sources(2);nativeInputs.get(0).plugin=new Cms.Site();
            try{LiveCatalogBatch.Result deadline=LiveCatalogBatch.load(nativeInputs,source->{if(source.name.equals("source-0")){nativeScope.set(RequestScope.current());ignoreInterrupt(nativeRelease);}return catalog(source);});long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began);
                check(deadline.loaded.size()==1&&deadline.failed==1&&elapsed>=8200&&elapsed<11500,"actual 8.5-second live child deadline preserves a healthy directory beside a noninterruptible plugin");
                check(nativeScope.get().cancelled&&backends.getActiveCount()==1,"deadline revokes native-like child publication without claiming its physical termination");
            }finally{nativeRelease.countDown();await(()->backends.getActiveCount()==0&&production.getActiveCount()==0);}
            CountDownLatch backendStarted=new CountDownLatch(6),backendRelease=new CountDownLatch(1);try{for(int i=0;i<6;i++)backends.execute(()->{backendStarted.countDown();ignoreInterrupt(backendRelease);});backendStarted.await();long start=System.nanoTime();LiveCatalogBatch.Result clean=LiveCatalogBatch.load(sources(2),LiveResourceChecks::catalog);check(clean.loaded.size()==2&&TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<1500,"blocked backend lane cannot starve ordinary HTTP television catalogue loads");}
            finally{backendRelease.countDown();await(()->backends.getActiveCount()==0);}
        }finally{executor.shutdownNow();}
    }
    static void loopback()throws Exception{
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);ExecutorService http=Executors.newFixedThreadPool(8);server.setExecutor(http);AtomicInteger reads=new AtomicInteger();AtomicBoolean headers=new AtomicBoolean(true);CountDownLatch unblock=new CountDownLatch(1);
        server.createContext("/",exchange->{try{headers.compareAndSet(true,"synthetic".equals(exchange.getRequestHeaders().getFirst("X-Fixture")));String path=exchange.getRequestURI().getPath();if(path.equals("/held.txt"))unblock.await(3,TimeUnit.SECONDS);else reads.incrementAndGet();byte[] body=("#EXTM3U\n#EXTINF:-1,测试台"+path+"\nhttp://127.0.0.1/virtual-stream.m3u8\n").getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","text/plain; charset=utf-8");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);}catch(Exception ignored){}finally{exchange.close();}});server.start();String base="http://127.0.0.1:"+server.getAddress().getPort();ThreadPoolExecutor executor=pool(3,12);
        try{
            List<LiveCatalog.Source> inputs=sources(13);for(int i=0;i<inputs.size();i++)inputs.get(i).url=base+"/list-"+i+".txt";
            LiveCatalogBatch.Result all=LiveCatalogBatch.load(inputs,source->LiveCatalog.load(source,null),executor,3,2000);boolean actual=all.loaded.size()==13;for(LiveQualityPolicy.NamedCatalog value:all.loaded)actual&=value.catalog.channelCount()==1;
            check(actual&&reads.get()==13&&headers.get(),"real loopback HTTP/parser loads all thirteen catalogues and preserves inherited headers");
            inputs=sources(2);inputs.get(0).url=base+"/held.txt";inputs.get(1).url=base+"/healthy.txt";inputs.get(0).timeoutMs=1000;
            LiveCatalogBatch.Result partial=LiveCatalogBatch.load(inputs,source->LiveCatalog.load(source,null),executor,2,200);
            check(partial.loaded.size()==1&&partial.failed==1&&partial.loaded.get(0).sourceName.equals("source-1"),"real HTTP slow directory deadline preserves healthy stream catalogue");await(()->executor.getActiveCount()==0);
        }finally{unblock.countDown();executor.shutdownNow();server.stop(0);http.shutdownNow();http.awaitTermination(3,TimeUnit.SECONDS);}
    }
    public static void main(String[] args)throws Exception{cache();discard();batch();loopback();System.out.println("ALL PASS LiveResourceChecks: "+checks+" checks (including 100 cancel/commit schedules); actual cache/group/batch plus loopback parser only");}
}
