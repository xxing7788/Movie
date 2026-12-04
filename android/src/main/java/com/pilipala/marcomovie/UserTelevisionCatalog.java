package com.pilipala.marcomovie;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;

/** Direct-first original subscription, official GitHub fallback, then last-good/signed snapshot. */
final class UserTelevisionCatalog {
    static final String API="https://api.github.com/repos/RaycornM/TVbox-IPTV/contents/Tivi.txt?ref=main";
    static final String SNAPSHOT_SHA="cd6661f82aebf2744f6d127252e7243b8b27f18a0c876b5b199c5a140a55e1c0";
    static volatile String lastMode="";
    interface Fetcher {String read(String address)throws Exception;}
    static final class Result {final String raw,mode;Result(String raw,String mode){this.raw=raw;this.mode=mode;}}
    static String hex(byte[] bytes){StringBuilder s=new StringBuilder();for(byte b:bytes)s.append(String.format(Locale.US,"%02x",b&255));return s.toString();}
    static String apiPayload(String text)throws Exception {
        if(!text.trim().startsWith("{"))return text;
        JSONObject object=new JSONObject(text);
        if(!"base64".equals(object.optString("encoding")))throw new IOException("github_content_schema");
        String raw=Cms.decodeSubscriptionBase64(object.getString("content"));byte[] data=raw.getBytes("UTF-8");
        String sha=object.optString("sha","");
        if(!sha.matches("[a-f0-9]{40}"))throw new IOException("github_content_digest_missing");
        MessageDigest digest=MessageDigest.getInstance("SHA-1");digest.update(("blob "+data.length+"\0").getBytes("US-ASCII"));digest.update(data);
        if(!sha.equals(hex(digest.digest())))throw new IOException("github_content_digest_mismatch");
        return raw;
    }
    static String valid(String raw)throws Exception {
        if(raw==null||raw.getBytes("UTF-8").length>1024*1024)throw new IOException("live_list_limit");
        if(LiveCatalog.parse(raw,UserTelevisionSource.ADDRESS,null).channelCount()==0)throw new IOException("empty_live_list");
        return raw;
    }
    static Result choose(Fetcher fetch,String cached,String snapshot)throws Exception {
        try{return new Result(valid(fetch.read(UserTelevisionSource.ADDRESS)),"original-network");}
        catch(InterruptedIOException cancelled){RequestScope.checkCurrent();if(Thread.currentThread().isInterrupted())throw cancelled;}
        catch(Exception unavailable){RequestScope.checkCurrent();}
        try{return new Result(valid(apiPayload(fetch.read(API))),"official-github-api");}
        catch(InterruptedIOException cancelled){RequestScope.checkCurrent();if(Thread.currentThread().isInterrupted())throw cancelled;}
        catch(Exception unavailable){RequestScope.checkCurrent();}
        try{if(cached!=null)return new Result(valid(cached),"last-good-cache");}catch(Exception corrupt){/* Never replace last-good with invalid responses. */}
        byte[] data=snapshot.getBytes("UTF-8");
        if(!SNAPSHOT_SHA.equals(hex(MessageDigest.getInstance("SHA-256").digest(data))))throw new IOException("live_snapshot_digest_mismatch");
        return new Result(valid(snapshot),"packaged-original-snapshot");
    }
    static LiveCatalog.Catalog load(Context context,LiveCatalog.Source source)throws Exception {
        File folder=new File(context.getFilesDir(),"user-television"),cache=new File(folder,"last-good.txt");
        String cached=null;try{if(cache.isFile())cached=read(new FileInputStream(cache));}catch(IOException invalid){}
        String snapshot=read(context.getAssets().open("live/user-tivi.txt"));
        Result result=choose(address->fetch(address,source.headers),cached,snapshot);lastMode=result.mode;
        if(result.mode.endsWith("network")||result.mode.equals("official-github-api")) {
            try {
                if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("cache_directory");
                File temp=new File(folder,"last-good.tmp");try(FileOutputStream out=new FileOutputStream(temp)){out.write(result.raw.getBytes("UTF-8"));out.getFD().sync();}
                if(!temp.renameTo(cache))throw new IOException("cache_commit");
            }catch(IOException disk){/* A cache write failure must not discard a valid live list. */}
        }
        LiveCatalog.Catalog catalog=LiveCatalog.parse(result.raw,source.url,source.headers);
        if(result.mode.endsWith("cache")||result.mode.endsWith("snapshot"))catalog.warnings.add("订阅网络暂不可达，使用原直播表的已验证缓存；频道线路仍由提供方维护。");
        return catalog;
    }
    private static String read(InputStream input)throws IOException {
        try(InputStream in=input){ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;
            while((n=in.read(b))!=-1){if(out.size()+n>1024*1024)throw new IOException("live_list_limit");out.write(b,0,n);}return out.toString("UTF-8");}
    }
    private static String fetch(String address,Map<String,String> headers)throws Exception {
        long deadline=System.nanoTime()+2500000000L;URL next=new URL(address);
        for(int hop=0;hop<3;hop++){
            int remaining=(int)((deadline-System.nanoTime())/1000000L);if(remaining<=0)throw new SocketTimeoutException("live_list_timeout");
            if(!next.getProtocol().equals("https")||!(next.getHost().equals("raw.githubusercontent.com")||next.getHost().equals("api.github.com")))throw new IOException("untrusted_live_redirect");
            HttpURLConnection c=(HttpURLConnection)next.openConnection(Proxy.NO_PROXY);
            try {
                RequestScope.attach(c);c.setConnectTimeout(remaining);c.setReadTimeout(remaining);c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent",Cms.USER_AGENT);
                // Credentials of a custom raw list must never cross to the API mirror.
                if(next.getHost().equals("raw.githubusercontent.com")&&headers!=null)
                    for(Map.Entry<String,String> header:headers.entrySet())c.setRequestProperty(header.getKey(),header.getValue());
                if(next.getHost().equals("api.github.com"))c.setRequestProperty("Accept","application/vnd.github+json");
                int status=c.getResponseCode();
                if(status==301||status==302||status==303||status==307||status==308){next=new URL(next,c.getHeaderField("Location"));continue;}
                if(status!=200)throw new IOException("live_list_http_"+status);
                return read(c.getInputStream());
            }finally{RequestScope.detach(c);c.disconnect();}
        }
        throw new IOException("live_list_redirect_limit");
    }
}
