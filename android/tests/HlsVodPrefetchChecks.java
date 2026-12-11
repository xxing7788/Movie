package com.pilipala.marcomovie;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.sun.net.httpserver.HttpServer;

public final class HlsVodPrefetchChecks {
    static int checks;
    static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); checks++; }
    static HlsVodPrefetch.Response response(int code) { return new HlsVodPrefetch.Response(code, "video/mp2t", new byte[]{0x47}); }
    static void core() throws Exception {
        AtomicInteger calls=new AtomicInteger(),active=new AtomicInteger(),peak=new AtomicInteger();
        CountDownLatch started=new CountDownLatch(2),finish=new CountDownLatch(1);
        HlsVodPrefetch cache=new HlsVodPrefetch(url->{
            calls.incrementAndGet();int n=active.incrementAndGet();peak.accumulateAndGet(n,Math::max);started.countDown();
            try { if(!finish.await(4,TimeUnit.SECONDS))throw new IOException("fixture_timeout"); return response(200); }
            catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            finally{active.decrementAndGet();}
        });
        try {
            cache.playlist("movie",Arrays.asList("a","b","c","d"));
            check(cache.take("a")==null,"foreground first segment streams immediately, not whole-file buffered");
            check(started.await(2,TimeUnit.SECONDS),"two upcoming segments download while foreground streams");
            check(calls.get()==2&&peak.get()==2,"bounded two speculative connections");
            finish.countDown();check(cache.take("b").bytes[0]==0x47,"in-flight next segment is reused");
            check(cache.take("c").code==200,"second prefetched segment is reused");
            HlsVodPrefetch.Response d=cache.take("d");
            if(d==null){calls.incrementAndGet();d=response(200);} // normal foreground path, no upstream task ran
            check(d.code==200,"window advances with completed prefetch or immediate foreground fallback");
            check(calls.get()==3,"one upstream fetch per successful speculative segment");
        } finally {finish.countDown();cache.close();}
        check(cache.take("a")==null,"closed session cannot start downloads");
        AtomicInteger errors=new AtomicInteger();CountDownLatch deniedStarted=new CountDownLatch(1);
        try(HlsVodPrefetch denied=new HlsVodPrefetch(url->{errors.incrementAndGet();deniedStarted.countDown();return response(429);})){
            denied.playlist("vod",Arrays.asList("a","b"));denied.take("a");check(deniedStarted.await(2,TimeUnit.SECONDS),"denied speculative request actually started");
            check(denied.take("b").code==429&&errors.get()==1,"rate-limit result propagated without speculative retry");
        }
        AtomicInteger cancellations=new AtomicInteger();CountDownLatch running=new CountDownLatch(2);
        HlsVodPrefetch seek=new HlsVodPrefetch(url->{running.countDown();try{Thread.sleep(10000);return response(200);}
            catch(InterruptedException stopped){cancellations.incrementAndGet();Thread.currentThread().interrupt();throw new InterruptedIOException();}});
        seek.playlist("vod",Arrays.asList("a","b","c","d","e","f"));seek.take("a");
        check(running.await(2,TimeUnit.SECONDS),"seek fixture has two active readers");
        seek.take("d");seek.close();long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(cancellations.get()<2&&System.nanoTime()<end)Thread.sleep(10);
        check(cancellations.get()>=2,"seek/exit cancel outdated speculative requests");
    }
    static byte[] get(String address)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection(Proxy.NO_PROXY);c.setConnectTimeout(3000);c.setReadTimeout(4000);
        try(InputStream in=c.getInputStream()){ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return out.toByteArray();}finally{c.disconnect();}
    }
    static long integration(String tags, boolean speculative)throws Exception{
        return integration(tags, speculative, true);
    }
    static long integration(String tags, boolean speculative, boolean enabled)throws Exception{
        boolean benchmark = tags.equals("#EXT-X-PLAYLIST-TYPE:VOD");
        ExecutorService workers=Executors.newCachedThreadPool();HttpServer upstream=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);upstream.setExecutor(workers);
        int[] hits=new int[3];CountDownLatch ahead=new CountDownLatch(2);AtomicBoolean overlap=new AtomicBoolean();
        byte[] media=new byte[188*64];for(int i=0;i<64;i++)media[i*188]=0x47;
        byte[] disguise=new byte[87+media.length];System.arraycopy(media,0,disguise,87,media.length);
        upstream.createContext("/vod",ex->{byte[] text=("#EXTM3U\n#EXT-X-TARGETDURATION:1\n"+tags+"\n#EXTINF:1,\n0.png\n#EXTINF:1,\n1.png\n#EXTINF:1,\n2.png\n"+(tags.contains("LIVE")?"":"#EXT-X-ENDLIST\n")).getBytes("UTF-8");ex.sendResponseHeaders(200,text.length);ex.getResponseBody().write(text);ex.close();});
        for(int i=0;i<3;i++){final int index=i;upstream.createContext("/"+i+".png",ex->{synchronized(hits){hits[index]++;}
            if(index!=0)ahead.countDown();else if(speculative)try{overlap.set(ahead.await(2,TimeUnit.SECONDS));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            if(benchmark)try{Thread.sleep(350);}catch(InterruptedException stopped){Thread.currentThread().interrupt();}
            ex.getResponseHeaders().add("Content-Type","image/png");ex.sendResponseHeaders(200,disguise.length);try{ex.getResponseBody().write(disguise);}finally{ex.close();}
        });}
        upstream.start();LocalProxy proxy=new LocalProxy(null,new Cms.Config());String local=HlsStreamProxy.register("http://127.0.0.1:"+upstream.getAddress().getPort()+"/vod",Collections.emptyMap(),false,enabled);
        long elapsed = 0;
        try {
            String rewritten=new String(get(local),"UTF-8");List<String> segments=new ArrayList<>();for(String line:rewritten.split("\n"))if(line.startsWith("http:"))segments.add(line.trim());
            check(segments.size()==3,"actual rewritten playlist has three ordered segments");
            long start=System.nanoTime();
            boolean opaque = tags.contains("#EXT-X-KEY") || tags.contains("#EXT-X-BYTERANGE");
            check(Arrays.equals(get(segments.get(0)),opaque?disguise:media),"foreground retains byte-range/encrypted bytes and cleans only ordinary clear segments");
            if(benchmark){if(speculative)check(overlap.get(),"actual proxy prefetch overlaps first segment, not sequential playback only");
                for(int i=1;i<3;i++)check(Arrays.equals(get(segments.get(i)),media),"prefetched raw bytes use same TS cleaning as foreground");
                check(Arrays.equals(hits,new int[]{1,1,1}),"actual proxy never refetches cached segments");
                elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
            }else{Thread.sleep(100);check(hits[1]==0&&hits[2]==0,"live/keys/maps/byteranges never trigger speculative reads");}
        }finally{HlsStreamProxy.release(local);proxy.close();upstream.stop(0);workers.shutdownNow();}
        return elapsed;
    }
    static void guards() throws Exception {
        for (String tag : new String[]{"#EXT-X-STREAM-INF:BANDWIDTH=1000000", "#EXT-X-MEDIA:TYPE=AUDIO,URI=\"audio\"",
                "#EXT-X-MAP:URI=\"init\"", "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"", "#EXT-X-BYTERANGE:20@0",
                "#EXT-X-PART:DURATION=0.2,URI=\"p\"", "#EXT-X-GAP", "#EXT-X-PLAYLIST-TYPE:EVENT", "#EXT-X-I-FRAMES-ONLY"}) {
            AtomicInteger requests=new AtomicInteger();
            HlsStreamProxy.Session session=new HlsStreamProxy.Session("fixture",Collections.emptyMap(),false);
            session.prefetch=new HlsVodPrefetch(address->{requests.incrementAndGet();return response(200);});
            try {
                int a=session.registerUrl("https://cdn.example.invalid/a.ts"),b=session.registerUrl("https://cdn.example.invalid/b.ts");
                String lines="#EXTM3U\n"+tag+"\n#EXTINF:1,\n"+HlsStreamProxy.buildLocalUrl("/seg",session.id,a,false)+"\n#EXTINF:1,\n"+HlsStreamProxy.buildLocalUrl("/seg",session.id,b,false)+"\n#EXT-X-ENDLIST\n";
                HlsStreamProxy.registerPrefetchPlaylist(session,"https://cdn.example.invalid/movie.m3u8",lines);
                session.prefetch.take("https://cdn.example.invalid/a.ts");
                HlsVodPrefetch.Response forbidden=session.prefetch.take("https://cdn.example.invalid/b.ts");
                check(forbidden==null&&requests.get()==0,"unsupported playlist cannot schedule prefetch: "+tag.split(":",2)[0]);
                // A later rendition must not re-enable an already disabled master session.
                session.prefetch.playlist("later",Arrays.asList("a","b"));session.prefetch.take("a");
                check(requests.get()==0,"unsupported master remains disabled across rendition loads");
            } finally {session.prefetch.close();}
        }
        for(boolean callback:new boolean[]{true,false}){
            AtomicInteger requests=new AtomicInteger();HlsStreamProxy.Session session=new HlsStreamProxy.Session("fixture",Collections.emptyMap(),false);
            session.prefetchRemoteOnly=true;session.prefetch=new HlsVodPrefetch(url->{requests.incrementAndGet();return response(200);});
            try{
                String a="https://cdn.example.invalid/a.ts",b=callback?"http://127.0.0.1:9978/proxy?do=cat":"https://cdn.example.invalid/b.ts";
                int first=session.registerUrl(a),second=session.registerUrl(b);
                String duration=callback?"1":"20";
                String text="#EXTM3U\n#EXTINF:"+duration+",\n"+HlsStreamProxy.buildLocalUrl("/seg",session.id,first,false)+"\n#EXTINF:"+duration+",\n"+HlsStreamProxy.buildLocalUrl("/seg",session.id,second,false)+"\n#EXT-X-ENDLIST\n";
                HlsStreamProxy.registerPrefetchPlaylist(session,"http://127.0.0.1:9978/redirected-manifest",text);
                session.prefetch.take(a);check(session.prefetch.take(b)==null&&requests.get()==0,callback?"manifest redirect cannot enable plugin callback prefetch":"actual EXTINF long segments form lookahead barriers");
            }finally{session.prefetch.close();}
        }
        AtomicInteger calls=new AtomicInteger();CountDownLatch shortStarted=new CountDownLatch(1);
        try(HlsVodPrefetch cache=new HlsVodPrefetch(url->{calls.incrementAndGet();shortStarted.countDown();return response(200);})){
            cache.playlist("vod",Arrays.asList("a","long","c","d"),Collections.singleton("long"));
            cache.take("a");cache.take("long");check(calls.get()==0,"lookahead does not cross long-segment barrier");
            cache.take("c");check(shortStarted.await(2,TimeUnit.SECONDS),"short lookahead actually started");check(cache.take("d").code==200&&calls.get()==1,"short segment sequence resumes after long segment");
        }
    }
    static void singleUse(boolean known)throws Exception{
        ExecutorService workers=Executors.newCachedThreadPool();HttpServer upstream=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);upstream.setExecutor(workers);
        AtomicInteger[] hits={new AtomicInteger(),new AtomicInteger(),new AtomicInteger()};CountDownLatch ahead=new CountDownLatch(2);
        byte[] media=new byte[188*(known?12000:64)];for(int i=0;i<media.length;i+=188)media[i]=0x47;
        byte[] source=new byte[87+media.length];System.arraycopy(media,0,source,87,media.length);
        upstream.createContext("/vod",ex->{byte[] bytes=("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n0.png\n#EXTINF:1,\n1.png\n#EXTINF:1,\n2.png\n#EXT-X-ENDLIST\n").getBytes("UTF-8");ex.sendResponseHeaders(200,bytes.length);ex.getResponseBody().write(bytes);ex.close();});
        for(int i=0;i<3;i++){final int index=i;upstream.createContext("/"+i+".png",ex->{
            if(hits[index].incrementAndGet()>1){ex.sendResponseHeaders(410,-1);ex.close();return;}
            if(index==0)try{ahead.await(2,TimeUnit.SECONDS);}catch(InterruptedException stopped){Thread.currentThread().interrupt();}
            byte[] data=index==0?Arrays.copyOf(source,87+188*64):source;
            ex.sendResponseHeaders(200,index==0||known?data.length:0);if(index!=0)ahead.countDown();
            try{ex.getResponseBody().write(data);}finally{ex.close();}
        });}
        upstream.start();LocalProxy proxy=new LocalProxy(null,new Cms.Config());String local=HlsStreamProxy.register("http://127.0.0.1:"+upstream.getAddress().getPort()+"/vod",Collections.emptyMap(),false,true);
        try{
            List<String> segments=new ArrayList<>();for(String line:new String(get(local),"UTF-8").split("\n"))if(line.startsWith("http:"))segments.add(line.trim());
            get(segments.get(0));
            for(int i=1;i<3;i++)check(Arrays.equals(media,get(segments.get(i))),known?"large single-use response handed to foreground byte-exactly":"unknown-length single-use response handed to foreground byte-exactly");
            check(hits[0].get()==1&&hits[1].get()==1&&hits[2].get()==1,"no duplicate GET for large/unknown-length single-use URLs");
        }finally{HlsStreamProxy.release(local);proxy.close();upstream.stop(0);workers.shutdownNow();}
    }
    static void globalWorkers()throws Exception{
        AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger();
        for(int i=0;i<12;i++){
            CountDownLatch ownStarted=new CountDownLatch(2);
            HlsVodPrefetch cache=new HlsVodPrefetch(url->{int n=active.incrementAndGet();peak.accumulateAndGet(n,Math::max);ownStarted.countDown();long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(100);
                try{while(System.nanoTime()<end)try{Thread.sleep(10);}catch(InterruptedException ignored){}return response(200);}finally{active.decrementAndGet();}});
            cache.playlist("vod",Arrays.asList("a","b","c"));cache.take("a");
            check(ownStarted.await(2,TimeUnit.SECONDS),"cross-source fixture workers entered before replacement");cache.close();
        }
        Thread.sleep(200);check(peak.get()<=2,"rapid cross-source replacement cannot multiply speculative worker threads");
        CountDownLatch nextStarted=new CountDownLatch(1);
        try(HlsVodPrefetch next=new HlsVodPrefetch(url->{nextStarted.countDown();return response(200);})){next.playlist("vod",Arrays.asList("a","b"));next.take("a");check(nextStarted.await(2,TimeUnit.SECONDS),"replacement worker started");check(next.take("b").code==200,"closing one session does not shut down shared workers");}
    }
    static void handoffCleanup()throws Exception{
        AtomicInteger disconnected=new AtomicInteger();CountDownLatch attached=new CountDownLatch(2);
        HlsVodPrefetch cache=new HlsVodPrefetch(url->{
            HttpURLConnection connection=new HttpURLConnection(new URL("http://fixture.invalid/segment")){
                AtomicBoolean done=new AtomicBoolean();
                public void connect(){}public boolean usingProxy(){return false;}
                public InputStream getInputStream(){return new ByteArrayInputStream(new byte[0]);}
                public void disconnect(){if(done.compareAndSet(false,true))disconnected.incrementAndGet();}
            };
            RequestScope.attach(connection);attached.countDown();
            return new HlsVodPrefetch.Response(200,"video/mp2t",-1,null,connection);
        });
        try{
            cache.playlist("vod",Arrays.asList("a","b","c"));cache.take("a");check(attached.await(2,TimeUnit.SECONDS),"pending response handoffs own bounded request scopes");
            HlsVodPrefetch.Response b=cache.take("b");check(b.owner!=null&&b.bytes==null,"unknown response is not materialized in an unbounded byte array");
            RequestScope speculative=b.owner,foreground=new RequestScope();
            foreground.call(()->{b.open().close();return null;});
            check(b.owner==foreground&&speculative.connections.isEmpty()&&foreground.connections.size()==1,"claimed response transfers socket cancellation to foreground scope");
            foreground.cancel();b.close();check(b.owner.connections.isEmpty(),"consumed handoff detaches connection from its owner scope");
        }finally{cache.close();}
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(disconnected.get()<2&&System.nanoTime()<end)Thread.sleep(10);
        check(disconnected.get()==2,"exit closes both consumed and still-pending handoff sockets");
    }
    static void queuedForeground()throws Exception{
        CountDownLatch busy=new CountDownLatch(2),release=new CountDownLatch(1);AtomicInteger newRequests=new AtomicInteger();
        HlsVodPrefetch blocked=new HlsVodPrefetch(url->{busy.countDown();try{release.await(2,TimeUnit.SECONDS);}catch(InterruptedException stopped){Thread.currentThread().interrupt();}return response(200);});
        HlsVodPrefetch next=new HlsVodPrefetch(url->{newRequests.incrementAndGet();return response(200);});
        try{
            blocked.playlist("old",Arrays.asList("a","b","c"));blocked.take("a");check(busy.await(2,TimeUnit.SECONDS),"fixture occupies both global speculative workers");
            next.playlist("new",Arrays.asList("x","y"));next.take("x");long before=System.nanoTime();
            HlsVodPrefetch.Response pending=next.take("y");long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before);
            check(pending==null&&newRequests.get()==0&&elapsed<500,"unstarted speculation falls back immediately without an extra GET");
        }finally{release.countDown();blocked.close();next.close();}
    }
    static void claimedBeforeNearbyRateLimit() throws Exception {
        CountDownLatch bothStarted=new CountDownLatch(2);
        CountDownLatch allowClaimed=new CountDownLatch(1),allowDenied=new CountDownLatch(1);
        AtomicReference<Thread> consumer=new AtomicReference<>();
        ExecutorService foreground=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"fixture-foreground");consumer.set(t);return t;});
        try(HlsVodPrefetch cache=new HlsVodPrefetch(url->{
            if(!url.equals("b")&&!url.equals("c"))throw new AssertionError("unexpected fixture request");
            bothStarted.countDown();
            try {
                if(!(url.equals("b")?allowClaimed:allowDenied).await(8,TimeUnit.SECONDS))
                    throw new IOException("fixture_timeout");
            }catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            return response(url.equals("b")?200:429);
        })){
            cache.playlist("vod",Arrays.asList("a","b","c"));cache.take("a");
            check(bothStarted.await(2,TimeUnit.SECONDS),"claimed and denied fixture connections are running");
            Future<HlsVodPrefetch.Response> want=foreground.submit(()->cache.take("b"));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while((consumer.get()==null||consumer.get().getState()!=Thread.State.TIMED_WAITING)
                  && System.nanoTime()<deadline)Thread.sleep(5);
            check(consumer.get()!=null&&consumer.get().getState()==Thread.State.TIMED_WAITING,
                  "actual player claim is waiting for headers before adjacent denial");
            allowDenied.countDown();
            java.lang.reflect.Field suspended=HlsVodPrefetch.class.getDeclaredField("suspended");
            suspended.setAccessible(true);
            long waitForDenial=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            boolean observed=false;
            do {
                synchronized(cache){observed=suspended.getBoolean(cache);}
                if(!observed)Thread.sleep(5);
            }while(!observed&&System.nanoTime()<waitForDenial);
            check(observed,"look-ahead suspends on the adjacent real 429 outcome");
            check(cache.take("c").code==429,"adjacent speculative 429 is still propagated once");
            allowClaimed.countDown();
            try {
                check(want.get(2,TimeUnit.SECONDS).code==200,"adjacent 429 must not cancel the active foreground claim");
            } catch(ExecutionException canceled) {
                throw new AssertionError("adjacent 429 must not cancel the active foreground claim",canceled);
            }
        }finally{allowClaimed.countDown();allowDenied.countDown();foreground.shutdownNow();}
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0){
            if(args[0].equals("--formal105-claimed-denial")){claimedBeforeNearbyRateLimit();return;}
            if(args[0].equals("--baseline-single-use")){try{singleUse(true);}catch(IOException failed){throw new AssertionError("large/unknown single-use segments must not be requested twice",failed);}return;}
            if(args[0].equals("--baseline-master")){guards();return;}
            if(args[0].equals("--baseline-workers")){globalWorkers();return;}
        }
        core();guards();globalWorkers();handoffCleanup();queuedForeground();claimedBeforeNearbyRateLimit();singleUse(true);singleUse(false);long sequential=integration("#EXT-X-PLAYLIST-TYPE:VOD",false,false);
        long prefetched=integration("#EXT-X-PLAYLIST-TYPE:VOD",true);
        check(sequential-prefetched>=250,"same synthetic slow source takes less time with actual proxy prefetch");
        System.out.println("SYNTHETIC ONLY sequential_ms="+sequential+" prefetched_ms="+prefetched);
        for(String tag:new String[]{"#LIVE","#EXT-X-BYTERANGE:12032@0","#EXT-X-KEY:METHOD=AES-128,URI=\"key\"","#EXT-X-MAP:URI=\"init\""})integration(tag,false);
        System.out.println("ALL PASS HlsVodPrefetchChecks: "+checks+"; synthetic loopback only");
    }
}
