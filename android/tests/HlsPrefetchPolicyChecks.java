package com.pilipala.marcomovie;

import java.nio.file.*;
import java.util.*;

public final class HlsPrefetchPolicyChecks {
    static int checks;
    static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
    public static void main(String[] args)throws Exception{
        Map<String,String> headers=new LinkedHashMap<>();
        for(String engine:new String[]{"Gold","CatPaw direct","CSP direct","JS direct","T4 direct","JSON CMS direct"})
            check(HlsPrefetchPolicy.eligible(true,false,false,"https://media.example.invalid/film.m3u8?token=fixture",headers),engine+" uses capability not brand allowlist");
        for(String url:new String[]{"http://127.0.0.1:9978/proxy?do=cat","http://localhost:9978/hls?sid=fixture",
                "http://192.168.1.100/video.m3u8","http://10.0.0.1/vod.m3u8","http://172.16.0.1/vod.m3u8",
                "http://[::1]/vod.m3u8","http://[fd00::1]/vod.m3u8","http://nas/vod.m3u8","http://nas.local/vod.m3u8",
                "http://nas.lan/vod.m3u8","http://test.localhost/vod.m3u8","http://localhost./vod.m3u8","http://nas.local./vod.m3u8","http://cdn.example.invalid:0/vod.m3u8","file:///movie.m3u8","catpaw://movie.m3u8",
                "https://user:password@media.example.invalid/a.m3u8","https://media.example.invalid/proxy/a.m3u8",
                "https://media.example.invalid/transcode/a.m3u8","https://media.example.invalid/a?do=proxy",
                "https://media.example.invalid/a?action=proxy","https://media.example.invalid/a?single_use=1","invalid"})
            check(!HlsPrefetchPolicy.ordinaryRemote(url),"exclude stateful/nonordinary transport: "+url.replace("user:password","fixture"));
        check(!HlsPrefetchPolicy.eligible(false,false,false,"https://cdn.example.invalid/vod.m3u8",headers),"native/system/MPV backend excluded");
        check(!HlsPrefetchPolicy.eligible(true,true,false,"https://cdn.example.invalid/live.m3u8",headers),"live excluded before playlist fetch");
        check(!HlsPrefetchPolicy.eligible(true,false,true,"https://cdn.example.invalid/vod.m3u8",headers),"managed Emby/AList retains session transport");
        headers.put("rAnGe","bytes=0-");check(!HlsPrefetchPolicy.eligible(true,false,false,"https://cdn.example.invalid/vod.m3u8",headers),"case-insensitive actual byte-range excluded");
        headers.clear();headers.put("If-Range","fixture-etag");check(!HlsPrefetchPolicy.eligible(true,false,false,"https://cdn.example.invalid/vod.m3u8",headers),"conditional range excluded");
        headers.clear();headers.put("Cookie","fixture");headers.put("Authorization","Bearer fixture");Map<String,String> original=new LinkedHashMap<>(headers);
        check(HlsPrefetchPolicy.eligible(true,false,false,"https://cdn.example.invalid/vod.m3u8",headers),"ordinary authenticated HLS does not lose account headers");
        check(headers.equals(original),"classification never mutates source authentication");
        String controller=new String(Files.readAllBytes(Paths.get(args[0],"android/src/main/java/com/pilipala/marcomovie/PlaybackController.java")),"UTF-8");
        int at=controller.indexOf("HlsStreamProxy.register(");String route=controller.substring(at,controller.indexOf("} catch",at));
        check(route.contains("HlsPrefetchPolicy.eligible(")&&!route.contains("GoldEngine.isGold"),"actual player route uses tested cross-source policy");
        check(route.contains("candidate.getClass() == MoviePlayer.class")&&route.contains("AlistEngine.PREFIX")&&route.contains("EmbyLibrary.PREFIX"),"actual backend and managed-library guards wired");
        check(route.contains("_hlsPrefetchDisabled"),"special source has explicit nonpersistent opt-out");
        System.out.println("ALL PASS HlsPrefetchPolicyChecks: "+checks+"; local policy only, not live source acceptance");
    }
}
