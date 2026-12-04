package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawHost;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Field;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Synthetic proxy capability and HTTP guard only. Never sends real credentials. */
public final class CatPlaybackHeaderChecks {
    static int checks;
    static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    static int read(String address,Map<String,String> headers)throws Exception{
        // Desktop JDK silently drops Origin as a restricted header; Android doesn't.
        // Use a raw loopback fixture request to reproduce the Android wire semantics.
        URI uri=new URI(address);
        try(Socket socket=new Socket("127.0.0.1",uri.getPort())){
            socket.setSoTimeout(2000);StringBuilder request=new StringBuilder("GET ")
                    .append(uri.getRawPath()).append(uri.getRawQuery()==null?"":"?"+uri.getRawQuery())
                    .append(" HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n");
            for(Map.Entry<String,String> e:headers.entrySet())request.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            request.append("\r\n");socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
            return Integer.parseInt(reader.readLine().split(" ")[1]);
        }
    }
    public static void main(String[] args)throws Exception{
        Field endpoint=CatPawHost.class.getDeclaredField("endpoint");endpoint.setAccessible(true);Object previous=endpoint.get(null);
        String secret=String.join("",Collections.nCopies(64,"a")),hash=String.join("",Collections.nCopies(64,"b"));
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{boolean forbidden=exchange.getRequestHeaders().getFirst("Origin")!=null;
            byte[] b=(forbidden?"{\"error\":\"forbidden\"}":"#EXTM3U\n#EXT-X-ENDLIST\n").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(forbidden?403:200,b.length);exchange.getResponseBody().write(b);exchange.close();});
        server.start();
        try{
            String base="http://127.0.0.1:"+server.getAddress().getPort()+"/"+secret;
            endpoint.set(null,base);
            String media=base+"/"+hash+"/spider/demo/3/proxy/master.m3u8?fixture=1";
            Map<String,String> original=new LinkedHashMap<>();original.put("oRiGiN","https://fixture.invalid");original.put("HOST","fixture.invalid");
            original.put("Referer","https://fixture.invalid/");original.put("Cookie","fixture-cookie");original.put("User-Agent","fixture-agent");original.put("Authorization","fixture-account");
            Map<String,String> fixed=CatPawHost.playbackHeaders(media,original);
            check(!fixed.containsKey("oRiGiN")&&!fixed.containsKey("HOST"),"own proxy does not receive misleading browser Origin/Host");
            check(fixed.get("Referer").equals(original.get("Referer"))&&fixed.get("Cookie").equals("fixture-cookie")
                    &&fixed.get("Authorization").equals("fixture-account"),"media-required Referer/Cookie/authorization remain intact");
            check(original.size()==6,"caller metadata remains unchanged for other qualities and requests");
            Map<String,String> originOnly=Collections.singletonMap("Origin","https://fixture.invalid");
            check(read(media,originOnly)==403,"original native media request reproduces local Origin rejection");
            check(read(media,CatPawHost.playbackHeaders(media,originOnly))==200,"native request succeeds after scoped transport-header correction");
            for(String other:new String[]{
                "https://cdn.fixture.invalid/movie.m3u8",base.replace("127.0.0.1","127.0.0.1.fixture.invalid")+"/"+hash+"/proxy/a",
                base.replace(secret,String.join("",Collections.nCopies(64,"c")))+"/"+hash+"/proxy/a",
                "http://127.0.0.1:1/"+secret+"/"+hash+"/proxy/a",base+"/not-a-source/proxy/a",
                base+"/"+hash+"/../admin",base+"/"+hash+"/%2e%2e/admin",base.replace("http:","https:")+"/"+hash+"/proxy/a",
                base.replace("127.0.0.1","fixture@127.0.0.1")+"/"+hash+"/proxy/a"})
                check(CatPawHost.playbackHeaders(other,original).equals(original),"unrelated or malformed destination retains original header semantics");
            endpoint.set(null,null);check(CatPawHost.playbackHeaders(media,original).equals(original),"no running verified endpoint means no header stripping");
            check(CatPawHost.playbackHeaders(media,null).isEmpty(),"absent headers are supported");
        }finally{endpoint.set(null,previous);server.stop(0);}
        System.out.println("ALL PASS CatPlaybackHeaderChecks: "+checks+" checks; no TV/real-source access");
    }
}
