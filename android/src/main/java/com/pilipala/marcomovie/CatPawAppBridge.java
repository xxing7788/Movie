package com.pilipala.marcomovie;

import android.app.Dialog;
import android.webkit.*;
import android.widget.*;
import com.pilipala.catpaw.CatPawBridge;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/** CatVodOpen message contract. UI work is activity-scoped; no global account/settings API. */
final class CatPawAppBridge {
    private static final Map<MainActivity,Set<Runnable>> CLEANUPS = new WeakHashMap<>();
    private static long lastToast;
    static void bind() { CatPawBridge.handler = CatPawAppBridge::call; }
    static void close(MainActivity a) {
        Set<Runnable> tasks=CLEANUPS.remove(a);
        if(tasks!=null) for(Runnable task:new ArrayList<>(tasks))task.run();
    }
    private static void remember(MainActivity a,Runnable task) {
        Set<Runnable> tasks=CLEANUPS.get(a);if(tasks==null){tasks=new HashSet<>();CLEANUPS.put(a,tasks);}tasks.add(task);
    }
    private static void forget(MainActivity a,Runnable task) {
        Set<Runnable> tasks=CLEANUPS.get(a);if(tasks!=null)tasks.remove(task);
    }
    private static boolean alive(MainActivity a) {
        return a!=null&&MainActivity.activeActivity==a&&!a.isFinishing()&&!a.isDestroyed()&&a.foreground;
    }
    private static boolean ownsPlayback(MainActivity a,String hash) {
        PlaybackControls c=a.playbackControls;
        return c!=null&&a.player!=null&&c.site!=null&&c.site.api!=null
                &&c.site.api.startsWith("catpaw://"+hash+"/");
    }
    private static Object call(String hash,String action,JSONObject opt)throws Exception {
        if(!Arrays.asList("toast","getPlayInfo","danmuPush","openInternalWebview","sniff").contains(action))
            throw new UnsupportedOperationException();
        MainActivity a=MainActivity.activeActivity;
        if(a==null)throw new IOException("activity_unavailable");
        CountDownLatch done=new CountDownLatch(1);Object[] result={null};Exception[] error={null};
        AtomicBoolean cancelled=new AtomicBoolean();Runnable[] cleanup={null};
        long timeout=action.equals("sniff")?Math.max(1000,Math.min(18000,opt.optInt("timeout",10000))):3000;
        a.ui.post(() -> {
            if(cancelled.get())return;
            try {
                if(!alive(a))throw new IOException("activity_changed");
                if(action.equals("toast")) {
                    long now=android.os.SystemClock.uptimeMillis();
                    String message=opt.optString("message","");
                    if(message.length()>160)message=message.substring(0,160);
                    if(now-lastToast>1500&&!message.isEmpty()){lastToast=now;a.toast(message);}
                    result[0]=true;
                } else if(action.equals("getPlayInfo")) {
                    JSONObject info=new JSONObject();
                    if(ownsPlayback(a,hash)) {
                        info.put("title",a.playbackControls.video.title);
                        info.put("episodeName",a.activeEpisode==null?"":a.activeEpisode.name);
                        info.put("flag",a.activeLine==null?"":a.activeLine.name);
                        info.put("position",a.player.getCurrentPosition());
                        info.put("duration",a.player.getDuration());
                    }
                    result[0]=info;
                } else if(action.equals("danmuPush")) {
                    // A delayed auto-danmaku request from another bundle must not
                    // replace the current player's data or expose its media headers.
                    if(!ownsPlayback(a,hash))throw new IOException("playback_owner_changed");
                    String url=httpUrl(opt.optString("url",""));
                    a.playbackControls.applyExternalDanmaku(url);result[0]=true;
                } else if(action.equals("openInternalWebview")) {
                    if(CLEANUPS.containsKey(a)&&!CLEANUPS.get(a).isEmpty())throw new IOException("bridge_ui_busy");
                    openPage(a,httpUrl(opt.optString("url","")));
                    result[0]=true;
                } else {
                    if(CLEANUPS.containsKey(a)&&!CLEANUPS.get(a).isEmpty())throw new IOException("bridge_ui_busy");
                    String url=httpUrl(opt.optString("url",""));
                    Map<String,String> headers=new LinkedHashMap<>();
                    String ua=opt.optString("ua","");if(!ua.isEmpty())headers.put("User-Agent",ua);
                    List<Cms.SniffRule> rules=new ArrayList<>();Object rule=opt.opt("rule");
                    if(rule!=null&&rule!=JSONObject.NULL) {
                        if(!(rule instanceof String))throw new UnsupportedOperationException("sniff_rule_schema");
                        Cms.SniffRule r=new Cms.SniffRule();r.regex.add((String)rule);rules.add(r);
                    }
                    String intercept=opt.optString("intercept","");
                    if(!intercept.isEmpty()) {
                        URI uri=new URI(intercept);
                        if(!"http".equals(uri.getScheme())||!"127.0.0.1".equals(uri.getHost())||uri.getUserInfo()!=null
                                ||uri.getPort()<1||!uri.getPath().matches("/spider/[^?#]+/sniff"))
                            throw new IOException("invalid_sniff_callback");
                    }
                    WebResolver[] resolver={null};
                    Runnable stop=() -> {if(resolver[0]!=null)resolver[0].stop();cancelled.set(true);done.countDown();};
                    cleanup[0]=stop;remember(a,stop);
                    resolver[0]=new WebResolver(a,url,headers,rules,Collections.emptyList(),"",new WebResolver.Listener(){
                        public void media(String media,Map<String,String> captured){
                            if(!cancelled.get()&&alive(a))try{result[0]=new JSONObject().put("url",media).put("headers",new JSONObject(captured));}
                            catch(JSONException e){error[0]=e;}
                            forget(a,stop);done.countDown();
                        }
                        public void failed(String reason){error[0]=new IOException("sniff_failed");stop.run();forget(a,stop);}
                    },intercept.isEmpty()?null:(resource,captured) -> sniffIntercept(intercept,resource,captured,resolver));
                    return; // A real callback, cancellation or timeout releases the waiter.
                }
            } catch(Exception failure){error[0]=failure;}
            finally {if(!action.equals("sniff")||error[0]!=null)done.countDown();}
        });
        try {
            if(!done.await(timeout,TimeUnit.MILLISECONDS))throw new IOException("bridge_ui_timeout");
            if(error[0]!=null)throw error[0];
            if(cancelled.get()||result[0]==null)throw new IOException("bridge_cancelled");
            return result[0];
        } finally {
            cancelled.set(true);
            if(action.equals("sniff"))a.ui.post(() -> {if(cleanup[0]!=null){cleanup[0].run();forget(a,cleanup[0]);}});
        }
    }
    private static String httpUrl(String value)throws Exception {
        if(value.length()>16384)throw new IOException("url_limit");
        URI uri=new URI(value);
        if(!("http".equalsIgnoreCase(uri.getScheme())||"https".equalsIgnoreCase(uri.getScheme()))
                ||uri.getHost()==null||uri.getUserInfo()!=null)throw new IOException("invalid_web_url");
        return value;
    }
    private static Dialog openPage(MainActivity a,String url) {
        Dialog dialog=new Dialog(a);LinearLayout box=new LinearLayout(a);box.setOrientation(LinearLayout.VERTICAL);
        Button close=new Button(a);close.setText("关闭猫源页面");box.addView(close);
        WebView web=new WebView(a);WebSettings s=web.getSettings();s.setJavaScriptEnabled(true);s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);s.setAllowContentAccess(false);s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        web.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){return !Cms.isHttp(request.getUrl().toString());}
            @Override @SuppressWarnings("deprecation") public boolean shouldOverrideUrlLoading(WebView view,String target){return !Cms.isHttp(target);}
        });
        box.addView(web,new LinearLayout.LayoutParams(-1,0,1));dialog.setContentView(box);
        close.setOnClickListener(v -> dialog.dismiss());
        // No JavascriptInterface, no arbitrary app-account injection.
        dialog.show();dialog.getWindow().setLayout((int)(a.windowWidth()*.92),(int)(a.windowHeight()*.88));
        dialog.setOnCancelListener(d -> dialog.dismiss());
        web.loadUrl(url);close.requestFocus();
        Runnable task=dialog::dismiss;remember(a,task);
        dialog.setOnDismissListener(d -> {forget(a,task);web.stopLoading();web.loadUrl("about:blank");web.destroy();});
        return dialog;
    }
    private static WebResourceResponse sniffIntercept(String target,String url,Map<String,String> captured,WebResolver[] resolver)throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL(target).openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(3000);connection.setReadTimeout(4000);
            connection.setRequestMethod("POST");connection.setDoOutput(true);connection.setRequestProperty("Content-Type","application/json");
            byte[] body=new JSONObject().put("action","request").put("url",url).put("headers",new JSONObject(captured)).toString().getBytes("UTF-8");
            connection.setFixedLengthStreamingMode(body.length);try(OutputStream out=connection.getOutputStream()){out.write(body);}
            if(connection.getResponseCode()!=200)throw new IOException("sniff_callback_http");
            ByteArrayOutputStream data=new ByteArrayOutputStream();try(InputStream in=connection.getInputStream()){
                byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1){if(data.size()+n>1024*1024)throw new IOException("sniff_callback_limit");data.write(b,0,n);}}
            if("1".equals(connection.getHeaderField("sniff_end"))) {
                if(resolver[0]!=null)resolver[0].found(url,captured);
                return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));
            }
            if(data.size()==0)return null;
            String type=connection.getContentType();if(type==null)type="text/html";
            return new WebResourceResponse(type.split(";",2)[0],"UTF-8",new ByteArrayInputStream(data.toByteArray()));
        }finally{connection.disconnect();}
    }
}
