package com.pilipala.marcomovie;
import android.net.Uri;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import com.sun.net.httpserver.HttpServer;
import java.net.*;import java.io.*;import java.nio.charset.StandardCharsets;import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
import okhttp3.OkHttpClient;

/** Actual current Gold context + HLS proxy + prefetch; only synthetic local endpoints. */
public final class GoldAuthenticatedPrefetchChecks {
 static int checks;
 static String querySid(String address){for(String part:URI.create(address).getQuery().split("&"))if(part.startsWith("sid="))return part.substring(4);throw new AssertionError("fixture sid missing");}
 static void check(boolean b,String label){if(!b)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
 static byte[] all(InputStream in)throws IOException {
  ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] part=new byte[4096];int n;
  while((n=in.read(part))!=-1)out.write(part,0,n);return out.toByteArray();
 }
 static void slowSpeculativeTail(boolean revoke, boolean truncated, int repetitions)throws Exception {
  byte[] ts=new byte[188*200];for(int i=0;i<200;i++){ts[i*188]=0x47;ts[i*188+1]=(byte)(i+1);}
  // Known Content-Length below the lookahead cache limit: this used to wait for the whole body.
  byte[] disguised=new byte[87+ts.length];Arrays.fill(disguised,0,87,(byte)0x43);System.arraycopy(ts,0,disguised,87,ts.length);
  AtomicIntegerArray requests=new AtomicIntegerArray(repetitions);AtomicInteger denied=new AtomicInteger();
  CountDownLatch[] prefixSent=new CountDownLatch[repetitions],releaseTail=new CountDownLatch[repetitions];
  for(int i=0;i<repetitions;i++){prefixSent[i]=new CountDownLatch(1);releaseTail[i]=new CountDownLatch(1);}
  int segmentCount=2+4*(repetitions-1);
  ExecutorService workers=Executors.newCachedThreadPool(),reader=Executors.newSingleThreadExecutor();
  HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(workers);
  server.createContext("/api",e->{e.getResponseHeaders().add("Set-Cookie","prefetch_fixture=synthetic; Path=/");GoldTransportChecks.respond(e,200,"{}");});
  server.createContext("/",e->{
   String cookie=e.getRequestHeaders().getFirst("Cookie");
   if(cookie==null||!cookie.contains("prefetch_fixture=synthetic")){denied.incrementAndGet();GoldTransportChecks.respond(e,401,"fixture cookie missing");return;}
   String path=e.getRequestURI().getPath();
   if(path.equals("/movie.m3u8")){
    StringBuilder manifest=new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:4\n");
    for(int i=0;i<segmentCount;i++)manifest.append("#EXTINF:4,\n").append(i).append(i%4==1?".png\n":".ts\n");
    GoldTransportChecks.respond(e,200,manifest.append("#EXT-X-ENDLIST\n").toString());return;
   }
   if(path.endsWith(".ts")){e.sendResponseHeaders(200,ts.length);try(OutputStream out=e.getResponseBody()){out.write(ts);}finally{e.close();}return;}
   int index=(Integer.parseInt(path.substring(1,path.length()-4))-1)/4;
   if(requests.incrementAndGet(index)!=1){GoldTransportChecks.respond(e,410,"fixture single-use URL already served");return;}
   e.getResponseHeaders().add("Content-Type","image/png");e.sendResponseHeaders(200,disguised.length);
   try(OutputStream out=e.getResponseBody()){
    int n=87+188*8;out.write(disguised,0,n);out.flush();prefixSent[index].countDown();
    try{if(releaseTail[index].await(12,TimeUnit.SECONDS)&&!truncated)out.write(disguised,n,disguised.length-n);}
    catch(InterruptedException stop){Thread.currentThread().interrupt();}
   }finally{e.close();}
  });
  server.start();String remote="http://127.0.0.1:"+server.getAddress().getPort();
  GoldReloginChecks.PrefsFixture prefs=new GoldReloginChecks.PrefsFixture();
  prefs.values.put(Prefs.GOLD_TOKEN,"synthetic-fixture-account");prefs.values.put(Prefs.GOLD_DEVICE,"synthetic-fixture-device");
  MainActivity activity=GoldAccountBoundaryChecks.activity(prefs);LocalProxy proxy=new LocalProxy(null,new Cms.Config());String playlist=null;
  try{
   GoldAccountBoundaryChecks.request(remote+"/api",Collections.emptyMap());
   Map<String,String> headers=GoldScopedMediaChecks.headers(activity,remote+"/movie.m3u8");
   GoldMediaContext context=GoldMediaContext.fromHeaders(headers);check(context!=null,"Gold slow-tail fixture uses real scoped cookie transport");
   playlist=HlsStreamProxy.register(remote+"/movie.m3u8",headers,false,true);
   List<String> segments=new ArrayList<>();for(String line:new String(GoldScopedMediaChecks.fetch(playlist,null),StandardCharsets.UTF_8).split("\n"))if(!line.isEmpty()&&!line.startsWith("#"))segments.add(line);
   check(segments.size()==segmentCount,"fixture manifest keeps the expected segment cadence");
   for(int i=0;i<segmentCount;i++){
    if(i%4!=1){
     check(Arrays.equals(ts,GoldScopedMediaChecks.fetch(segments.get(i),null)),"ordinary segment starts/continues look-ahead unchanged");
     continue;
    }
    int pulse=(i-1)/4;
    check(prefixSent[pulse].await(4,TimeUnit.SECONDS),"speculative upstream sent prefix and is holding the tail at media second "+(4*i));
    final String address=segments.get(i);
    CompletableFuture<Integer> firstByte=new CompletableFuture<>();
   Future<byte[]> playback=reader.submit(()->{
    HttpURLConnection conn=(HttpURLConnection)new URL(address).openConnection(Proxy.NO_PROXY);
    conn.setConnectTimeout(4000);conn.setReadTimeout(7000);
    try(InputStream in=conn.getInputStream()){
     ByteArrayOutputStream bytes=new ByteArrayOutputStream();int first=in.read();firstByte.complete(first);
     if(first>=0)bytes.write(first);bytes.write(all(in));return bytes.toByteArray();
    }catch(IOException failed){firstByte.completeExceptionally(failed);throw failed;}
    finally{conn.disconnect();}
   });
   int first;
   try{first=firstByte.get(3,TimeUnit.SECONDS);}
   catch(TimeoutException late){throw new AssertionError("foreground must receive prefetched Gold bytes before a stalled segment tail",late);}
   check(first==0x47,"foreground receives cleaned TS before a stalled prefetched tail");
   if(revoke)context.close();else releaseTail[pulse].countDown();
   if(revoke||truncated){
    boolean surfaced=false;
    try{surfaced=playback.get(4,TimeUnit.SECONDS).length<ts.length;}
    catch(ExecutionException stopped){surfaced=stopped.getCause() instanceof IOException;}
    check(surfaced,revoke?"account context closure promptly aborts the claimed stream":"premature upstream EOF never becomes a complete cached segment");
   }else check(Arrays.equals(ts,playback.get(5,TimeUnit.SECONDS)),"streaming handoff preserves the full segment and byte order");
    check(requests.get(pulse)==1&&denied.get()==0,"one authenticated GET supplies the partial and final segment bytes");
   }
  }finally{for(CountDownLatch tail:releaseTail)tail.countDown();if(playlist!=null)HlsStreamProxy.release(playlist);GoldAccountBoundaryChecks.detach(activity);proxy.close();server.stop(0);reader.shutdownNow();workers.shutdownNow();}
 }
 static HttpURLConnection open(String address,String range)throws IOException {
  HttpURLConnection connection=(HttpURLConnection)new URL(address).openConnection(Proxy.NO_PROXY);
  connection.setConnectTimeout(4000);connection.setReadTimeout(5000);
  if(range!=null)connection.setRequestProperty("Range",range);
  return connection;
 }
 static void resumeAfterTruncatedSegment(boolean prefetch)throws Exception {
  final int prefix=87, partial=188*8;
  byte[] ts=new byte[188*25];for(int i=0;i<ts.length;i++)ts[i]=(byte)(i%188==0?0x47:i%251);
  byte[] wire=new byte[prefix+ts.length];Arrays.fill(wire,0,prefix,(byte)0x2a);System.arraycopy(ts,0,wire,prefix,ts.length);
  AtomicReference<String> receivedRange=new AtomicReference<>();AtomicInteger requests=new AtomicInteger();
  AtomicInteger denied=new AtomicInteger();AtomicInteger replyMode=new AtomicInteger();
  ExecutorService workers=Executors.newCachedThreadPool();
  HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(workers);
  server.createContext("/api",e->{e.getResponseHeaders().add("Set-Cookie","resume_fixture=synthetic; Path=/");GoldTransportChecks.respond(e,200,"{}");});
  server.createContext("/",e->{
   String cookie=e.getRequestHeaders().getFirst("Cookie");
   if(cookie==null||!cookie.contains("resume_fixture=synthetic")){denied.incrementAndGet();GoldTransportChecks.respond(e,401,"fixture cookie missing");return;}
   String path=e.getRequestURI().getPath();
   if(path.equals("/movie.m3u8")) {GoldTransportChecks.respond(e,200,"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nwarmup.ts\n#EXTINF:4,\nclip.png\n#EXT-X-ENDLIST\n");return;}
   if(path.equals("/warmup.ts")){e.sendResponseHeaders(200,ts.length);try(OutputStream out=e.getResponseBody()){out.write(ts);}finally{e.close();}return;}
   if(!path.equals("/clip.png")){GoldTransportChecks.respond(e,404,"fixture route missing");return;}
   String range=e.getRequestHeaders().getFirst("Range");receivedRange.set(range);requests.incrementAndGet();
   e.getResponseHeaders().add("Content-Type","image/png");
   if(range==null||replyMode.get()==1){e.sendResponseHeaders(200,wire.length);try(OutputStream out=e.getResponseBody()){out.write(wire,0,range==null?prefix+partial:wire.length);}finally{e.close();}return;}
   String[] bounds=range.substring(6).split("-",-1);
   int start=Integer.parseInt(bounds[0]), end=bounds[1].isEmpty()?wire.length-1:Math.min(wire.length-1,Integer.parseInt(bounds[1]));
   if(start>=wire.length){e.getResponseHeaders().add("Content-Range","bytes */"+wire.length);e.sendResponseHeaders(416,-1);e.close();return;}
   if(replyMode.get()==2)start--;
   e.getResponseHeaders().add("Content-Range","bytes "+start+"-"+end+"/"+wire.length);e.sendResponseHeaders(206,end-start+1);
   try(OutputStream out=e.getResponseBody()){out.write(wire,start,end-start+1);}finally{e.close();}
  });
  server.start();String base="http://127.0.0.1:"+server.getAddress().getPort();
  GoldReloginChecks.PrefsFixture prefs=new GoldReloginChecks.PrefsFixture();
  prefs.values.put(Prefs.GOLD_TOKEN,"synthetic-resume-account");prefs.values.put(Prefs.GOLD_DEVICE,"synthetic-resume-device");
  MainActivity activity=GoldAccountBoundaryChecks.activity(prefs);LocalProxy proxy=new LocalProxy(null,new Cms.Config());String playlist=null;
  OkHttpClient client=new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
          .connectTimeout(4,TimeUnit.SECONDS).readTimeout(5,TimeUnit.SECONDS).build();
  try{
   GoldAccountBoundaryChecks.request(base+"/api",Collections.emptyMap());
   Map<String,String> headers=GoldScopedMediaChecks.headers(activity,base+"/movie.m3u8");
   playlist=HlsStreamProxy.register(base+"/movie.m3u8",headers,false,prefetch);
   List<String> segments=new ArrayList<>();for(String line:new String(GoldScopedMediaChecks.fetch(playlist,null),StandardCharsets.UTF_8).split("\n"))if(line.startsWith("http://"))segments.add(line);
   check(Arrays.equals(ts,GoldScopedMediaChecks.fetch(segments.get(0),null)),"warm-up advances the real HLS relay");
   String url=segments.get(1);ByteArrayOutputStream joined=new ByteArrayOutputStream();
   OkHttpDataSource.Factory factory=new OkHttpDataSource.Factory(GoldMediaContext.fromHeaders(headers).client(client,url));
   DataSource source=new MoviePlayer.ChunkedProxyDataSource(factory.createDataSource());
   DataSpec spec=new DataSpec(Uri.parse(url));byte[] bytes=new byte[293];
   try{
    check(source.open(spec)==ts.length,"initial Gold chunk advertises the stripped length to Media3");
    int n;try{while((n=source.read(bytes,0,bytes.length))!=-1)joined.write(bytes,0,n);}catch(IOException expectedDrop){/* fixture cuts a known-length HTTP body */}
   }finally{source.close();}
   check(joined.size()==partial&&Arrays.equals(joined.toByteArray(),Arrays.copyOf(ts,partial)),"truncated Gold chunk delivered only playable prefix bytes");
   try{
    long remaining=source.open(spec.subrange(joined.size()));
    check(("bytes="+(partial+prefix)+"-").equals(receivedRange.get()),"Gold retry must shift the upstream byte range by the stripped prefix");
    String contentRange=null;for(Map.Entry<String,List<String>> header:source.getResponseHeaders().entrySet())
     if("Content-Range".equalsIgnoreCase(header.getKey())&&!header.getValue().isEmpty())contentRange=header.getValue().get(0);
    check(remaining==ts.length-partial&&("bytes "+partial+"-"+(ts.length-1)+"/"+ts.length).equals(contentRange),"retry uses stripped coordinates on the player side");
    int n;while((n=source.read(bytes,0,bytes.length))!=-1)joined.write(bytes,0,n);
   }finally{source.close();}
   check(Arrays.equals(ts,joined.toByteArray()),"simulated disconnect and actual Media3 data source resume reproduce the exact original TS bytes");
   HttpURLConnection bounded=open(url,"bytes=400-499");
   try(InputStream in=bounded.getInputStream()){
    check(("bytes="+(400+prefix)+"-"+(499+prefix)).equals(receivedRange.get()),"closed range translates both ends upstream");
    check(Arrays.equals(Arrays.copyOfRange(ts,400,500),all(in)),"closed range returns only requested playable bytes");
   }finally{bounded.disconnect();}
   HttpURLConnection eof=open(url,"bytes="+ts.length+"-");
   try{check(eof.getResponseCode()==416&&("bytes */"+ts.length).equals(eof.getHeaderField("Content-Range")),"range-at-EOF reports the stripped resource length");}finally{eof.disconnect();}
   replyMode.set(1);HttpURLConnection ignored=open(url,"bytes=400-");
   try(InputStream in=ignored.getInputStream()){
    check(ignored.getResponseCode()==200&&ignored.getContentLength()==ts.length&&Arrays.equals(ts,all(in)),"upstream that ignores Range still returns the same stripped representation for client-side skipping");
   }finally{ignored.disconnect();}
   replyMode.set(2);HttpURLConnection wrong=open(url,"bytes=400-");
   try{check(wrong.getResponseCode()==502,"inconsistent upstream partial content is rejected before corrupting the decoder");}finally{wrong.disconnect();}
   check(requests.get()==6&&denied.get()==0,"resume sends no extra GETs and stays in the same Gold cookie context");
   replyMode.set(0);HttpURLConnection raw=open(url+"&raw=1","bytes=20-99");
   try(InputStream in=raw.getInputStream()){
    check("bytes=20-99".equals(receivedRange.get())&&Arrays.equals(Arrays.copyOfRange(wire,20,100),all(in)),"explicit playlist byte range stays in wire coordinates even for a previously cleaned URL");
   }finally{raw.disconnect();}
  }finally{if(playlist!=null)HlsStreamProxy.release(playlist);GoldAccountBoundaryChecks.detach(activity);proxy.close();server.stop(0);workers.shutdownNow();client.dispatcher().executorService().shutdownNow();client.connectionPool().evictAll();}
 }
 public static void main(String[] args)throws Exception{
  if(args.length==1&&args[0].equals("--formal105-slow-tail")){slowSpeculativeTail(false,false,3);return;}
  if(args.length==1&&args[0].equals("--range-resume")){resumeAfterTruncatedSegment(true);resumeAfterTruncatedSegment(false);return;}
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
   check(session.prefetch.started>=2&&session.prefetch.hits+session.prefetch.streamedHandoffs>0,"Gold context transport does not silently bypass active prefetch");
   check(denied.get()==0,"all foreground and speculative requests retain synthetic account cookie");boolean once=true;for(int i=0;i<6;i++)once&=gets.get(i)==1;check(once,"no second GET for consumed prefetched segments");HlsStreamProxy.release(playlist);check(!sessions.containsKey(sid),"exit removes this exact HLS prefetch session");
  }finally{if(playlist!=null)HlsStreamProxy.release(playlist);GoldAccountBoundaryChecks.detach(activity);proxy.close();server.stop(0);workers.shutdownNow();}
  slowSpeculativeTail(false,false,3);slowSpeculativeTail(false,true,1);slowSpeculativeTail(true,false,1);
  resumeAfterTruncatedSegment(true);resumeAfterTruncatedSegment(false);
  System.out.println("ALL PASS GoldAuthenticatedPrefetchChecks: "+checks+"; current compiled production, synthetic loopback only; NOT provider or TV stability proof");
 }
}
