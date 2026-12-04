package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawBridge;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.json.*;

/** Real sockets, synthetic profiles; no provider, device, or real account data. */
public final class CatBridgeChecks {
    static int checks; static int port;static String secret;
    static final String A=String.join("",Collections.nCopies(64,"a")), B=String.join("",Collections.nCopies(64,"b"));
    static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    static String hex(byte[] b){StringBuilder s=new StringBuilder();for(byte v:b)s.append(String.format("%02x",v&255));return s.toString();}
    static void external()throws Exception {
        com.sun.net.httpserver.HttpServer server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        java.util.concurrent.atomic.AtomicInteger detailCalls=new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/node",ex->{
            try {
                ByteArrayOutputStream data=new ByteArrayOutputStream();byte[] b=new byte[1024];int n;
                while((n=ex.getRequestBody().read(b))!=-1)data.write(b,0,n);
                JSONObject request=new JSONObject(data.toString("UTF-8"));String path=ex.getRequestURI().getPath();
                String body="{}";int status=200;
                if(path.endsWith("/action")){
                    String action=request.optString("action");
                    status=action.equals("missing")?404:action.equals("fail")?500:200;body=request.toString();
                } else if(path.endsWith("/detail")){detailCalls.incrementAndGet();body="{\"list\":[]}";}
                else if(path.endsWith("/live"))status=405;
                else if(path.endsWith("/liveContent")){status=request.optString("url").equals("opaque")?200:400;body="#EXTM3U\n#EXTINF:-1,fixture\nhttps://fixture.invalid/live.m3u8\n";}
                else if(path.endsWith("/category")){
                    status=request.optString("id").equals("category")&&request.optInt("page")==3&&request.optString("t").equals("category")&&request.optInt("pg")==3?200:400;body="{\"list\":[]}";
                }else status=404;
                byte[] response=body.getBytes("UTF-8");ex.sendResponseHeaders(status,response.length);ex.getResponseBody().write(response);
            }catch(Exception failed){ex.sendResponseHeaders(500,-1);}finally{ex.close();}
        });server.start();
        try {
            Cms.Site site=new Cms.Site();site.type=5;site.api="http://127.0.0.1:"+server.getAddress().getPort()+"/node";
            SpiderHttpEngine engine=new SpiderHttpEngine(site);
            check(engine.supportsCustomAction(),"implemented adapter explicitly advertises action");
            check("success".equals(new JSONObject(engine.action("success")).optString("action")),"external action body contract");
            engine.action("missing");check(detailCalls.get()==1,"external missing action falls back once");
            boolean failed=false;try{engine.action("fail");}catch(IOException expected){failed=true;}
            check(failed&&detailCalls.get()==1,"external action 500 never repeats a mutation");
            check(engine.liveContent("opaque").startsWith("#EXTM3U"),"external liveContent fallback keeps opaque argument");
            check(new JSONObject(engine.category("category",3)).has("list"),"external category sends original and compatible pagination keys");
        }finally{server.stop(0);}
    }
    static void stateCopy()throws Exception {
        Path root=Files.createTempDirectory("cat-update-state"),old=root.resolve("old"),next=root.resolve("next");
        Files.createDirectories(old.resolve("nested"));byte[] opaque="{\"fixture\":\"synthetic-private-state\"}".getBytes("UTF-8");
        Files.write(old.resolve("nested/config.json"),opaque);
        java.lang.reflect.Method copy=com.pilipala.catpaw.CatPawHost.class.getDeclaredMethod("copyUpdateState",File.class,File.class,File.class,long[].class,int.class);copy.setAccessible(true);
        copy.invoke(null,old.toFile(),next.toFile(),old.toFile().getCanonicalFile(),new long[]{0,0},0);
        check(Arrays.equals(opaque,Files.readAllBytes(next.resolve("nested/config.json"))),"same-subscription update copies opaque state bytes unchanged");
        check(Arrays.equals(opaque,Files.readAllBytes(old.resolve("nested/config.json"))),"old state retained for rollback");
        boolean rejected=false;try{copy.invoke(null,old.toFile(),root.resolve("reject").toFile(),root.resolve("outside").toFile().getCanonicalFile(),new long[]{0,0},0);}
        catch(java.lang.reflect.InvocationTargetException expected){rejected=expected.getCause() instanceof IOException;}
        check(rejected,"state migration cannot read beyond selected source root");
    }
    static JSONObject request(String source,String action,JSONObject opt,String origin,boolean authorized,int expected)throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/msg").openConnection(Proxy.NO_PROXY);
        c.setRequestMethod("POST");c.setDoOutput(true);c.setConnectTimeout(3000);c.setReadTimeout(3000);
        c.setRequestProperty("X-Cat-Source",source);
        c.setRequestProperty("X-Cat-Key",authorized?hex(MessageDigest.getInstance("SHA-256").digest((secret+":"+source).getBytes("UTF-8"))):"invalid");
        if(origin!=null)c.setRequestProperty("Origin",origin);
        byte[] body=new JSONObject().put("action",action).put("opt",opt).toString().getBytes("UTF-8");
        c.setFixedLengthStreamingMode(body.length);
        try(OutputStream out=c.getOutputStream()){out.write(body);}
        try {check(c.getResponseCode()==expected,"HTTP status for "+action+" = "+expected);
            InputStream in=expected==200?c.getInputStream():c.getErrorStream();ByteArrayOutputStream out=new ByteArrayOutputStream();
            byte[] b=new byte[512];int n;while((n=in.read(b))!=-1)out.write(b,0,n);
            String text=out.toString("UTF-8");return text.startsWith("{")?new JSONObject(text):new JSONObject().put("value",new JSONTokener(text).nextValue());
        }finally{c.disconnect();}
    }
    public static void main(String[] args)throws Exception {
        System.setProperty("sun.net.http.allowRestrictedHeaders","true");
        SourceEngine basic=new SourceEngine(){
            public String home(){return "{}";}public String category(String id,int page){return "{}";}
            public String detail(String id){return "{}";}public String search(String word,int page){return "{}";}
            public boolean requiresExternalRuntime(){return false;}
        };
        check(!basic.supportsCustomAction(),"default error stub is never advertised as real action support");
        external();
        stateCopy();
        Path root=Files.createTempDirectory("cat-bridge-check");
        for(String hash:new String[]{A,B}){Files.createDirectories(root.resolve(hash));Files.write(root.resolve(hash).resolve("index.cjs"),new byte[]{1});}
        CatPawBridge.start(root.toFile());JSONObject cfg=new JSONObject(new String(Files.readAllBytes(root.resolve("bridge.json")),"UTF-8"));
        port=cfg.getInt("port");secret=cfg.getString("secret");
        CatPawBridge.handler=(hash,action,opt)->{if(action.equals("fixture"))return new JSONObject().put("source",hash);if(action.equals("fail"))throw new IOException("synthetic");throw new UnsupportedOperationException();};
        request(A,"queryProfile",new JSONObject(),null,false,403);
        request(A,"queryProfile",new JSONObject(),"https://fixture.invalid",true,403);
        request(A,"saveProfile",new JSONObject().put("fixture","synthetic"),null,true,200);
        check("synthetic".equals(request(A,"queryProfile",new JSONObject(),null,true,200).optString("fixture")),"profile roundtrip");
        check(request(B,"queryProfile",new JSONObject(),null,true,200).length()==0,"profile cannot cross source hashes");
        check(A.equals(request(A,"fixture",new JSONObject(),null,true,200).optString("source")),"handler receives authenticated source");
        request(A,"unknown",new JSONObject(),null,true,501);request(A,"fail",new JSONObject(),null,true,500);
        List<LiveCatalog.Source> live=LiveCatalog.sources("{\"lives\":[{\"name\":\"fixture\",\"type\":5,\"api\":\"https://fixture.invalid/spider/live/1\",\"url\":\"opaque\"}]}","https://fixture.invalid/config");
        check(live.size()==1&&live.get(0).plugin!=null&&live.get(0).plugin.type==5&&!GoldEngine.isGold(live.get(0).plugin),"live plugin identity and explicit engine type survive builtin insertion");
        check("opaque".equals(live.get(0).url),"live argument stays opaque");
        System.out.println("ALL PASS CatBridgeChecks: "+checks);
    }
}
