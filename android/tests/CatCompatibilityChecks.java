package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.*;
import com.pilipala.catpaw.CatPawHost;
import org.json.*;

/** Protocol contract tests for external Node services; no live sources or account values. */
public final class CatCompatibilityChecks {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++; System.out.println("PASS " + label);
    }
    static void http() throws Exception {
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicInteger received=new AtomicInteger();
        server.createContext("/node/spider/demo/1/detail", exchange -> {
            try {
                String query=exchange.getRequestURI().getRawQuery();
                if (!"key=synthetic%2Fvalue/".equals(query)) { exchange.sendResponseHeaders(400,-1); return; }
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] chunk=new byte[256];int n;
                while((n=exchange.getRequestBody().read(chunk))!=-1) bytes.write(chunk,0,n);
                JSONObject body=new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
                if (!"POST".equals(exchange.getRequestMethod()) || !"film".equals(body.optString("id"))) {
                    exchange.sendResponseHeaders(400,-1); return;
                }
                received.incrementAndGet();
                byte[] response="{\"list\":[{\"vod_id\":\"film\",\"vod_name\":\"fixture\"}]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);
            } catch(Exception e) { exchange.sendResponseHeaders(500,-1); }
            finally {exchange.close();}
        });
        server.start();
        try {
            Cms.Site site=new Cms.Site();site.key="fixture-node";site.type=5;
            site.api="http://127.0.0.1:"+server.getAddress().getPort()+"/node/spider/demo/1/?key=synthetic%2Fvalue/";
            List<Cms.Video> videos;
            try { videos=Cms.listing(new SpiderHttpEngine(site).detail("film")).videos; }
            catch(Exception e) { throw new AssertionError("type5 action path must not be appended inside its query",e); }
            check(videos.size()==1&&received.get()==1,
                    "type5 action path must not be appended inside its query");
        } finally {server.stop(0);}
    }
    public static void main(String[] args) throws Exception {
        if(args.length>0&&args[0].equals("--baseline-http")){http();return;}
        check(SpiderHttpEngine.actionAddress("https://fixture.invalid/base/?key=a%2Fb/","play")
                .equals("https://fixture.invalid/base/play?key=a%2Fb/"),"query escaping/trailing slash remains byte-exact");
        check(SpiderHttpEngine.actionAddress("https://fixture.invalid/base#page","home")
                .equals("https://fixture.invalid/base/home"),"fragment is not sent as part of action path");
        check(SpiderHttpEngine.actionAddress("https://fixture.invalid","search")
                .equals("https://fixture.invalid/search"),"host-only base supported");
        check(SpiderHttpEngine.actionAddress("https://fixture.invalid/a%2Fb/","detail")
                .equals("https://fixture.invalid/a%2Fb/detail"),"encoded path is not double-encoded");
        boolean rejected=false;try{SpiderHttpEngine.actionAddress("https://fixture.invalid","../admin");}
        catch(IllegalArgumentException expected){rejected=true;}
        check(rejected,"internal action selector cannot escape path");
        Cms.Site external=new Cms.Site();external.type=5;external.api="https://fixture.invalid/spider/demo/1";
        check(SpiderHttpEngine.eligible(external)&&Cms.Site.STATUS_OK.equals(external.capabilityStatus()),
                "implemented external Node adapter is not labelled unsupported");
        external.api="file:///fixture";
        check(!SpiderHttpEngine.eligible(external)&&!Cms.Site.STATUS_OK.equals(external.capabilityStatus()),
                "non-HTTP type5 remains unsupported");
        check(CatPawHost.isBundle("exports.start=async()=>{catServerFactory(()=>{});catDartServerPort();};"),
                "native service entry is distinct from ordinary QuickJS source");
        check(!CatPawHost.isBundle("export default {home(){return {list:[]}}}"),
                "ordinary JS is not classified as a native CatPaw bundle");
        String importer=new String(Files.readAllBytes(Paths.get(args[0],
                "android/src/main/java/com/pilipala/marcomovie/SourceController.java")),StandardCharsets.UTF_8);
        int start=importer.indexOf("static String fetchImport(");
        String route=importer.substring(start,importer.indexOf("static boolean available(",start));
        check(route.contains("CatPawHost.isBundle(raw)")&&route.contains(".install(raw)"),
                "direct bundle import is routed before ordinary config/QuickJS parsing");
        check(route.contains("CheckedScript.read(address)")&&route.contains(".install(script.code)"),
                "MD5 subscription still follows the verified import path");
        http();
        System.out.println("ALL PASS CatCompatibilityChecks: "+checks+" checks; local synthetic Node protocol only");
    }
}
