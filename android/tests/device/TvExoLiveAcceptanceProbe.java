package com.pilipala.marcomovie;
import android.os.SystemClock;
import java.util.*;
import org.json.*;

/** Actual original-subscription channel decoding on TV, via production catalog/player paths. */
public final class TvExoLiveAcceptanceProbe extends TvHistorySourceProbe {
    @Override public void onCreate(android.os.Bundle args){
        android.media.AudioManager audio=(android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
        audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,android.media.AudioManager.ADJUST_MUTE,0);super.onCreate(args);
    }
    @Override void history()throws Exception{report.put("history_source_records",ui(()->activity.watchHistoryRecords().size()));}
    @Override JSONObject playerState()throws Exception {
        JSONObject state=ExoEngineProbeSupport.require(this,super.playerState());
        return ui(()->{
            if(activity.player instanceof TvBoxPlayer){
                java.lang.reflect.Field field=TvBoxPlayer.class.getDeclaredField("ijk");field.setAccessible(true);
                tv.danmaku.ijk.media.player.IjkMediaPlayer player=(tv.danmaku.ijk.media.player.IjkMediaPlayer)field.get(activity.player);
                JSONObject decoder=state.optJSONObject("decoder");if(decoder==null){decoder=new JSONObject();state.put("decoder",decoder);}
                decoder.put("video_decode_fps",player.getVideoDecodeFramesPerSecond()).put("video_output_fps",player.getVideoOutputFramesPerSecond())
                        .put("first_frame_ms",activity.player.getFirstFrameMs()).put("video_width",player.getVideoWidth()).put("video_height",player.getVideoHeight());
            }
            return state;
        });
    }
    boolean rendering(JSONObject state)throws Exception {
        JSONObject decoder=state.optJSONObject("decoder");
        return state.optBoolean("prepared")&&state.optBoolean("is_playing")&&decoder!=null
                &&(decoder.optInt("video_rendered")>8||decoder.optDouble("video_output_fps")>1&&decoder.optLong("first_frame_ms",-1)>=0&&decoder.optInt("video_width")>0);
    }
    void videoFrame(JSONObject result)throws Exception {
        java.util.concurrent.CountDownLatch done=new java.util.concurrent.CountDownLatch(1);
        android.graphics.Bitmap frame=android.graphics.Bitmap.createBitmap(320,180,android.graphics.Bitmap.Config.ARGB_8888);
        int[] status={-1};
        ui(()->{
            if(activity.playbackControls==null){done.countDown();return null;}
            java.lang.reflect.Field f=VideoOutput.class.getDeclaredField("current");f.setAccessible(true);
            android.view.Surface surface=(android.view.Surface)f.get(activity.playbackControls.surface);
            if(surface==null||!surface.isValid()){done.countDown();return null;}
            android.view.PixelCopy.request(surface,frame,value->{status[0]=value;done.countDown();},activity.ui);return null;
        });
        done.await(4,java.util.concurrent.TimeUnit.SECONDS);result.put("pixel_copy_status",status[0]);
        if(status[0]==android.view.PixelCopy.SUCCESS){
            int[] pixels=new int[320*180];frame.getPixels(pixels,0,320,0,0,320,180);int lit=0;
            for(int pixel:pixels)if(((pixel>>16)&255)+((pixel>>8)&255)+(pixel&255)>45)lit++;
            result.put("nonblack_surface_pixels",lit);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();frame.compress(android.graphics.Bitmap.CompressFormat.PNG,100,bytes);
            result.put("surface_image_base64",android.util.Base64.encodeToString(bytes.toByteArray(),android.util.Base64.NO_WRAP));
        }
        // A callback can still own the bitmap after an unusual driver timeout.
        if(done.getCount()==0)frame.recycle();
    }
    @Override void sourceCase()throws Exception {
        Map<String,?> initial=activity.prefs.getAll();
        String[] transientKeys={Prefs.LIVE_LAST_SOURCE_URL,Prefs.LIVE_STREAM_METRICS};
        try {
            check(ui(()->{
                new SettingsScreen(activity).content();
                android.view.View button=activity.root.findViewWithTag("settings-catpaw-update");
                // A single-bundle click now performs a real update. Playback acceptance must never trigger it.
                return button!=null&&button.hasOnClickListeners();
            }),"manual_cat_update_button_is_wired_without_executing_update");
            List<LiveCatalog.Source> sources=ui(()->LiveController.rawSourcesFor(activity));LiveCatalog.Source selected=null;
            for(LiveCatalog.Source source:sources)if(UserTelevisionSource.ADDRESS.equals(source.url)){selected=source;break;}
            check(selected!=null,"original_user_television_subscription_is_integrated");final LiveCatalog.Source original=selected;
            LiveCatalog.Catalog catalog=source(()->LiveController.loadCatalog(activity,original,true));
            report.put("list_loading_path",UserTelevisionCatalog.lastMode);
            report.put("catalog_groups",catalog.groups.size()).put("catalog_channels",catalog.channelCount()).put("catalog_streams",catalog.streamCount());
            check(catalog.channelCount()>20&&catalog.streamCount()>=catalog.channelCount(),"real_tv_reads_and_merges_original_channel_catalog");
            ui(()->{activity.liveSources();return null;});long until=SystemClock.elapsedRealtime()+25000;boolean cards=false;
            while(SystemClock.elapsedRealtime()<until){cards=ui(()->activity.root.findViewWithTag("v17-live-channel:0")!=null);if(cards)break;SystemClock.sleep(500);}
            report.put("live_page_has_channel_cards",cards);check(cards,"normal_live_page_renders_actual_channel_cards");
            JSONArray cases=new JSONArray();report.put("channel_cases",cases);int passed=0;
            for(String name:new String[]{"CCTV-1","湖南卫视","江苏卫视"}){
                LiveCatalog.Channel channel=null;
                for(LiveCatalog.Group group:catalog.groups)for(LiveCatalog.Channel item:group.channels)
                    if(name.equals(LiveQualityPolicy.canonicalChannelName(item.name))){channel=item;break;}
                JSONObject result=new JSONObject().put("channel",name);cases.put(result);
                if(channel==null){result.put("passed",false).put("failure","channel_absent");continue;}
                final LiveCatalog.Channel chosen=channel;
                try {
                    muted();ui(()->{
                        if(activity.isDestroyed()||activity.isFinishing()||MainActivity.activeActivity!=activity||!activity.layoutReady)
                            throw new AssertionError("activity_changed_before_live_channel_test");
                        LiveController.playFromCatalog(activity,original,catalog,chosen,chosen.streams.get(0),new TvSearchContext(activity.config,activity.privateMode,activity.engineEpoch));return null;
                    });
                    long deadline=SystemClock.elapsedRealtime()+45000;JSONObject first=null;JSONArray samples=new JSONArray();
                    while(SystemClock.elapsedRealtime()<deadline){
                        JSONObject state=playerState();samples.put(state);JSONObject decoder=state.optJSONObject("decoder");
                        if(rendering(state)){
                            if(first==null)first=state;
                            else if(decoder.optInt("video_rendered")>first.getJSONObject("decoder").optInt("video_rendered")+35
                                    ||decoder.optDouble("video_output_fps")>1&&state.optInt("position_ms")>first.optInt("position_ms")+1500)break;
                        }
                        SystemClock.sleep(750);
                    }
                    result.put("startup_samples",samples);
                    if(first==null)throw new AssertionError("no_decoded_video_frames");
                    SystemClock.sleep(10000);
                    // A single sample can coincide with an HLS segment refresh.
                    // Observe a bounded recovery window, then require three
                    // consecutive advancing-frame samples rather than ignore it.
                    JSONArray continuity=new JSONArray();JSONObject later=null;int consecutive=0,buffering=0,previousFrames=-1;
                    long recoveryDeadline=SystemClock.elapsedRealtime()+20000;
                    boolean progress=false;
                    while(SystemClock.elapsedRealtime()<recoveryDeadline){
                        later=playerState();continuity.put(later);JSONObject decoder=later.optJSONObject("decoder");
                        int frames=decoder==null?-1:decoder.optInt("video_rendered",-1);
                        if(later.optInt("state")==2)buffering++;
                        boolean advancing=rendering(later)&&previousFrames>=0&&frames>previousFrames+5
                                &&frames>first.getJSONObject("decoder").optInt("video_rendered")+100;
                        consecutive=advancing?consecutive+1:0;previousFrames=frames;
                        if(consecutive>=3){progress=true;break;}
                        SystemClock.sleep(1000);
                    }
                    result.put("first",first).put("later",later).put("continuity_samples",continuity)
                            .put("buffering_samples",buffering).put("consecutive_advancing_samples",consecutive);
                    if(!progress)throw new AssertionError("live_video_not_continuously_decoded");
                    videoFrame(result);
                    result.put("passed",true);passed++;check(true,"live_"+name+"_decoded_and_progressed");SystemClock.sleep(4000);
                }catch(Throwable failure){result.put("passed",false).put("failure_type",failure.getClass().getSimpleName()).put("failure",safe(String.valueOf(failure.getMessage())));}
                finally{ui(()->{activity.leavePlayback();return null;});SystemClock.sleep(500);}
            }
            report.put("live_channels_passed",passed).put("audible_av_sync_tested",false);
            check(passed==3,"three_real_television_channels_decoded_silently");
        } finally {
            boolean restored=ui(()->{
                activity.releasePlayer();if(activity.appDialog!=null)activity.appDialog.dismiss();
                android.content.SharedPreferences.Editor edit=activity.prefs.edit();
                for(String key:transientKeys){Object value=initial.get(key);if(value==null)edit.remove(key);else if(value instanceof String)edit.putString(key,(String)value);}
                if(!edit.commit())return false;
                Map<String,?> now=activity.prefs.getAll();for(String key:transientKeys)if(!Objects.equals(initial.get(key),now.get(key)))return false;
                return true;
            });report.put("temporary_live_selection_and_metrics_restored",restored);
            check(restored,"live_navigation_and_metrics_restored_to_original_values");
        }
    }
}
