package com.pilipala.marcomovie;

import android.content.SharedPreferences;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Synthetic credentials and loopback only. Never requests a real SMS or logs token values. */
public final class GoldReloginChecks {
    static int checks;
    static void check(boolean value,String name){if(!value)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    static final class PrefsFixture {
        final Map<String,Object> values=new HashMap<>();
        final Set<SharedPreferences.OnSharedPreferenceChangeListener> listeners=new HashSet<>();
        SharedPreferences prefs=(SharedPreferences)java.lang.reflect.Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class[]{SharedPreferences.class},(p,m,a)->{
            String name=m.getName();
            if(name.equals("getAll"))return new HashMap<>(values);
            if(name.equals("contains"))return values.containsKey(a[0]);
            if(name.equals("registerOnSharedPreferenceChangeListener")){listeners.add((SharedPreferences.OnSharedPreferenceChangeListener)a[0]);return null;}
            if(name.equals("unregisterOnSharedPreferenceChangeListener")){listeners.remove(a[0]);return null;}
            if(name.equals("edit"))return editor();
            if(name.startsWith("get"))return values.containsKey(a[0])?values.get(a[0]):a[1];
            if(name.equals("hashCode"))return System.identityHashCode(p);
            if(name.equals("equals"))return p==a[0];
            if(name.equals("toString"))return "SyntheticPrefs";
            throw new UnsupportedOperationException(name);
        });
        SharedPreferences.Editor editor(){
            Map<String,Object> staged=new LinkedHashMap<>();
            return (SharedPreferences.Editor)java.lang.reflect.Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),new Class[]{SharedPreferences.Editor.class},(p,m,a)->{
                String name=m.getName();
                if(name.startsWith("put")){staged.put((String)a[0],a[1]);return p;}
                if(name.equals("apply")||name.equals("commit")){
                    values.putAll(staged);
                    for(String key:staged.keySet())for(SharedPreferences.OnSharedPreferenceChangeListener l:new ArrayList<>(listeners))l.onSharedPreferenceChanged(prefs,key);
                    return name.equals("commit")?true:null;
                }
                throw new UnsupportedOperationException(name);
            });
        }
    }
    static void policy()throws Exception{
        for(String path:new String[]{"/anonymous/getGeeTestId","/anonymous/user/getMobileAuthCode","/anonymous/user/loginByMobile"})
            check(GoldLoginState.loginEndpoint(path),"login endpoint is independent of expired authorization");
        check(!GoldLoginState.loginEndpoint("/anonymous/v2/video/episode/url"),"playback still receives account authorization");
        check(GoldLoginState.expired(401,"Unauthorized"),"HTTP/business 401 means expired authentication");
        check(!GoldLoginState.expired(403,"Forbidden"),"generic CDN/WAF 403 is not proof of account expiry");
        check(GoldLoginState.expired(500,"登录已过期"),"explicit site expiry message is recognized");
        check(!GoldLoginState.expired(400,"验证码错误"),"incorrect SMS code is not account expiry");
        check(GoldLoginState.status("",false).startsWith("未登录"),"empty token shows not logged in");
        check(GoldLoginState.status("fixture",true).contains("过期"),"known expiry shows actionable re-login status");
        for(Object bad:new Object[]{null,org.json.JSONObject.NULL,"","null","a\rb","a\nb",Integer.valueOf(42)}){
            boolean rejected=false;try{GoldLoginState.checkedToken(bad);}catch(IOException expected){rejected=true;}
            check(rejected,"invalid token value cannot replace account");
        }
        GoldLoginSession session=new GoldLoginSession();AtomicInteger writes=new AtomicInteger();
        long old=session.begin();session.complete(old,writes::incrementAndGet);check(writes.get()==1,"current QR can commit successful login");
        long fresh=session.begin();boolean rejected=false;try{session.complete(old,writes::incrementAndGet);}catch(IOException expected){rejected=true;}
        check(rejected&&writes.get()==1,"late response from previous QR cannot replace newer login");
        session.complete(fresh,writes::incrementAndGet);session.invalidate();
        rejected=false;try{session.complete(fresh,writes::incrementAndGet);}catch(IOException expected){rejected=true;}
        check(rejected&&writes.get()==2,"closed QR cannot save credentials");
    }
    static void bindingAndAccount()throws Exception{
        PrefsFixture f=new PrefsFixture();Deque<Runnable> queue=new ArrayDeque<>();AtomicInteger updates=new AtomicInteger();
        GoldLoginObserver observer=new GoldLoginObserver(f.prefs,queue::add,updates::incrementAndGet);
        check(f.listeners.size()==1,"visible login dialog subscribes to account changes");queue.remove().run();
        f.prefs.edit().putString(Prefs.GOLD_TOKEN,"fixture-old").apply();
        check(queue.size()==1,"phone login write immediately schedules state refresh");queue.remove().run();
        f.prefs.edit().putBoolean(Prefs.GOLD_AUTH_EXPIRED,true).apply();check(queue.size()==1,"expiry also refreshes visible state");queue.remove().run();
        f.prefs.edit().putString("unrelated","fixture").apply();check(queue.isEmpty(),"unrelated preferences do not redraw login");
        f.prefs.edit().putString(Prefs.GOLD_TOKEN,"fixture-old2").apply();observer.close();int count=updates.get();queue.remove().run();
        check(updates.get()==count&&f.listeners.isEmpty(),"dismiss unregisters and suppresses already queued UI callbacks");
        Class<?> unsafeType=Class.forName("sun.misc.Unsafe");Field unsafeField=unsafeType.getDeclaredField("theUnsafe");unsafeField.setAccessible(true);
        MainActivity activity=(MainActivity)unsafeType.getMethod("allocateInstance",Class.class).invoke(unsafeField.get(null),MainActivity.class);
        activity.prefs=f.prefs;GoldEngine.attach(activity);
        try{
            f.values.put(Prefs.GOLD_DEVICE,"fixture-stable-device");
            Method headers=GoldEngine.class.getDeclaredMethod("requestHeaders",String.class,String.class,long.class);headers.setAccessible(true);
            Map<?,?> login=(Map<?,?>)headers.invoke(null,"/anonymous/user/loginByMobile","fixture-sign",1L);
            check(!login.containsKey("authorization"),"actual login request omits old token");
            Map<?,?> media=(Map<?,?>)headers.invoke(null,"/anonymous/v2/video/episode/url","fixture-sign",1L);
            check(media.get("authorization").equals("fixture-old2"),"actual playback request retains user authorization");
            GoldEngine.saveToken("fixture-new");
            check(f.values.get(Prefs.GOLD_TOKEN).equals("fixture-new")&&!f.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED,true),"successful re-login atomically replaces token and clears expiry");
            check(f.values.get(Prefs.GOLD_DEVICE).equals("fixture-stable-device"),"re-login preserves the device identity");
            try{GoldEngine.saveToken("null");}catch(IOException expected){}
            check(f.values.get(Prefs.GOLD_TOKEN).equals("fixture-new"),"failed/invalid login keeps existing account");
            Field accounts=GoldEngine.class.getDeclaredField("ACCOUNTS");accounts.setAccessible(true);
            GoldAccountRepository repository=(GoldAccountRepository)accounts.get(null);
            GoldAccountRepository.Snapshot current=repository.snapshot();
            repository.markExpired(current,"fixture-old2");check(!f.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED,true),"late old-token rejection cannot expire newly logged-in account");
            repository.markExpired(current,"fixture-new");check(f.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED,false),"current-token rejection marks account expired");
            httpExpiry(f);
        }finally{GoldEngine.detach(activity);}
    }
    static void httpExpiry(PrefsFixture f)throws Exception{
        AtomicInteger requests=new AtomicInteger();HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/401",exchange->{requests.incrementAndGet();byte[] b="<h1>fixture unauthorized</h1>".getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(401,b.length);exchange.getResponseBody().write(b);exchange.close();});
        server.createContext("/wrong-code",exchange->{requests.incrementAndGet();byte[] b="{\"code\":400,\"msg\":\"fixture wrong SMS code\"}".getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,b.length);exchange.getResponseBody().write(b);exchange.close();});
        server.start();
        try{
            Method request=GoldEngine.class.getDeclaredMethod("request",String.class,String.class,String.class,Map.class);request.setAccessible(true);
            GoldEngine.saveToken("fixture-current");Map<String,String> auth=Collections.singletonMap("authorization","fixture-current");
            try{request.invoke(null,"http://127.0.0.1:"+server.getAddress().getPort()+"/401","GET",null,auth);}catch(InvocationTargetException expected){}
            check(requests.get()==1&&f.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED,false),"non-JSON HTTP 401 marks expiry without retry");
            GoldEngine.saveToken("fixture-current");requests.set(0);
            try{request.invoke(null,"http://127.0.0.1:"+server.getAddress().getPort()+"/wrong-code","POST","{}",Collections.emptyMap());}catch(InvocationTargetException expected){}
            check(requests.get()==1&&!f.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED,true)&&f.values.get(Prefs.GOLD_TOKEN).equals("fixture-current"),"failed SMS login neither retries nor deletes valid account");
        }finally{server.stop(0);}
    }
    static void qrSessionBinding()throws Exception{
        Field field=GoldLoginServer.class.getDeclaredField("SESSION");field.setAccessible(true);GoldLoginSession session=(GoldLoginSession)field.get(null);
        long id=session.begin();String nonce="fixture-session";
        Method serve=GoldLoginServer.class.getDeclaredMethod("serve",Socket.class,long.class,String.class,GoldAccountRepository.Binding.class);serve.setAccessible(true);
        for(String request:new String[]{"GET /?session="+nonce+" HTTP/1.1\r\nHost: localhost\r\n\r\n","POST /login HTTP/1.1\r\nHost: localhost\r\nX-Gold-Login-Session: fixture-old-session\r\nContent-Length: 2\r\n\r\n{}"}){
            try(ServerSocket listener=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));Socket client=new Socket("127.0.0.1",listener.getLocalPort())){
                Thread thread=new Thread(()->{try{serve.invoke(null,listener.accept(),id,nonce,null);}catch(Exception e){throw new RuntimeException(e);}});thread.setDaemon(true);thread.start();
                client.setSoTimeout(3000);client.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));ByteArrayOutputStream output=new ByteArrayOutputStream();byte[] b=new byte[4096];int n;while((n=client.getInputStream().read(b))!=-1)output.write(b,0,n);thread.join(3000);
                String response=new String(output.toByteArray(),StandardCharsets.UTF_8);
                if(request.startsWith("GET"))check(response.contains("loginSession='"+nonce+"'")&&!response.contains("__GOLD_LOGIN_SESSION__"),"QR page binds client requests to its own nonce");
                else check(response.contains("\"code\":410"),"old QR nonce cannot submit login even if a port is reused");
            }
        }
        session.invalidate();
    }
    public static void main(String[] args)throws Exception{policy();bindingAndAccount();qrSessionBinding();System.out.println("ALL PASS GoldReloginChecks: "+checks+" checks; no real account/SMS/device access");}
}
