package com.pilipala.marcomovie;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;
public final class UserTelevisionCatalogChecks {
    static int checks;static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    public static void main(String[] args)throws Exception {
        String snapshot=new String(Files.readAllBytes(Paths.get(args[0],"shared/live/user-tivi.txt")),"UTF-8");
        String fixture="fixture,#genre#\nCCTV-1,https://fixture.invalid/stream.m3u8\n";
        AtomicInteger calls=new AtomicInteger();
        UserTelevisionCatalog.Result fresh=UserTelevisionCatalog.choose(url->{calls.incrementAndGet();return fixture;},null,snapshot);
        check(fresh.mode.equals("original-network")&&calls.get()==1,"working original source does not contact fallback");
        byte[] bytes=fixture.getBytes("UTF-8");MessageDigest sha=MessageDigest.getInstance("SHA-1");sha.update(("blob "+bytes.length+"\0").getBytes("US-ASCII"));sha.update(bytes);
        String api=new JSONObject().put("encoding","base64").put("content",Base64.getEncoder().encodeToString(bytes)).put("sha",UserTelevisionCatalog.hex(sha.digest())).toString();
        UserTelevisionCatalog.Result mirror=UserTelevisionCatalog.choose(url->{if(url.equals(UserTelevisionSource.ADDRESS))throw new java.net.SocketTimeoutException();return api;},null,snapshot);
        check(mirror.mode.equals("official-github-api")&&mirror.raw.equals(fixture),"raw timeout uses verified official API content");
        UserTelevisionCatalog.Result cache=UserTelevisionCatalog.choose(url->{throw new IOException("synthetic network failure");},fixture,snapshot);
        check(cache.mode.equals("last-good-cache"),"network failures retain last-good live list");
        UserTelevisionCatalog.Result offline=UserTelevisionCatalog.choose(url->{throw new IOException();},"<html>error</html>",snapshot);
        check(offline.mode.equals("packaged-original-snapshot")&&LiveCatalog.parse(offline.raw,"",null).streamCount()==307,"unreachable TV can still load all original 307 routes without computer relay");
        boolean tampered=false;try{UserTelevisionCatalog.choose(url->{throw new IOException();},null,snapshot+"tampered");}catch(IOException expected){tampered=true;}
        check(tampered,"signed snapshot has explicit source digest check");
        boolean badApi=false;try{UserTelevisionCatalog.apiPayload(api.replaceFirst("[a-f0-9]{40}","0000000000000000000000000000000000000000"));}catch(IOException expected){badApi=true;}
        check(badApi,"official API blob checksum mismatch is rejected");
        RequestScope scope=new RequestScope();scope.cancel();boolean cancelled=false;
        try{scope.call(()->UserTelevisionCatalog.choose(url->{throw new IOException();},null,snapshot));}catch(IOException expected){cancelled=true;}
        check(cancelled,"page cancellation is not hidden by offline fallback");
        System.out.println("ALL PASS UserTelevisionCatalogChecks: "+checks);
    }
}
