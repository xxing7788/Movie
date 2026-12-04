package com.pilipala.marcomovie;
import com.sun.net.httpserver.HttpServer;
import java.net.*;import java.io.*;import java.nio.charset.StandardCharsets;import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;

/** Actual current Gold context + HLS proxy + prefetch; only synthetic local endpoints. */
public final class GoldAuthenticatedPrefetchChecks {
 static int checks;
 static String querySid(String address){for(String part:URI.create(address).getQuery().split("&"))if(part.startsWith("sid="))return part.substring(4);throw new AssertionError("fixture sid missing");}
 static void check(boolean b,String label){if(!b)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
 public static void main(String[] args)throws Exception{
  byte[] ts=new byte[188*200];for(int i=0;i<200;i++){ts[i*188]=0x47;ts[i*188+1]=(byte)i;}
  AtomicIntegerArray gets=new AtomicIntegerArray(8);AtomicInteger denied=new AtomicInteger();CountDownLatch ahead=new CountDownLatch(2);
  ExecutorService workers=Executors.newCachedThreadPool();HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(workers);
  server.createContext("/api",e->{e.getResponseHeaders().add("Set-Cookie","prefetch_fixture=synthetic; Path=/");GoldTransportChecks.respond(e,200,"{\"code\":200}");});
  server.createContext("/",e->{
   String cookie=e.getRequestHeaders().getFirst("Cookie");if(cookie==null||!cookie.contains("prefetch_fixture=synthetic")){denied.incrementAndGet();GoldTransportChecks.respond(e,401,"synthetic cookie missing");return;}
   String path=e.getRequestURI().getPath();if(path.equals("/movie.m3u8")){
    StringBuilder manifest=new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:4\n");for(int i=0;i<8;i++)manifest.append("#EXTINF:4,\n").append(i).append(".ts\n");manifest.append("#EXT-X-ENDLIST\n");GoldTransportChecks.respond(e,200,manifest.toString());return;
   }
   int index=Integer.parseInt(path.substring(1,path.length()-3));gets.incrementAndGet(index);if(index==1||index==2)ahead.countDown();e.getResponseHeaders().set("Content-Type","video/mp2t");e.sendResponseHeaders(200,ts.length);try(OutputStream out=e.getResponseBody()){out.write(ts);}finally{e.close();}
  });server.start();String base="http://127.0.0.1:"+server.getAddress().getPort();
  GoldReloginChecks.PrefsFixture prefs=new GoldReloginChecks.PrefsFixture();prefs.values.put(Prefs.GOLD_TOKEN,"synthetic-fixture-account");prefs.values.put(Prefs.GOLD_DEVICE,"synthetic-fixture-device");MainActivity activity=GoldAccountBoundaryChecks.activity(prefs);LocalProxy proxy=new LocalProxy(null,new Cms.Config());String playlist=null;
  try{
   GoldAccountBoundaryChecks.request(base+"/api",Collections.emptyMap());Map<String,String> headers=GoldScopedMediaChecks.headers(activity,base+"/movie.m3u8");check(GoldMediaContext.fromHeaders(headers)!=null,"current explicit Gold media context bound");
   // Enable the feature explicitly for this local fixture, not by weakening remote-origin policy.
   playlist=HlsStreamProxy.register(base+"/movie.m3u8",headers,false,true);String text=new String(GoldScopedMediaChecks.fetch(playlist,null),StandardCharsets.UTF_8);List<String> segments=new ArrayList<>();for(String line:text.split("\n"))if(!line.isEmpty()&&!line.startsWith("#"))segments.add(line);check(segments.size()==8,"real manifest rewrite preserves all synthetic segments");
   java.lang.reflect.Field registry=HlsStreamProxy.class.getDeclaredField("SESSIONS");registry.setAccessible(true);Map<?,?> sessions=(Map<?,?>)registry.get(null);String sid=querySid(playlist);HlsStreamProxy.Session session=(HlsStreamProxy.Session)sessions.get(sid);check(session!=null&&session.prefetch!=null,"real HLS session owns the original prefetch implementation");
   check(Arrays.equals(ts,GoldScopedMediaChecks.fetch(segments.get(0),null)),"foreground Gold segment keeps exact bytes and cookie context");check(ahead.await(3,TimeUnit.SECONDS),"two real speculative Gold HTTP requests start before being requested by player");
   for(int i=1;i<6;i++)check(Arrays.equals(ts,GoldScopedMediaChecks.fetch(segments.get(i),null)),"prefetched Gold segment "+i+" preserves exact bytes");
   check(session.prefetch.started>=2&&session.prefetch.hits>0,"Gold context transport does not silently bypass active prefetch");
   check(denied.get()==0,"all foreground and speculative requests retain synthetic account cookie");boolean once=true;for(int i=0;i<6;i++)once&=gets.get(i)==1;check(once,"no second GET for consumed prefetched segments");HlsStreamProxy.release(playlist);check(!sessions.containsKey(sid),"exit removes this exact HLS prefetch session");
   System.out.println("ALL PASS GoldAuthenticatedPrefetchChecks: "+checks+"; current compiled production, synthetic loopback only; NOT provider or TV stability proof");
  }finally{if(playlist!=null)HlsStreamProxy.release(playlist);GoldAccountBoundaryChecks.detach(activity);proxy.close();server.stop(0);workers.shutdownNow();}
 }
}
