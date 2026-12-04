package com.pilipala.marcomovie;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderApi;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import okhttp3.*;

/** Actual Spider ABI/OkHttp and RequestScope; HTTP confined to 127.0.0.1.
 * No provider, public DNS, plugin JAR, account, Android UI or TV is exercised. */
public final class BridgeNetworkChecks {
    static int checks;
    static HttpServer server;
    static ExecutorService http;
    static String base;
    static volatile CountDownLatch entered, release;
    static final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger(), served = new AtomicInteger();
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
    static void await(Callable<Boolean> condition)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!condition.call()&&System.nanoTime()<until)Thread.sleep(5);if(!condition.call())throw new AssertionError("condition timed out");}
    static Object field(Class<?> type,String name)throws Exception{Field f=type.getDeclaredField(name);f.setAccessible(true);return f.get(null);}
    static Object invoke(String name,Class<?>[] types,Object...args)throws Exception{Method m=Spider.class.getDeclaredMethod(name,types);m.setAccessible(true);try{return m.invoke(null,args);}catch(InvocationTargetException e){Throwable t=e.getCause();if(t instanceof Exception)throw(Exception)t;throw e;}}
    static void endpoints(String... values)throws Exception{invoke("setDohEndpointsForTest",new Class<?>[]{String[].class},(Object)values);}
    static Object dnsRace(String name)throws Exception{return invoke("raceDohEndpoints",new Class<?>[]{String.class,String.class,String[].class},name,name,field(Spider.class,"dohEndpoints"));}
    static OkHttpClient dohClient()throws Exception{Class<?> holder=Class.forName("com.github.catvod.crawler.Spider$DohClientHolder");return(OkHttpClient)field(holder,"INSTANCE");}
    static ThreadPoolExecutor batchPool()throws Exception{return(ThreadPoolExecutor)field(SpiderApi.class,"MULTI_REQ_EXECUTOR");}
    static void hold(){entered=new CountDownLatch(1);release=new CountDownLatch(1);}
    static void respond(HttpExchange exchange,byte[] data,String contentType)throws IOException{exchange.getResponseHeaders().set("Content-Type",contentType);exchange.sendResponseHeaders(200,data.length);exchange.getResponseBody().write(data);}
    static void start()throws Exception{
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);http=Executors.newFixedThreadPool(32);server.setExecutor(http);
        server.createContext("/",exchange->{
            int now=active.incrementAndGet();peak.accumulateAndGet(now,Math::max);
            try{
                String path=exchange.getRequestURI().getPath();CountDownLatch current=release;
                if(path.startsWith("/hold")){entered.countDown();current.await(10,TimeUnit.SECONDS);}
                if(path.equals("/fast-dns"))entered.await(2,TimeUnit.SECONDS);
                if(path.endsWith("/drip")||path.equals("/dns-drip")){
                    exchange.sendResponseHeaders(200,0);exchange.getResponseBody().write(' ');exchange.getResponseBody().flush();entered.countDown();
                    for(int i=0;i<320&&!current.await(200,TimeUnit.MILLISECONDS);i++){exchange.getResponseBody().write(' ');exchange.getResponseBody().flush();}
                }else if(path.contains("dns"))respond(exchange,"{\"Status\":0,\"Answer\":[{\"type\":1,\"TTL\":60,\"data\":\"8.8.4.4\"}]}".getBytes(StandardCharsets.UTF_8),"application/dns-json");
                else if(path.equals("/body")){
                    exchange.sendResponseHeaders(200,0);exchange.getResponseBody().write('a');exchange.getResponseBody().flush();entered.countDown();current.await(10,TimeUnit.SECONDS);exchange.getResponseBody().write('b');
                }else{served.incrementAndGet();respond(exchange,("ok:"+exchange.getRequestURI().getRawQuery()).getBytes(StandardCharsets.UTF_8),"text/plain; charset=utf-8");}
            }catch(Exception ignored){}finally{active.decrementAndGet();exchange.close();}
        });server.start();base="http://127.0.0.1:"+server.getAddress().getPort();hold();release.countDown();
    }
    static JsonArray requests(String path,int count){JsonArray out=new JsonArray();for(int i=0;i<count;i++){JsonObject spec=new JsonObject();spec.addProperty("url",base+path+"?i="+i);spec.addProperty("id",i);out.add(spec);}return out;}
    static Thread caller(RequestScope scope,Callable<?> work,AtomicReference<Object> result,AtomicReference<Throwable> failure){Thread t=new Thread(()->{try{result.set(scope.call(work));}catch(Throwable e){failure.set(e);}},"bridge-synthetic-caller");t.setDaemon(true);t.start();return t;}
    static void cleanup(RequestScope scope,Thread caller)throws Exception{scope.cancel();release.countDown();caller.interrupt();caller.join(3000);await(()->active.get()==0);endpoints();}

    static void dnsCancel()throws Exception{
        hold();endpoints(base+"/hold-dns");RequestScope scope=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();Thread t=caller(scope,()->dnsRace("parent-cancel.invalid"),result,failure);
        try{check(entered.await(2,TimeUnit.SECONDS),"actual host DNS child reached loopback");scope.cancel();t.join(600);check(!t.isAlive(),"host DNS parent cancellation must wake the waiting race promptly");check(result.get()==null,"canceled DNS race cannot publish an answer");await(()->dohClient().dispatcher().runningCallsCount()==0);check(true,"DNS cancellation closes the actual OkHttp Call, not only its Future");}
        finally{cleanup(scope,t);}
    }
    static void dnsSibling()throws Exception{
        hold();endpoints(base+"/hold-dns",base+"/fast-dns");
        try{Object result=dnsRace("sibling.invalid");check(result!=null,"fast host DNS endpoint still wins");long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(600);while(dohClient().dispatcher().runningCallsCount()>0&&System.nanoTime()<until)Thread.sleep(5);check(dohClient().dispatcher().runningCallsCount()==0,"winning host DNS endpoint must cancel the slow sibling Call");}
        finally{release.countDown();await(()->active.get()==0);endpoints();}
    }
    static void dnsConfig()throws Exception{
        hold();endpoints(base+"/hold-dns");RequestScope scope=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();Thread t=caller(scope,()->dnsRace("stale-config.invalid"),result,failure);
        try{check(entered.await(2,TimeUnit.SECONDS),"old host DNS configuration entered");endpoints(base+"/fast-dns");release.countDown();t.join(2000);check(!t.isAlive()&&failure.get()==null,"changed host DNS configuration completes normally");check(result.get()==null,"obsolete host DNS configuration must reject its late winning result");Map<?,?> cache=(Map<?,?>)field(Spider.class,"DNS_CACHE");synchronized(cache){check(!cache.containsKey("stale-config.invalid"),"old host DNS configuration cannot refill cleared cache");}}
        finally{cleanup(scope,t);}
    }
    static void batchCancel(boolean queueOnly)throws Exception{
        hold();RequestScope scope=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();Thread t=caller(scope,()->new SpiderApi().multiReq(requests("/hold",128)),result,failure);
        try{check(entered.await(2,TimeUnit.SECONDS),"actual host batch entered loopback");await(()->batchPool().getActiveCount()==16);
            if(queueOnly){Thread.sleep(80);check(batchPool().getQueue().size()<=64,"one valid 128-item batch must not create an unbounded 112-item backlog");}
            else{scope.cancel();t.join(600);check(!t.isAlive(),"host batch parent cancellation must return ordered per-item failures promptly");JsonArray values=JsonParser.parseString((String)result.get()).getAsJsonArray();check(values.size()==128,"canceled batch keeps the complete admitted ABI result count");boolean ids=true;for(int i=0;i<128;i++)ids&=values.get(i).getAsJsonObject().get("id").getAsInt()==i;check(ids,"cancellation preserves every request id and original ordering");await(()->batchPool().getActiveCount()==0);check(batchPool().getQueue().isEmpty(),"batch cancellation removes queued Futures and closes active Calls");}
        }finally{cleanup(scope,t);await(()->batchPool().getActiveCount()==0&&batchPool().getQueue().isEmpty());}
    }
    static void directBodyCancel()throws Exception{
        hold();RequestScope scope=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();Thread t=caller(scope,()->{try(Response response=Spider.client().newCall(new Request.Builder().url(base+"/body").build()).execute()){return response.body().string();}},result,failure);
        try{check(entered.await(2,TimeUnit.SECONDS),"actual shared client received response headers and partial body");scope.cancel();t.join(600);check(!t.isAlive()&&failure.get()!=null&&result.get()==null,"shared host client cancellation must remain attached through body consumption");check(scope.cancelListeners.isEmpty(),"failed body consumption detaches cancellation hook");}
        finally{cleanup(scope,t);}
    }
    static Object answer(List<InetAddress> list)throws Exception{Class<?> c=Class.forName("com.github.catvod.crawler.Spider$DohAnswer");Constructor<?> constructor=c.getDeclaredConstructor(List.class,long.class);constructor.setAccessible(true);return constructor.newInstance(list,60L);}
    static void cache(String name,Object answer)throws Exception{invoke("cacheDnsAnswer",new Class<?>[]{String.class,answer.getClass()},name,answer);}
    static void budgets()throws Exception{
        endpoints();Map<?,?> map=(Map<?,?>)field(Spider.class,"DNS_CACHE");InetAddress address=InetAddress.getByAddress("synthetic.invalid",new byte[]{8,8,4,4});Object entry=answer(Collections.nCopies(100,address));ExecutorService writers=Executors.newFixedThreadPool(8);List<Future<?>> jobs=new ArrayList<>();
        try{for(int i=0;i<900;i++){final int n=i;jobs.add(writers.submit(()->{try{cache("cached-"+n+".invalid",entry);}catch(Exception e){throw new RuntimeException(e);}}));}for(Future<?> task:jobs)task.get();}
        finally{writers.shutdownNow();}
        synchronized(map){check(map.size()<=512,"host DNS entry count is atomic under concurrent writes");long bytes=((Number)field(Spider.class,"dnsCacheBytes")).longValue();check(bytes>0&&bytes<=2L*1024*1024,"host DNS cache obeys two-MiB estimated-payload budget");}
        endpoints();Object full=answer(Collections.nCopies(1000,address));cache("full.invalid",full);List<InetAddress> read=Spider.safeDns().lookup("full.invalid");check(read.size()==1000&&read.get(0).getHostName().equals("synthetic.invalid"),"host DNS cache returns the full valid answer without truncating IPs");
        Object enormous=answer(Collections.nCopies(20000,address));cache("enormous.invalid",enormous);synchronized(map){check(!map.containsKey("enormous.invalid"),"overweight DNS answer is not retained in optional cache");}
        RequestScope canceled=new RequestScope();boolean refused=false;try{canceled.call(()->{canceled.cancel();return Spider.safeDns().lookup("full.invalid");});}catch(UnknownHostException expected){refused=true;}check(refused,"cached DNS cannot bypass current-request cancellation");
        ThreadPoolExecutor dns=(ThreadPoolExecutor)field(Spider.class,"DOH_EXECUTOR");check(dns.getCorePoolSize()==4&&dns.getQueue().remainingCapacity()==32&&dns.allowsCoreThreadTimeOut(),"host ABI DNS has independent four-plus-thirty-two slots and idle retirement");
        ThreadPoolExecutor batch=batchPool();check(batch.getCorePoolSize()==16&&batch.getQueue().remainingCapacity()==64&&batch.allowsCoreThreadTimeOut(),"host batch keeps sixteen-way concurrency with a finite sixty-four queue");
        for(OkHttpClient client:new OkHttpClient[]{dohClient(),Spider.client()}){ThreadPoolExecutor executor=(ThreadPoolExecutor)client.dispatcher().executorService();check(executor.getMaximumPoolSize()==client.dispatcher().getMaxRequests()&&executor.allowsCoreThreadTimeOut(),"async Dispatcher worker budget matches unchanged async request ceiling");}
        endpoints();
    }
    static void dnsAdmission()throws Exception{
        ThreadPoolExecutor pool=(ThreadPoolExecutor)field(Spider.class,"DOH_EXECUTOR");CountDownLatch workers=new CountDownLatch(4),unblock=new CountDownLatch(1);
        try{
            for(int i=0;i<4;i++)pool.execute(()->{workers.countDown();try{unblock.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            check(workers.await(2,TimeUnit.SECONDS),"synthetic saturation occupies all four host DNS workers");
            for(int i=0;i<32;i++)pool.execute(()->{});endpoints(base+"/dns-a",base+"/dns-b");
            check(dnsRace("overloaded.invalid")==null&&pool.getQueue().size()==32,"fully rejected DNS race terminates without CallerRuns or phantom completion");
        }finally{unblock.countDown();await(()->pool.getActiveCount()==0&&pool.getQueue().isEmpty());endpoints();}
        CountDownLatch workers2=new CountDownLatch(4),unblock2=new CountDownLatch(1);hold();release.countDown();RequestScope owner=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> error=new AtomicReference<>();Thread caller=null;
        try{
            for(int i=0;i<4;i++)pool.execute(()->{workers2.countDown();try{unblock2.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});workers2.await();for(int i=0;i<31;i++)pool.execute(()->{});endpoints(base+"/dns-a",base+"/dns-b");
            caller=caller(owner,()->dnsRace("partially-admitted.invalid"),result,error);await(()->pool.getQueue().size()==32);unblock2.countDown();caller.join(2500);
            check(!caller.isAlive()&&error.get()==null&&result.get()!=null,"partially admitted host DNS race still returns its admitted endpoint result");
        }finally{unblock2.countDown();if(caller!=null)cleanup(owner,caller);await(()->pool.getActiveCount()==0&&pool.getQueue().isEmpty());endpoints();}
    }
    static void normalAndOverload()throws Exception{
        hold();release.countDown();served.set(0);peak.set(0);JsonArray values=JsonParser.parseString(new SpiderApi().multiReq(requests("/ok",128))).getAsJsonArray();boolean ordered=values.size()==128;
        for(int i=0;i<values.size();i++){JsonObject v=values.get(i).getAsJsonObject();ordered&=v.get("id").getAsInt()==i&&v.get("code").getAsInt()==200&&v.get("content").getAsString().equals("ok:i="+i);}
        check(ordered&&served.get()==128,"all 128 valid requests complete successfully in original order despite finite queue");check(peak.get()<=16,"one batch preserves sixteen-request parallel ceiling");
        JsonArray invalid=new JsonArray();JsonObject spec=new JsonObject();spec.addProperty("url","file:///not-network");spec.addProperty("id","synthetic-error-id");invalid.add(spec);JsonObject failure=JsonParser.parseString(new SpiderApi().multiReq(invalid)).getAsJsonArray().get(0).getAsJsonObject();check(failure.get("id").getAsString().equals("synthetic-error-id"),"invalid request failure preserves ABI id");
        ThreadPoolExecutor pool=batchPool();CountDownLatch workers=new CountDownLatch(16),unblock=new CountDownLatch(1);
        try{for(int i=0;i<16;i++)pool.execute(()->{workers.countDown();try{unblock.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});check(workers.await(2,TimeUnit.SECONDS),"synthetic overload occupies all sixteen workers");for(int i=0;i<64;i++)pool.execute(()->{});
            int before=served.get();JsonArray busy=JsonParser.parseString(new SpiderApi().multiReq(requests("/ok",128))).getAsJsonArray();boolean explicit=busy.size()==128;for(int i=0;i<busy.size();i++){JsonObject v=busy.get(i).getAsJsonObject();explicit&=v.get("id").getAsInt()==i&&v.get("error").getAsString().contains("busy");}check(explicit&&served.get()==before,"global overload returns explicit ordered failures, never CallerRuns or silent missing entries");
        }finally{unblock.countDown();await(()->pool.getActiveCount()==0&&pool.getQueue().isEmpty());}
        CountDownLatch workers2=new CountDownLatch(16),unblock2=new CountDownLatch(1);RequestScope parent=new RequestScope();AtomicReference<Object> partial=new AtomicReference<>();AtomicReference<Throwable> error=new AtomicReference<>();Thread caller=null;
        try{
            for(int i=0;i<16;i++)pool.execute(()->{workers2.countDown();try{unblock2.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});workers2.await();for(int i=0;i<63;i++)pool.execute(()->{});
            caller=caller(parent,()->new SpiderApi().multiReq(requests("/ok",128)),partial,error);await(()->pool.getQueue().size()==64);Thread.sleep(40);unblock2.countDown();caller.join(3000);
            JsonArray mixed=JsonParser.parseString((String)partial.get()).getAsJsonArray();int successful=0;boolean ids=mixed.size()==128;for(int i=0;i<mixed.size();i++){JsonObject value=mixed.get(i).getAsJsonObject();if(value.get("code").getAsInt()==200)successful++;ids&=value.get("id").getAsInt()==i;}
            check(!caller.isAlive()&&error.get()==null&&ids&&successful>=1,"partial global admission keeps accepted responses and explicit ordered failures");
        }finally{unblock2.countDown();if(caller!=null)cleanup(parent,caller);await(()->pool.getActiveCount()==0&&pool.getQueue().isEmpty());}
        check(new SpiderApi().multiReq(new JsonArray()).equals("[]"),"empty batch ABI remains unchanged");
    }
    static void bindings()throws Exception{
        RequestScope owner=new RequestScope();AtomicInteger cancels=new AtomicInteger();
        owner.call(()->{HostRequestWork.Binding binding=HostRequestWork.bind(cancels::incrementAndGet);check(owner.cancelListeners.size()==1,"host binding registers exactly one cancel hook");binding.close();check(owner.cancelListeners.isEmpty(),"normal binding close removes hook without canceling Call");return null;});check(cancels.get()==0,"normal body cleanup does not cancel a successful request");
        owner.call(()->{try(HostRequestWork.Binding binding=HostRequestWork.bind(cancels::incrementAndGet)){owner.cancel();boolean rejected=false;try{binding.check();}catch(InterruptedIOException expected){rejected=true;}check(rejected&&cancels.get()==1,"binding validates its captured owner after cancellation");}return null;});
        RequestScope second=new RequestScope();AtomicReference<HostRequestWork.Binding> saved=new AtomicReference<>();second.call(()->{saved.set(HostRequestWork.bind(cancels::incrementAndGet));return null;});
        saved.get().close();second.cancel();check(cancels.get()==1&&second.cancelListeners.isEmpty(),"body cleanup from another thread detaches the original scope rather than a new ThreadLocal");
        try(HostRequestWork.Binding unowned=HostRequestWork.bind(cancels::incrementAndGet)){RequestScope unrelated=new RequestScope();unrelated.call(()->{unrelated.cancel();unowned.check();return null;});check(cancels.get()==1,"unmanaged body does not adopt an unrelated consumer ThreadLocal owner");}
    }
    static void actualDeadlines()throws Exception{
        hold();endpoints(base+"/dns-drip");RequestScope dnsOwner=new RequestScope();long start=System.nanoTime();Object result=dnsOwner.call(()->dnsRace("slow-body.invalid"));long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        try{check(result==null&&elapsed>=3300&&elapsed<6500,"actual 3.5-second DNS race deadline stops a continuously dripping body");await(()->dohClient().dispatcher().runningCallsCount()==0&&((ThreadPoolExecutor)field(Spider.class,"DOH_EXECUTOR")).getActiveCount()==0);check(dnsOwner.cancelListeners.isEmpty(),"DNS deadline removes group hook and cancels active body Call");}
        finally{release.countDown();await(()->active.get()==0);endpoints();}
        hold();RequestScope batchOwner=new RequestScope();start=System.nanoTime();String raw=batchOwner.call(()->new SpiderApi().multiReq(requests("/drip",1)));elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        try{JsonArray values=JsonParser.parseString(raw).getAsJsonArray();JsonObject value=values.get(0).getAsJsonObject();check(values.size()==1&&value.get("id").getAsInt()==0&&value.get("error").getAsString().contains("TimeoutException"),"actual batch deadline preserves the per-item timeout ABI and id");check(elapsed>=44000&&elapsed<55000,"actual 45-second batch deadline bounds a drip stream that never hits read timeout");await(()->batchPool().getActiveCount()==0);check(batchOwner.cancelListeners.isEmpty()&&batchPool().getQueue().isEmpty(),"batch deadline releases real Call, group hook and queue ownership");
            check(((ThreadPoolExecutor)field(Spider.class,"DOH_EXECUTOR")).getPoolSize()==0,"idle host DNS workers actually retire during the controlled batch deadline test");check(batchPool().getPoolSize()<=1,"unused host batch workers actually retire while the one slow request is running");
        }finally{release.countDown();await(()->active.get()==0);}
    }
    public static void main(String[] args)throws Exception{
        start();try{
            if(args.length>0){switch(args[0]){case"--dns-cancel":dnsCancel();break;case"--dns-sibling":dnsSibling();break;case"--dns-config":dnsConfig();break;case"--batch-cancel":batchCancel(false);break;case"--batch-queue":batchCancel(true);break;case"--client-body":directBodyCancel();break;default:throw new AssertionError("unknown mode");}return;}
            bindings();dnsCancel();dnsSibling();dnsConfig();batchCancel(false);batchCancel(true);directBodyCancel();normalAndOverload();budgets();dnsAdmission();actualDeadlines();
            System.out.println("ALL PASS BridgeNetworkChecks: "+checks+" checks; actual host ABI/OkHttp, loopback only");
        }finally{release.countDown();server.stop(0);http.shutdownNow();http.awaitTermination(3,TimeUnit.SECONDS);endpoints();}
    }
}
