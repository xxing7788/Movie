package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Related proxy and account-state regressions. Only synthetic preferences and loopback. */
public final class SimilarRegressionChecks {
    static int checks;
    static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    static void loginStates()throws Exception{
        DriveLoginProbe absent=new DriveLoginProbe();
        check(!absent.complete()&&absent.loggedIn("quark")==null,"no live report cannot clear cached login");
        DriveLoginProbe empty=new DriveLoginProbe();empty.add(Collections.emptySet());
        check(empty.complete()&&Boolean.FALSE.equals(empty.loggedIn("quark")),"confirmed empty credential store overrides stale logged-in badge");
        DriveLoginProbe partial=new DriveLoginProbe();partial.add(Collections.singleton("quark"));partial.add(null);
        check(Boolean.TRUE.equals(partial.loggedIn("quark")),"positive live evidence is retained");
        check(partial.loggedIn("uc")==null&&!partial.complete(),"offline bundle is unknown, not signed out");
        DriveLoginProbe offline=new DriveLoginProbe();offline.add(null);
        check(offline.loggedIn("quark")==null,"failed probe never fabricates a logout");
        DriveLoginProbe complete=new DriveLoginProbe();complete.add(Collections.singleton("quark"));complete.add(Collections.emptySet());
        check(Boolean.FALSE.equals(complete.loggedIn("uc")),"all-known reports can clear a missing provider badge");
        complete.add(Collections.singleton("quark"));check(complete.confirmedCount()==1,"confirmed providers are deduplicated");
        GoldReloginChecks.PrefsFixture prefs=new GoldReloginChecks.PrefsFixture();
        Class<?> unsafeType=Class.forName("sun.misc.Unsafe");Field f=unsafeType.getDeclaredField("theUnsafe");f.setAccessible(true);
        MainActivity activity=(MainActivity)unsafeType.getMethod("allocateInstance",Class.class).invoke(f.get(null),MainActivity.class);activity.prefs=prefs.prefs;
        long before=AccountPanel.loginRevision();AccountPanel.setDriveLoginState(activity,"quark",true);
        check(AccountPanel.loginRevision()>before,"new login invalidates pending old account checks");
        before=AccountPanel.loginRevision();AccountPanel.setDriveLoginState(activity,"quark",true);
        check(AccountPanel.loginRevision()>before,"re-login invalidates stale checks even when badge was already logged in");
        Cms.Config config=new Cms.Config();TvSearchContext context=new TvSearchContext(config,false,1);
        check(context.matches(config,false,1),"live account callback accepts unchanged context");
        check(!context.matches(config,false,2)&&!context.matches(config,true,1)
                &&!context.matches(new Cms.Config(),false,1),"configuration/private-mode changes invalidate old account callback");
        Cms.Site gold=new Cms.Site();gold.key=GoldEngine.KEY;gold.api=GoldEngine.PREFIX;gold.type=1;
        check(DynamicSourcePolicy.freshDetail(gold),"account-dependent Gold detail cannot reuse an old guest-resolution cache");
    }
    static void proxyPaths()throws Exception{
        int previousPort=ProxyAddress.port;String previousToken=ProxyAddress.token;
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/proxy",exchange->{
            boolean correct="https://fixture.invalid".equals(exchange.getRequestHeaders().getFirst("X-Movie-Origin"))
                    && exchange.getRequestHeaders().getFirst("Origin")==null;
            byte[] bytes="#EXTM3U\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.US_ASCII);
            exchange.sendResponseHeaders(correct?200:400,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        try{
            ProxyAddress.port=server.getAddress().getPort();ProxyAddress.token="fixture-capability";
            String address="http://127.0.0.1:"+ProxyAddress.port+"/proxy?do=fixture&_mm_token=fixture-capability";
            Map<String,String> original=new LinkedHashMap<>();original.put("Origin","https://fixture.invalid");original.put("Host","fixture.invalid");original.put("Cookie","fixture-cookie");
            Map<String,String> fixed=PlaybackRequestHeaders.forAddress(address,original);
            check(!fixed.containsKey("Origin")&&fixed.get("X-Movie-Origin").equals(original.get("Origin")),"CSP native playback uses existing authenticated Origin metadata bridge");
            check(fixed.get("X-Movie-Host").equals("fixture.invalid")&&fixed.get("Cookie").equals("fixture-cookie"),"upstream Host and media credentials are preserved correctly");
            check(PlaybackRequestHeaders.forAddress("https://cdn.fixture.invalid/a",original).equals(original),"remote CDN headers remain untouched");
            check(PlaybackRequestHeaders.forAddress(address.replace("fixture-capability","wrong"),original).equals(original),"unverified local capability cannot trigger header rewrite");
            for(Class<?> type:new Class<?>[]{HlsStreamProxy.class,MediaDiskCache.class}){
                Method open=type.getDeclaredMethod("openUpstream",String.class,Map.class,String.class);open.setAccessible(true);
                HttpURLConnection connection=(HttpURLConnection)open.invoke(null,address,original,null);
                try{check(connection.getResponseCode()==200,type.getSimpleName()+" applies the same proxy policy to playlist/segment/cache requests");}
                finally{RequestScope.detach(connection);connection.disconnect();}
            }
        }finally{ProxyAddress.port=previousPort;ProxyAddress.token=previousToken;server.stop(0);}
    }
    public static void main(String[] args)throws Exception{loginStates();proxyPaths();System.out.println("ALL PASS SimilarRegressionChecks: "+checks+" checks; no real account/device access");}
}
