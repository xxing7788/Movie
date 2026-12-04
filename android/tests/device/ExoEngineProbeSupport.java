package com.pilipala.marcomovie;
import org.json.JSONObject;

/** Actual runtime verification; never changes the saved engine or injects a player override. */
final class ExoEngineProbeSupport {
    static JSONObject require(TvHistorySourceProbe probe,JSONObject state)throws Exception {
        return probe.ui(()->{
            MainActivity a=probe.activity;
            int saved=a.prefs.getInt(Prefs.PLAYER_ENGINE,Prefs.DEFAULT_PLAYER_ENGINE);
            state.put("saved_engine_preference",saved);
            if(saved!=0)throw new AssertionError("saved_engine_is_not_Exo_no_setting_was_changed");
            MoviePlayer player=a.player;
            if(player!=null){
                String actual=player.getClass().getSimpleName();state.put("actual_player_class",actual);
                java.lang.reflect.Field mode=MoviePlayer.class.getDeclaredField("ijkMode");mode.setAccessible(true);
                java.lang.reflect.Field exo=MoviePlayer.class.getDeclaredField("exo");exo.setAccessible(true);
                boolean correct=player.getClass()==MoviePlayer.class&&!mode.getBoolean(player)&&exo.get(player)!=null;
                state.put("actual_exo_verified",correct);
                if(a.playbackControls!=null)state.put("live_manifest_retry_count",a.playbackControls.resolved.media.optInt("_liveManifestRetryCount",0));
                if(!correct){probe.report.put("engine_mismatch",state);throw new AssertionError("Exo_selected_but_actual_backend_is_"+actual);}
                Throwable error=((androidx.media3.exoplayer.ExoPlayer)exo.get(player)).getPlayerError();
                if(error!=null){
                    org.json.JSONArray causes=new org.json.JSONArray();int depth=0;
                    while(error!=null&&depth++<6){
                        String message=probe.safe(String.valueOf(error.getMessage())).replaceAll("data:[^\\s]+","[DATA]");
                        causes.put(new JSONObject().put("type",error.getClass().getSimpleName()).put("message",message.substring(0,Math.min(350,message.length()))));error=error.getCause();
                    }
                    state.put("sanitized_error_chain",causes);
                }
            }
            return state;
        });
    }
}
