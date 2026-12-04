package com.pilipala.marcomovie;
import java.io.*;
import java.net.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Actual CMS endpoint method with fake URLConnections: deterministic scope,
 * sibling cancellation and stale-configuration publication, no real network. */
public final class DohScopeChecks {
    static int checks;
    static volatile CountDownLatch started,release,closed;
    static final AtomicBoolean attached=new AtomicBoolean();
    static final AtomicReference<RequestScope> observed=new AtomicReference<>();
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    static void reset(){started=new CountDownLatch(1);release=new CountDownLatch(1);closed=new CountDownLatch(1);attached.set(false);observed.set(null);}
    static void ignoreInterrupt(CountDownLatch latch){for(;;)try{latch.await();return;}catch(InterruptedException ignored){}}
    static final class Connection extends HttpURLConnection {
        final CountDownLatch localStarted=started,localRelease=release,localClosed=closed;
        Connection(URL url){super(url);}
        public int getResponseCode()throws IOException {
            RequestScope scope=RequestScope.current();
            if(url.getPath().contains("slow")||url.getPath().contains("held")) {
                observed.set(scope);attached.set(scope!=null&&scope.connections.contains(this));
                localStarted.countDown();ignoreInterrupt(localRelease);
            }else if(url.getPath().contains("fast")&&localRelease.getCount()!=0){
                try{localStarted.await(2,TimeUnit.SECONDS);}catch(InterruptedException ignored){}
            }
            return 200;
        }
        public InputStream getInputStream(){return new ByteArrayInputStream("{\"Status\":0,\"Answer\":[{\"type\":1,\"TTL\":120,\"data\":\"198.51.100.7\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));}
        public String getContentType(){return "application/dns-json";}
        public boolean usingProxy(){return false;}public void connect(){}
        public void disconnect(){if(url.getPath().contains("slow")||url.getPath().contains("held")){localClosed.countDown();localRelease.countDown();}}
    }
    static Map cache()throws Exception {Field f=Cms.class.getDeclaredField("DOH_CACHE");f.setAccessible(true);return (Map)f.get(null);}
    static void scopeControl()throws Exception {
        reset();RequestScope owner=new RequestScope();
        Cms.setDohEndpointsForTest("http://127.0.0.1/slow","http://127.0.0.1/fast");
        try {
            List<InetAddress> result=owner.call(()->Cms.resolveViaDoh("scope-case.invalid"));
            check(result.size()==1,"fast endpoint still wins the actual CMS race");
            check(attached.get()&&observed.get()!=null&&observed.get()!=owner,"DoH endpoint must have its own cancellable connection scope");
            check(closed.await(1,TimeUnit.SECONDS),"winning result cancels the fake sibling connection through its scope");
            check(owner.cancelListeners.isEmpty(),"successful DNS race unregisters parent cancellation listener");
        }finally{owner.cancel();release.countDown();Cms.setDohEndpointsForTest();}
    }
    static void configurationControl()throws Exception {
        reset();Cms.setDohEndpointsForTest("http://127.0.0.1/held");AtomicReference<List<InetAddress>> value=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();
        Thread caller=new Thread(()->{try{value.set(Cms.resolveViaDoh("changed-config.invalid"));}catch(Throwable t){failure.set(t);}});caller.start();
        try {
            check(started.await(2,TimeUnit.SECONDS),"old endpoint request is in flight before a configuration reset");
            Cms.setDohEndpointsForTest("http://127.0.0.1/fast-new");release.countDown();caller.join(2000);
            Map cache=cache();synchronized(cache){check(!caller.isAlive()&&failure.get()==null&&value.get().isEmpty()&&!cache.containsKey("changed-config.invalid"),
                    "obsolete endpoint configuration cannot refill cleared DNS cache");}
        }finally{release.countDown();caller.interrupt();caller.join(2000);Cms.setDohEndpointsForTest();}
    }
    public static void main(String[] args)throws Exception {
        URL.setURLStreamHandlerFactory(protocol->"http".equals(protocol)?new URLStreamHandler(){
            protected URLConnection openConnection(URL url)throws IOException {
                if(!url.getHost().equals("127.0.0.1"))throw new IOException("non-loopback synthetic request denied");return new Connection(url);
            }
            protected URLConnection openConnection(URL url,java.net.Proxy proxy)throws IOException{return openConnection(url);}
        }:null);
        if(args.length>0&&args[0].equals("--baseline-config")){configurationControl();return;}
        scopeControl();if(args.length>0)return;
        configurationControl();
        reset();RequestScope owner=new RequestScope();Cms.setDohEndpointsForTest("http://127.0.0.1/slow");
        AtomicReference<List<InetAddress>> value=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();
        Thread caller=new Thread(()->{try{value.set(owner.call(()->Cms.resolveViaDoh("cancelled-live.invalid")));}catch(Throwable t){failure.set(t);}});caller.start();
        try {
            check(started.await(2,TimeUnit.SECONDS),"real endpoint method reached its synthetic active read");owner.cancel();caller.join(1000);
            check(!caller.isAlive()&&failure.get()==null&&value.get().isEmpty()&&closed.await(1,TimeUnit.SECONDS),"parent cancel completes DNS waiter and disconnects the fake active child");
            Map cache=cache();synchronized(cache){check(!cache.containsKey("cancelled-live.invalid")&&owner.cancelListeners.isEmpty(),"cancelled result cannot populate cache after group close");}
        }finally{owner.cancel();release.countDown();caller.interrupt();caller.join(2000);Cms.setDohEndpointsForTest();}
        reset();release.countDown();Cms.setDohEndpointsForTest("http://127.0.0.1/fast");Cms.resolveViaDoh("cached-cancel.invalid");RequestScope cancelled=new RequestScope();
        cancelled.call(()->{cancelled.cancel();check(Cms.resolveViaDoh("cached-cancel.invalid").isEmpty(),"already-cancelled owner cannot use cached DNS to resume request work");return null;});
        Cms.setDohEndpointsForTest();
        System.out.println("ALL PASS DohScopeChecks: "+checks+" checks; actual CMS, fake URLConnections only");
    }
}
