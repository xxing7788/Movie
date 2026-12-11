package com.pilipala.marcomovie;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.datasource.*;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Actual loopback HLS + Media3 adapter, synthetic bytes only; no TV/provider/real account. */
public final class HlsStreamingContinuityChecks {
    static int checks;
    static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    static byte[] ts(int packets){byte[] value=new byte[188*packets];for(int i=0;i<packets;i++){value[i*188]=0x47;value[i*188+1]=(byte)i;}return value;}
    static byte[] prepend(byte[] media,int length){byte[] value=new byte[length+media.length];Arrays.fill(value,0,length,(byte)0x2a);System.arraycopy(media,0,value,length,media.length);return value;}
    static final class RecordingSource implements DataSource {
        DataSpec actual;int opens;
        public long open(DataSpec spec){actual=spec;opens++;return C.LENGTH_UNSET;}
        public int read(byte[] b,int offset,int length){return C.RESULT_END_OF_INPUT;}
        public void close(){}public Uri getUri(){return actual==null?null:actual.uri;}
        public Map<String,List<String>> getResponseHeaders(){return Collections.emptyMap();}
        public void addTransferListener(TransferListener listener){}
    }
    static void ranges()throws Exception {
        int previous=ProxyAddress.port;ProxyAddress.port=19978;
        try {
            for(String path:new String[]{"/hls?sid=synthetic&t=0","/seg?sid=synthetic&t=1","/seg?sid=synthetic&t=2&raw=1"}){
                RecordingSource source=new RecordingSource();DataSource adapter=new MoviePlayer.ChunkedProxyDataSource(source);
                DataSpec spec=new DataSpec(Uri.parse(ProxyAddress.base()+path),0,C.LENGTH_UNSET);adapter.open(spec);
                check(!source.actual.httpRequestHeaders.containsKey("Range"),"HLS segment must not inherit synthetic progressive Range: "+path);
                check(source.actual==spec&&!source.actual.httpRequestHeaders.containsKey("X-Movie-Chunked-Client"),"HLS resource keeps original Media3 request unchanged");adapter.close();
            }
            RecordingSource source=new RecordingSource();DataSource adapter=new MoviePlayer.ChunkedProxyDataSource(source);
            DataSpec bounded=new DataSpec.Builder().setUri(ProxyAddress.base()+"/seg?sid=synthetic&t=3").setPosition(1024).setLength(1880).build();adapter.open(bounded);
            check(source.actual==bounded&&source.actual.position==1024&&source.actual.length==1880,"real HLS byte-range boundaries survive unchanged");adapter.close();
            source=new RecordingSource();adapter=new MoviePlayer.ChunkedProxyDataSource(source);
            adapter.open(new DataSpec(Uri.parse(ProxyAddress.base()+"/proxy?do=synthetic-progressive"),0,C.LENGTH_UNSET));
            check("bytes=0-".equals(source.actual.httpRequestHeaders.get("Range"))&&"1".equals(source.actual.httpRequestHeaders.get("X-Movie-Chunked-Client")),"progressive netdisk chunk negotiation remains enabled");adapter.close();
            check(!HlsStreamProxy.isListenerHlsRoute("https://example.invalid/seg")&&!HlsStreamProxy.isListenerHlsRoute("http://127.0.0.1:35455/seg")
                    &&!HlsStreamProxy.isListenerHlsRoute(ProxyAddress.base()+"/proxy?url=/seg")&&!HlsStreamProxy.isListenerHlsRoute("http://user@127.0.0.1:19978/seg"),"HLS route classifier does not match remote/other helper/query/userinfo addresses");
        }finally{ProxyAddress.port=previous;}
    }
    static void prefix()throws Exception {
        byte[] buffer=new byte[HlsStreamProxy.PROBE_LIMIT];
        for(int offset:new int[]{0,87,4094,HlsStreamProxy.PROBE_LIMIT-377}){
            byte[] value=prepend(ts(4),offset);ByteArrayInputStream input=new ByteArrayInputStream(value);int n=HlsStreamProxy.readProbePrefix(input,buffer);
            check(HlsStreamProxy.findTsSyncOffset(buffer,n)==offset,"incremental TS detection spans read boundaries at offset "+offset);
            ByteArrayOutputStream restored=new ByteArrayOutputStream();restored.write(buffer,offset,n-offset);byte[] tail=new byte[8192];int count;while((count=input.read(tail))!=-1)restored.write(tail,0,count);
            check(Arrays.equals(ts(4),restored.toByteArray()),"early prefix forwarding loses no TS bytes at offset "+offset);
        }
        byte[] random=new byte[100000];Arrays.fill(random,(byte)0x2a);random[0]=0x47;random[188]=0x47;
        ByteArrayInputStream input=new ByteArrayInputStream(random);int n=HlsStreamProxy.readProbePrefix(input,buffer);
        check(n==HlsStreamProxy.PROBE_LIMIT&&input.available()==random.length-n,"two coincidental sync bytes cannot end the probe early; 64KiB cap is retained");
        InputStream zeroOnce=new FilterInputStream(new ByteArrayInputStream(ts(4))){boolean once;public int read(byte[] b,int o,int l)throws IOException{if(!once){once=true;return 0;}return super.read(b,o,l);}};
        check(HlsStreamProxy.readProbePrefix(zeroOnce,buffer)==188*4,"zero-length read makes progress without spinning");
        check(HlsStreamProxy.readProbePrefix(new ByteArrayInputStream(new byte[0]),buffer)==0,"empty body remains empty");
        List<Boolean> raw=new ArrayList<>();
        HlsStreamProxy.rewritePlaylist("#EXTM3U\n#EXTINF:4,\nclip.png\n#EXTINF:4,\n#EXT-X-BYTERANGE:200@20\nclip.png\n#EXTINF:4,\nclip.png\n",
                "https://fixture.invalid/movie.m3u8",false,(url,playlist,opaque)->{raw.add(opaque);return url;});
        check(raw.equals(Arrays.asList(false,true,false)),"only the explicit byte-range entry is opaque even when the playlist reuses its URL");
    }
    static byte[] all(InputStream input)throws IOException {ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;while((n=input.read(b))!=-1)out.write(b,0,n);return out.toByteArray();}
    static void slowSegment(boolean throughPlayerAdapter,boolean knownLength,boolean rawMode)throws Exception {
        byte[] media=ts(400),disguised=prepend(media,87);CountDownLatch burst=new CountDownLatch(1),releaseTail=new CountDownLatch(1);
        AtomicReference<String> range=new AtomicReference<>();ExecutorService httpWorkers=Executors.newCachedThreadPool(),reader=Executors.newSingleThreadExecutor();
        HttpServer upstream=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);upstream.setExecutor(httpWorkers);
        upstream.createContext("/movie.m3u8",ex->{byte[] text=("#EXTM3U\n#EXT-X-TARGETDURATION:16\n"+(rawMode?"#EXT-X-KEY:METHOD=AES-128,URI=\"secret.key\"\n":"")+"#EXTINF:16,\nclip.png\n#EXT-X-ENDLIST\n").getBytes(StandardCharsets.UTF_8);ex.getResponseHeaders().add("Content-Type","application/vnd.apple.mpegurl");ex.sendResponseHeaders(200,text.length);try(OutputStream out=ex.getResponseBody()){out.write(text);}finally{ex.close();}});
        upstream.createContext("/clip.png",ex->{
            range.set(ex.getRequestHeaders().getFirst("Range"));ex.getResponseHeaders().add("Content-Type","image/png");ex.sendResponseHeaders(200,knownLength?disguised.length:0);
            try(OutputStream out=ex.getResponseBody()){
                int first=87+188*4;out.write(disguised,0,first);out.flush();burst.countDown();
                try{releaseTail.await(8,TimeUnit.SECONDS);}catch(InterruptedException stopped){Thread.currentThread().interrupt();}
                out.write(disguised,first,disguised.length-first);
            }finally{ex.close();}
        });upstream.start();LocalProxy local=new LocalProxy(null,new Cms.Config());CompletableFuture<Integer> firstByte=new CompletableFuture<>();
        try {
            String playlist=HlsStreamProxy.register("http://127.0.0.1:"+upstream.getAddress().getPort()+"/movie.m3u8",Collections.emptyMap(),false);
            HttpURLConnection manifest=(HttpURLConnection)new URL(playlist).openConnection(Proxy.NO_PROXY);manifest.setReadTimeout(3000);String raw;
            try(InputStream in=manifest.getInputStream()){raw=new String(all(in),StandardCharsets.UTF_8);}finally{manifest.disconnect();}
            String segment=null;for(String line:raw.split("\n"))if(line.startsWith("http://127.0.0.1:")){segment=line.trim();break;}check(segment!=null,"actual production playlist rewriter produces a local segment");final String address=segment;
            Future<byte[]> body=reader.submit(()->{
                if(throughPlayerAdapter){
                    DataSource ds=new MoviePlayer.ChunkedProxyDataSource.Factory(new DefaultHttpDataSource.Factory().setConnectTimeoutMs(3000).setReadTimeoutMs(5000)).createDataSource();
                    try{ds.open(new DataSpec(Uri.parse(address),0,C.LENGTH_UNSET));ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;
                        while((n=ds.read(b,0,b.length))!=C.RESULT_END_OF_INPUT){if(n>0){firstByte.complete(b[0]&255);out.write(b,0,n);}}return out.toByteArray();
                    }finally{ds.close();}
                }
                HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection(Proxy.NO_PROXY);c.setConnectTimeout(3000);c.setReadTimeout(5000);
                try(InputStream in=c.getInputStream()){int first=in.read();firstByte.complete(first);ByteArrayOutputStream out=new ByteArrayOutputStream();if(first>=0)out.write(first);out.write(all(in));return out.toByteArray();}finally{c.disconnect();}
            });
            check(burst.await(4,TimeUnit.SECONDS),"upstream sends confirmed media prefix then deliberately holds its tail");
            boolean early;int first=-1;try{first=firstByte.get(2,TimeUnit.SECONDS);early=true;}catch(TimeoutException expected){early=false;}
            releaseTail.countDown();byte[] received=body.get(5,TimeUnit.SECONDS);
            check(early,"media prefix should be forwarded before slow segment tail");
            check(first==(rawMode?0x2a:0x47)&&Arrays.equals(rawMode?disguised:media,received),rawMode
                    ?"raw encrypted-segment route preserves opaque bytes without prefix stripping"
                    :"real player-adapter/HLS-proxy path strips disguise and preserves full media bytes");
            if(throughPlayerAdapter)check(range.get()==null,"normal player HLS request does not turn into Range bytes=0- upstream");
        }finally{releaseTail.countDown();local.close();upstream.stop(0);reader.shutdownNow();httpWorkers.shutdownNow();}
    }
    public static void main(String[] args)throws Exception {
        if(args.length>0&&args[0].equals("--baseline-prefix")){slowSegment(false,true,false);return;}
        if(args.length>0&&args[0].equals("--baseline-range")){ranges();return;}
        ranges();prefix();
        for(boolean known:new boolean[]{true,false})for(boolean raw:new boolean[]{false,true})slowSegment(true,known,raw);
        System.out.println("ALL PASS HlsStreamingContinuityChecks: "+checks+"; synthetic streaming only, not real provider/device playback");
    }
}
