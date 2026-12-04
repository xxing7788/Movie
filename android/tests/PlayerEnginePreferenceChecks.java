package com.pilipala.marcomovie;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** No Android runtime/device: verify engine priority and the actual factory's policy wiring. */
public final class PlayerEnginePreferenceChecks {
    static int checks;
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    static String read(Path root,String name)throws Exception{
        return new String(Files.readAllBytes(root.resolve("android/src/main/java/com/pilipala/marcomovie/"+name)),StandardCharsets.UTF_8);
    }
    public static void main(String[] args)throws Exception {
        for(int requested:new int[]{0,1,2,3})for(boolean live:new boolean[]{false,true})for(int hint:new int[]{-1,0,1,2,3,99}){
            int selected=PlayerEnginePolicy.initialEngine(requested,live,hint);
            check(selected==requested,"user engine "+requested+" retained for live="+live+", source playerType="+hint);
            check(PlayerEnginePolicy.prefersIjk(selected)==(requested==2),"only explicit IJK selection prefers IJK");
        }
        check(Prefs.DEFAULT_PLAYER_ENGINE==PlayerEnginePolicy.EXO,"missing preference defaults to Exo consistently");
        check(PlayerEnginePolicy.initialEngine(-1,true,2)==0,"invalid negative preference cannot force native IJK");
        check(PlayerEnginePolicy.initialEngine(99,false,2)==0,"invalid unknown preference safely defaults to Exo");
        Path root=Paths.get(args[0]);String controller=read(root,"PlaybackController.java");
        int start=controller.indexOf("int engPref = enginePreference;"),end=controller.indexOf("String rawPlayUrl",start);
        check(start>=0&&end>start,"player factory uses the UI-captured preference snapshot");
        String factory=controller.substring(start,end);
        check(factory.contains("PlayerEnginePolicy.prefersIjk(engPref)"),"actual factory uses tested IJK selection policy");
        check(!factory.contains("optBoolean(\"live\"")&&!factory.contains("\"playerType\""),"factory cannot silently reintroduce live/source engine overrides");
        check(controller.contains("PlayerEnginePolicy.initialEngine(")&&controller.contains("enginePreference == PlayerEnginePolicy.SYSTEM"),"surface and backend setup share the same selection snapshot");
        check(controller.contains("此设备的 MPV 内核不可用，本次改用 Exo")&&controller.contains("MPV 播放异常，本次改用 Exo")
                &&controller.contains("解码失败，本次改用系统播放器"),"real recovery/unavailable backends are visibly announced");
        for(String name:new String[]{"PlaybackController.java","SettingsScreen.java","MobileIosSettings.java","MobileShell.java","PlaybackControls.java","CrashReportStore.java"}){
            String code=read(root,name);
            check(code.contains("Prefs.DEFAULT_PLAYER_ENGINE")&&!code.contains("getInt(Prefs.PLAYER_ENGINE, 2)"),name+" shares Exo default without migrating saved preferences");
        }
        check(!controller.contains("putInt(Prefs.PLAYER_ENGINE"),"playback never rewrites the user's saved engine to implement recovery");
        String controls=read(root,"PlaybackControls.java");
        check(controls.contains("PlaybackController.resetPlaybackAttempts(resolved)")&&controls.contains("PlaybackController.resetPlaybackAttempts(a.activeEpisode)"),"explicit engine switching clears stale live and VOD recovery flags");
        check(controls.split("reloadSelectedEngine\\(\\);",-1).length-1==2,"both playback engine menus restart using the fresh explicit selection");
        System.out.println("ALL PASS PlayerEnginePreferenceChecks: "+checks+"; local policy/factory checks, no TV installation");
    }
}
