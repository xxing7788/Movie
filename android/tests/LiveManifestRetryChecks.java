package com.pilipala.marcomovie;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
public final class LiveManifestRetryChecks {
    static int checks;
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    public static void main(String[] args)throws Exception {
        check(PlaybackFailure.retryLiveManifest(true,3002,0),"live malformed playlist can refresh once");
        check(!PlaybackFailure.retryLiveManifest(true,3002,1),"second malformed response cannot loop indefinitely");
        check(!PlaybackFailure.retryLiveManifest(false,3002,0),"VOD is not silently restarted by live recovery");
        for(int code:new int[]{2001,2004,3001,3003,3004,4001,5001,6001,6006})
            check(!PlaybackFailure.retryLiveManifest(true,code,0),"auth/network/unsupported/decoder/DRM code "+code+" is not retried as malformed live manifest");
        check(!PlaybackFailure.decoderFallback(3002),"malformed playlist is not a reason to change decoder/backend");
        check(PlaybackFailure.message(3002,200).contains("播放清单"),"manifest error message identifies the actual failing layer");
        check(PlaybackFailure.message(3002,403).contains("拒绝访问"),"permission refusal remains explicit and takes precedence");
        String code=new String(Files.readAllBytes(Paths.get(args[0],"android/src/main/java/com/pilipala/marcomovie/PlaybackController.java")),StandardCharsets.UTF_8);
        int start=code.indexOf("if (PlaybackFailure.retryLiveManifest("),end=code.indexOf("if (!\"live\".equals(s.key)",start);
        check(start>=0&&end>start,"actual controller invokes the bounded retry policy");String recovery=code.substring(start,end);
        check(recovery.contains("session == a.playbackSession")&&recovery.contains("ticket == a.generation")&&recovery.contains("a.player == ready"),"leaving/replacing the player cancels stale scheduled recovery");
        check(!recovery.contains("putInt")&&!recovery.contains("createIjk")&&!recovery.contains("_systemFallback"),"retry never rewrites preference or switches backend");
        check(recovery.contains("!a.prepared || a.playing"),"paused live playback is not automatically resumed by delayed recovery");
        check(code.contains("\"_liveManifestRetryCount\"}) episode.media.remove(key)"),"explicit replay/engine switch resets the one-shot recovery budget");
        System.out.println("ALL PASS LiveManifestRetryChecks: "+checks+"; recovery logic only, no guarantee of provider stability");
    }
}
