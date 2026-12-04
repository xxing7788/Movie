package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class ApplicationHttpCookiesChecks {
    static int checks;
    static void check(boolean value, String name) { if (!value) throw new AssertionError(name); checks++; }
    public static void main(String[] args) throws Exception {
        CookieHandler previous=CookieHandler.getDefault();HttpServer server=null;
        try {
            CookieHandler.setDefault(null);ApplicationHttpCookies.initialize();CookieHandler created=CookieHandler.getDefault();
            check(created instanceof CookieManager,"application creates default source cookie manager only when absent");
            ApplicationHttpCookies.initialize();check(CookieHandler.getDefault()==created,"recreation does not reset an initialized cookie store");
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/set",e->{e.getResponseHeaders().add("Set-Cookie","legacy_source=synthetic; Path=/");GoldTransportChecks.respond(e,200,"ok");});
            server.createContext("/echo",e->GoldTransportChecks.respond(e,200,String.valueOf(e.getRequestHeaders().getFirst("Cookie"))));server.start();
            String base="http://127.0.0.1:"+server.getAddress().getPort();
            for(String path:new String[]{"/set","/echo"}){
                HttpURLConnection request=ProxyAddress.openHttpConnection(new URL(base+path));
                try(InputStream body=request.getInputStream()){
                    String result=Cms.read(body,4096);if(path.equals("/echo"))check(result.contains("legacy_source=synthetic"),"ordinary source HTTP retains implicit challenge cookies");
                }finally{request.disconnect();}
            }
            check(((CookieManager)created).getCookieStore().getCookies().size()==1,"ordinary source cookies remain in their original process store");
            CookieHandler custom=new CookieHandler(){public Map<String,List<String>>get(URI u,Map<String,List<String>>h){return Collections.emptyMap();}public void put(URI u,Map<String,List<String>>h){}};
            CookieHandler.setDefault(custom);ApplicationHttpCookies.initialize();check(CookieHandler.getDefault()==custom,"explicit cookie handler is never replaced");
            Class.forName("com.pilipala.marcomovie.GoldEngine");check(CookieHandler.getDefault()==custom,"Gold class initialization cannot reset other source handling");
            String activity=new String(Files.readAllBytes(Paths.get("android/src/main/java/com/pilipala/marcomovie/MainActivity.java")),StandardCharsets.UTF_8);
            int init=activity.indexOf("ApplicationHttpCookies.initialize();",activity.indexOf("public void onCreate("));
            check(init>0&&init<activity.indexOf("GoldEngine.attach(this);",init),"activity initializes compatibility policy before account/worker startup");
        }finally{if(server!=null)server.stop(0);CookieHandler.setDefault(previous);}
        System.out.println("ALL PASS ApplicationHttpCookiesChecks: "+checks+"; loopback source cookie compatibility only");
    }
}
