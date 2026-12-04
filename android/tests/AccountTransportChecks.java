package com.pilipala.marcomovie;

import com.pilipala.emby.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.*;

/** Actual AList/Emby clients against synthetic 127.0.0.1 endpoints only. */
public final class AccountTransportChecks {
    static int checks;
    static HttpServer server;
    static ExecutorService http;
    static String base;
    static volatile String mode="normal";
    static volatile CountDownLatch entered, release;
    static AtomicInteger logins=new AtomicInteger(), lists=new AtomicInteger(), searches=new AtomicInteger();
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);checks++;}
    static void gate(CountDownLatch latch)throws Exception{if(!latch.await(4,TimeUnit.SECONDS))throw new AssertionError("transport latch timeout");}
    static void waitFor(Callable<Boolean> condition)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!condition.call()&&System.nanoTime()<end)Thread.sleep(5);if(!condition.call())throw new AssertionError("transport condition timeout");}
    static String read(InputStream in)throws Exception{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[1024];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return out.toString("UTF-8");}
    static void setup()throws Exception{
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);http=Executors.newFixedThreadPool(8);server.setExecutor(http);
        server.createContext("/",x->{
            try{
                String path=x.getRequestURI().getPath(),body=read(x.getRequestBody()),answer="";
                if(path.equals("/api/auth/login")){
                    int number=logins.incrementAndGet();JSONObject request=new JSONObject(body);
                    if(!"user".equals(request.getString("username"))||!"fake-password".equals(request.getString("password")))throw new AssertionError("AList auth body changed");
                    answer="{\"code\":200,\"data\":{\"token\":\"fake-"+number+"\"}}";
                }else if(path.equals("/api/fs/list")){
                    lists.incrementAndGet();JSONObject request=new JSONObject(body);
                    if(!"/movies".equals(request.getString("path"))||!"folder".equals(request.getString("password")))throw new AssertionError("AList root/password changed");
                    if(mode.equals("refresh")&&"fake-1".equals(x.getRequestHeaders().getFirst("Authorization")))answer="{\"code\":401}";
                    else answer="{\"code\":200,\"data\":{\"total\":7,\"content\":[{\"name\":\"movie.mp4\",\"is_dir\":false}]}}";
                }else if(path.equals("/api/fs/search")){
                    searches.incrementAndGet();answer="{\"code\":200,\"data\":{\"total\":0,\"content\":[]}}";
                }else if(path.equals("/emby/Users/AuthenticateByName")){
                    logins.incrementAndGet();JSONObject request=new JSONObject(body);
                    if(!"user".equals(request.getString("Username"))||!"fake-password".equals(request.getString("Pw")))throw new AssertionError("Emby auth body changed");
                    if(!x.getRequestHeaders().getFirst("Authorization").contains("fake-device"))throw new AssertionError("Emby device header changed");
                    answer="{\"AccessToken\":\"fake-session\",\"User\":{\"Id\":\"user_1\"}}";
                }else throw new IOException("unexpected local path");
                if(mode.equals("deny")){x.sendResponseHeaders(401,-1);return;}
                byte[] bytes=answer.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","application/json");
                if(mode.equals("hold")){
                    x.sendResponseHeaders(200,bytes.length);x.getResponseBody().write(bytes,0,1);x.getResponseBody().flush();entered.countDown();release.await(8,TimeUnit.SECONDS);
                    x.getResponseBody().write(bytes,1,bytes.length-1);
                }else{x.sendResponseHeaders(200,bytes.length);x.getResponseBody().write(bytes);}
            }catch(Exception ignored){}finally{x.close();}
        });server.start();base="http://127.0.0.1:"+server.getAddress().getPort();
    }
    static AlistEngine.Client alist(String token){return new AlistEngine.Client(new AlistEngine.MountConfig("local","test",base,"/movies",token.isEmpty()?"user":"","fake-password",token,"folder"));}
    static void compatibility()throws Exception{
        logins.set(0);lists.set(0);mode="refresh";
        check(alist("").testConnection()==7&&logins.get()==2&&lists.get()==2,"AList password auth and 401 refresh retained");
        logins.set(0);mode="normal";
        check(alist("static-fake").testConnection()==7&&logins.get()==0,"AList explicit token bypass preserved");
        check(alist("static-fake").searchFiles("movie",1,20).total==0&&searches.get()==1,"AList search compatibility retained");
        JSONObject session=EmbyLibrary.login(base,"user","fake-password","fake-device");
        check("fake-session".equals(session.getString("token"))&&"user_1".equals(session.getString("user"))&&"fake-device".equals(session.getString("device")),"Emby original session format retained");
        check(EmbyLibrary.accountKey(session).equals(EmbyLibrary.accountKey(new JSONObject(session.toString()))),"Emby account identity remains stable");
        mode="deny";boolean denied=false;try{EmbyLibrary.login(base,"user","fake-password","fake-device");}catch(IOException e){denied=e.getMessage().contains("重新登录");}
        check(denied,"Emby rejected login still offers relogin");mode="normal";
    }
    static void hostCancel(boolean emby,boolean baseline)throws Exception{
        mode="hold";entered=new CountDownLatch(1);release=new CountDownLatch(1);
        ExecutorService executor=Executors.newSingleThreadExecutor();RequestScope scope=new RequestScope();CountDownLatch finished=new CountDownLatch(1);AtomicBoolean succeeded=new AtomicBoolean();
        try{
            executor.execute(()->{try{scope.call(()->{if(emby)return EmbyLibrary.login(base,"user","fake-password","fake-device");return alist("static-fake").testConnection();});succeeded.set(true);}catch(Exception expected){}finally{finished.countDown();}});
            gate(entered);
            if(baseline)check(!scope.connections.isEmpty(),emby?"Emby network must attach to host scope":"AList network must attach to host scope");
            else check(!scope.connections.isEmpty(),"actual transport registered while response body blocks");
            scope.cancel();release.countDown();gate(finished);
            check(!succeeded.get()&&scope.connections.isEmpty(),"cancelled body cannot return a successful account response");
        }finally{release.countDown();executor.shutdownNow();mode="normal";}
    }
    static void dialogCancel(boolean emby)throws Exception{
        mode="hold";entered=new CountDownLatch(1);release=new CountDownLatch(1);ThreadPoolExecutor p=AccountTaskChecks.pool(1,2);
        try{
            AccountTaskChecks.Ui ui=new AccountTaskChecks.Ui();AccountTaskChecks.State<Object> state=new AccountTaskChecks.State<>();AccountTask<Object> owner=state.owner(ui,p,3000);
            CountDownLatch ended=new CountDownLatch(1);AtomicBoolean success=new AtomicBoolean();
            owner.start(()->{try{Object value=emby?EmbyLibrary.login(base,"user","fake-password","fake-device"):alist("static-fake").testConnection();success.set(true);return value;}finally{ended.countDown();}});
            gate(entered);owner.close();release.countDown();gate(ended);AccountTaskChecks.awaitIdle(p);
            check(!success.get()&&state.calls.get()==0&&ui.pending()==0,"dialog close cancels actual client body and suppresses all UI saves");
        }finally{release.countDown();p.shutdownNow();mode="normal";}
    }
    public static void main(String[] args)throws Exception{
        HostRequestWork.installSharedTransport();setup();
        try{
            if(args.length>0){hostCancel(args[0].equals("emby"),true);return;}
            compatibility();hostCancel(false,false);hostCancel(true,false);dialogCancel(false);dialogCancel(true);
            RequestScope cancelled=new RequestScope();cancelled.cancel();int before=logins.get()+lists.get();boolean stopped=false;
            try{cancelled.call(()->EmbyLibrary.login(base,"user","fake-password","fake-device"));}catch(InterruptedIOException expected){stopped=true;}
            check(stopped&&before==logins.get()+lists.get(),"cancelled scope does not issue follow-on authentication");
            System.out.println("ALL PASS AccountTransportChecks: "+checks+"; actual clients, loopback synthetic accounts only");
        }finally{if(release!=null)release.countDown();server.stop(0);http.shutdownNow();}
    }
}
