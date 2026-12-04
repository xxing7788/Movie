package com.pilipala.marcomovie;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Actual Cms.resolveViaDoh over loopback; never queries a public DNS service. */
public final class DohBudgetChecks {
    static int checks;
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    static ThreadPoolExecutor pool()throws Exception {Field f=Cms.class.getDeclaredField("DOH_EXECUTOR");f.setAccessible(true);return (ThreadPoolExecutor)f.get(null);}
    static Map cache()throws Exception {Field f=Cms.class.getDeclaredField("DOH_CACHE");f.setAccessible(true);return (Map)f.get(null);}
    static void ignoreInterrupt(CountDownLatch latch){for(;;)try{latch.await();return;}catch(InterruptedException ignored){}}
    static void queueControl()throws Exception {
        ThreadPoolExecutor pool=pool();CountDownLatch entered=new CountDownLatch(4),release=new CountDownLatch(1);
        for(int i=0;i<4;i++)pool.execute(()->{entered.countDown();ignoreInterrupt(release);});
        RequestScope parent=new RequestScope();AtomicReference<Throwable> error=new AtomicReference<>();
        Cms.setDohEndpointsForTest("http://127.0.0.1:1/queued-a","http://127.0.0.1:1/queued-b");
        Thread caller=new Thread(()->{try{parent.call(()->Cms.resolveViaDoh("queued-case.invalid"));}catch(Throwable t){error.set(t);}});
        try {
            check(entered.await(2,TimeUnit.SECONDS),"four existing DNS workers are occupied by controlled delegates");caller.start();
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(pool.getQueue().size()<2&&System.nanoTime()<end)Thread.sleep(2);
            check(pool.getQueue().size()==2,"actual CMS DNS fallback queues two endpoint requests");
            parent.cancel();caller.join(800);
            check(!caller.isAlive()&&pool.getQueue().isEmpty(),"cancelled DNS batch must release queued requests and waiter promptly");
            check(parent.cancelListeners.isEmpty()&&error.get()==null,"actual DNS owner cancel removes listener without an exception");
        }finally{parent.cancel();caller.interrupt();release.countDown();caller.join(3000);Cms.setDohEndpointsForTest();}
    }
    static byte[] wire(byte[] query)throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();DataOutputStream d=new DataOutputStream(out);
        d.writeShort(0);d.writeShort(0x8180);d.writeShort(1);d.writeShort(1);d.writeShort(0);d.writeShort(0);
        d.write(query,12,query.length-12);d.writeShort(0xc00c);d.writeShort(1);d.writeShort(1);d.writeInt(90);d.writeShort(4);d.write(new byte[]{127,0,0,1});return out.toByteArray();
    }
    static void partialControl(String base)throws Exception {
        ThreadPoolExecutor dns=pool();CountDownLatch entered=new CountDownLatch(4),release=new CountDownLatch(1);
        for(int i=0;i<4;i++)dns.execute(()->{entered.countDown();ignoreInterrupt(release);});
        check(entered.await(2,TimeUnit.SECONDS),"partial-admission DNS fixture occupies the four workers");
        for(int i=0;i<31;i++)dns.execute(()->ignoreInterrupt(release));
        Cms.setDohEndpointsForTest(base+"/json",base+"/other-json");AtomicReference<List<InetAddress>> result=new AtomicReference<>();
        Thread caller=new Thread(()->result.set(Cms.resolveViaDoh("partial-case.invalid")));caller.start();
        try {
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(dns.getQueue().size()!=32&&caller.isAlive()&&System.nanoTime()<end)Thread.sleep(2);
            check(caller.isAlive()&&dns.getQueue().size()==32,"one admitted endpoint remains pending when its sibling is rejected");
            release.countDown();caller.join(3000);
            check(!caller.isAlive()&&result.get()!=null&&result.get().size()==1,"actual CMS partially saturated fallback still returns the admitted valid DNS response");
        }finally{release.countDown();caller.interrupt();caller.join(3000);}
    }
    public static void main(String[] args)throws Exception {
        if(args.length>0){queueControl();return;}
        queueControl();
        ThreadPoolExecutor dns=pool();check(dns.getMaximumPoolSize()==4&&dns.getQueue().remainingCapacity()+dns.getQueue().size()==32&&dns.allowsCoreThreadTimeOut(),"actual CMS DNS field uses the shared bounded idle-retiring domain");
        CountDownLatch occupied=new CountDownLatch(4),release=new CountDownLatch(1);
        try {
            for(int i=0;i<4;i++)dns.execute(()->{occupied.countDown();ignoreInterrupt(release);});occupied.await(2,TimeUnit.SECONDS);
            for(int i=0;i<32;i++)dns.execute(()->ignoreInterrupt(release));
            Cms.setDohEndpointsForTest("http://127.0.0.1:1/full-a","http://127.0.0.1:1/full-b");long before=System.nanoTime();
            check(Cms.resolveViaDoh("saturated-case.invalid").isEmpty()&&TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before)<1000,
                    "saturated DNS returns an unavailable fallback without running network work on the caller or throwing");
        }finally{release.countDown();long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!dns.getQueue().isEmpty()&&System.nanoTime()<end)Thread.sleep(2);Cms.setDohEndpointsForTest();}
        AtomicInteger hits=new AtomicInteger();HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        ExecutorService http=Executors.newFixedThreadPool(8,r->{Thread t=new Thread(r,"synthetic-doh-http");t.setDaemon(true);return t;});server.setExecutor(http);
        server.createContext("/",exchange->{
            hits.incrementAndGet();String path=exchange.getRequestURI().getPath();byte[] body;
            if(path.equals("/fail")){exchange.sendResponseHeaders(503,-1);exchange.close();return;}
            if(path.equals("/wire")){
                String encoded=exchange.getRequestURI().getRawQuery().split("dns=",2)[1];body=wire(Base64.getUrlDecoder().decode(encoded));exchange.getResponseHeaders().set("Content-Type","application/dns-message");
            }else if(path.equals("/large")){body=new byte[65537];Arrays.fill(body,(byte)'x');}
            else if(path.equals("/many")){
                StringBuilder values=new StringBuilder("{\"Status\":0,\"Answer\":[");
                for(int i=0;i<1000;i++){if(i!=0)values.append(',');values.append("{\"type\":1,\"TTL\":120,\"data\":\"127.0.0.1\"}");}
                body=values.append("]}").toString().getBytes("UTF-8");exchange.getResponseHeaders().set("Content-Type","application/dns-json");
            }
            else {
                int ttl=path.equals("/low")?1:120;
                body=("{\"Status\":0,\"Answer\":[{\"type\":1,\"TTL\":"+ttl+",\"data\":\"127.0.0.1\"}]}").getBytes("UTF-8");exchange.getResponseHeaders().set("Content-Type","application/dns-json");
            }
            exchange.sendResponseHeaders(200,body.length);try(OutputStream out=exchange.getResponseBody()){out.write(body);}exchange.close();
        });server.start();String base="http://127.0.0.1:"+server.getAddress().getPort();ExecutorService callers=Executors.newFixedThreadPool(8);
        try {
            partialControl(base);
            Cms.setDohEndpointsForTest(base+"/fail",base+"/json");List<InetAddress> addresses=Cms.resolveViaDoh("json-case.invalid");
            check(addresses.size()==1&&addresses.get(0).getHostName().equals("json-case.invalid")&&addresses.get(0).isLoopbackAddress(),"JSON fallback races a failing endpoint and preserves original hostname binding");
            int count=hits.get();check(Cms.resolveViaDoh("JSON-CASE.INVALID").size()==1&&hits.get()==count,"normalized cache hit avoids another endpoint query");
            try{addresses.clear();throw new AssertionError("mutable DNS result");}catch(UnsupportedOperationException expected){check(true,"DNS cache result remains immutable");}
            Cms.setDohEndpointsForTest(base+"/wire");check(Cms.resolveViaDoh("wire-case.invalid").get(0).getHostName().equals("wire-case.invalid"),"RFC8484 wire parsing and hostname binding are unchanged");
            Cms.setDohEndpointsForTest(base+"/large");check(Cms.resolveViaDoh("large-case.invalid").isEmpty(),"DNS response retains its sixty-four-KiB body boundary");
            Cms.setDohEndpointsForTest(base+"/low");long before=System.currentTimeMillis();Cms.resolveViaDoh("ttl-case.invalid");Map cache=cache();Object entry;
            synchronized(cache){entry=cache.get("ttl-case.invalid");}Field expiry=entry.getClass().getDeclaredField("expireAtMs");expiry.setAccessible(true);long ttl=expiry.getLong(entry)-before;
            check(ttl>=60000&&ttl<=61000,"short positive DNS TTL remains clamped to the existing sixty-second minimum");
            Cms.setDohEndpointsForTest(base+"/json");List<Future<?>> fills=new ArrayList<>();AtomicReference<Throwable> failure=new AtomicReference<>();
            for(int i=0;i<300;i++){final int index=i;fills.add(callers.submit(()->{try{if(Cms.resolveViaDoh("fill-"+index+".invalid").size()!=1)throw new AssertionError("synthetic fill failed");}catch(Throwable t){failure.compareAndSet(null,t);}}));}
            for(Future<?> f:fills)f.get(20,TimeUnit.SECONDS);if(failure.get()!=null)throw new AssertionError(failure.get());
            synchronized(cache){check(cache.size()==256,"concurrent successful DNS publications obey the exact 256-entry cache budget");}
            Cms.resolveViaDoh("retained-marker.invalid");String eldest; synchronized(cache){eldest=(String)cache.keySet().iterator().next();}
            Cms.resolveViaDoh("one-more.invalid");synchronized(cache){check(!cache.containsKey(eldest)&&cache.containsKey("retained-marker.invalid")&&cache.size()==256,"LRU eviction keeps a recently used DNS name and never overflows");}
            int now=hits.get();check(Cms.resolveViaDoh("localhost").isEmpty()&&Cms.resolveViaDoh("192.168.1.1").isEmpty()&&Cms.resolveViaDoh("host.local").isEmpty()&&hits.get()==now,
                    "local hostnames and literal addresses retain existing DoH bypass rules");
            Cms.setDohEndpointsForTest(base+"/many");
            for(int i=0;i<10;i++)check(Cms.resolveViaDoh("many-"+i+".invalid").size()==1000,"large valid DNS answer is returned in full, not truncated to the cache budget");
            Field bytes=Cms.class.getDeclaredField("dohCacheBytes");bytes.setAccessible(true);
            synchronized(cache){check(cache.size()<10&&bytes.getLong(null)<=1024L*1024,"large answer cache obeys the shared one-MiB estimated payload limit as well as entry count");}
            Cms.clearDohCacheForTest();synchronized(cache){check(cache.isEmpty()&&bytes.getLong(null)==0,"explicit cache clear resets payload accounting atomically");}
        }finally{callers.shutdownNow();callers.awaitTermination(3,TimeUnit.SECONDS);server.stop(0);http.shutdownNow();Cms.setDohEndpointsForTest();}
        System.out.println("ALL PASS DohBudgetChecks: "+checks+" checks; actual CMS, loopback DNS fixtures only");
    }
}
