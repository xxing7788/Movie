package com.pilipala.marcomovie;

import android.os.SystemClock;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.*;
import org.json.*;

/** Authorized real-source playback; fixture danmu, if needed, is separately labelled and never saved. */
public class TvGoldDanmuContinuityProbe extends TvHistorySourceProbe {
    final List<WatchHistory.Entry> records=new ArrayList<>();
    final Map<String,Float> previousScroll=new HashMap<>();
    final JSONArray loads=new JSONArray(),transitions=new JSONArray();
    final JSONArray playbackAnomalies=new JSONArray();
    long observationStart;boolean observingContinuity;
    @Override public void onCreate(android.os.Bundle value){
        android.media.AudioManager audio=(android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
        audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,android.media.AudioManager.ADJUST_MUTE,0);super.onCreate(value);
    }
    @Override void history()throws Exception{records.addAll(ui(()->activity.watchHistoryRecords()));report.put("history_source_records",records.size());}
    @Override JSONObject playerState()throws Exception{
        JSONObject state=ExoEngineProbeSupport.require(this,super.playerState());
        return ui(()->{
            if(activity.player!=null){
                Field f=MoviePlayer.class.getDeclaredField("exo");f.setAccessible(true);ExoPlayer exo=(ExoPlayer)f.get(activity.player);
                state.put("buffered_position_ms",exo.getBufferedPosition()).put("buffered_duration_ms",exo.getTotalBufferedDuration()).put("is_loading",exo.isLoading());
                Field uri=MoviePlayer.class.getDeclaredField("uri");uri.setAccessible(true);Object address=uri.get(activity.player);
                android.net.Uri parsed=(android.net.Uri)address;String path=parsed==null?"":parsed.getPath();
                state.put("local_hls_proxy",address!=null&&HlsStreamProxy.isListenerHlsRoute(address.toString()))
                        .put("direct_hls_path",path!=null&&path.toLowerCase(Locale.ROOT).contains(".m3u8"));
            }
            return state;
        });
    }
    Map<String,Object> danmuPrefs(){
        Map<String,Object> values=new TreeMap<>();
        for(Map.Entry<String,?> entry:getTargetContext().getSharedPreferences(DanmuSettingsPanel.PREFS_FILE,0).getAll().entrySet())
            if(entry.getKey().startsWith("danmu_")||entry.getKey().equals(Prefs.DANMAKU_DEFAULT))values.put(entry.getKey(),entry.getValue());
        return values;
    }
    void observeLoads()throws Exception{
        ui(()->{
            observationStart=SystemClock.elapsedRealtime();observingContinuity=true;
            Field field=MoviePlayer.class.getDeclaredField("exo");field.setAccessible(true);ExoPlayer exo=(ExoPlayer)field.get(activity.player);
            exo.addAnalyticsListener(new AnalyticsListener(){
                void load(String kind,LoadEventInfo info,MediaLoadData media,IOException error){try{
                    JSONObject value=new JSONObject().put("kind",kind).put("elapsed_ms",SystemClock.elapsedRealtime()-observationStart)
                            .put("load_duration_ms",info.loadDurationMs).put("bytes_loaded",info.bytesLoaded).put("data_type",media.dataType)
                            .put("media_start_ms",media.mediaStartTimeMs).put("media_end_ms",media.mediaEndTimeMs)
                            .put("within_continuity_window",observingContinuity);
                    if(error!=null)value.put("error_type",error.getClass().getSimpleName());loads.put(value);
                }catch(Exception ignored){}}
                @Override public void onLoadCompleted(EventTime time,LoadEventInfo info,MediaLoadData data){load("completed",info,data,null);}
                @Override public void onLoadStarted(EventTime time,LoadEventInfo info,MediaLoadData data){load("started",info,data,null);}
                @Override public void onLoadError(EventTime time,LoadEventInfo info,MediaLoadData data,IOException error,boolean canceled){load(canceled?"canceled-error":"error",info,data,error);}
                @Override public void onPlaybackStateChanged(EventTime time,int state){try{transitions.put(new JSONObject().put("elapsed_ms",SystemClock.elapsedRealtime()-observationStart).put("state",state).put("within_continuity_window",observingContinuity));}catch(Exception ignored){}}
                @Override public void onAudioUnderrun(EventTime time,int size,long bufferMs,long sinceFeedMs){try{playbackAnomalies.put(new JSONObject().put("kind","audio_underrun").put("elapsed_ms",SystemClock.elapsedRealtime()-observationStart).put("buffer_size",size).put("buffer_ms",bufferMs).put("since_last_feed_ms",sinceFeedMs));}catch(Exception ignored){}}
                @Override public void onAudioSinkError(EventTime time,Exception error){try{playbackAnomalies.put(new JSONObject().put("kind","audio_sink_error").put("elapsed_ms",SystemClock.elapsedRealtime()-observationStart).put("error_type",error.getClass().getSimpleName()));}catch(Exception ignored){}}
                @Override public void onDroppedVideoFrames(EventTime time,int count,long elapsedMs){try{playbackAnomalies.put(new JSONObject().put("kind","dropped_video_frames").put("elapsed_ms",SystemClock.elapsedRealtime()-observationStart).put("dropped",count).put("window_ms",elapsedMs));}catch(Exception ignored){}}
            });return null;
        });
    }
    Cms.Site selectedSite(boolean gold)throws Exception{
        for(Cms.Site site:ui(()->new ArrayList<>(activity.config.sites))){
            if(gold?GoldEngine.KEY.equals(site.key):site.api!=null&&site.api.contains("/spider/biliys/"))return site;
        }
        throw new AssertionError(gold?"configured_gold_source_not_found":"configured_bili_source_not_found");
    }
    static final class Target {Cms.Site site;Cms.Video video;Cms.Line line;Cms.Episode episode;int resume;}
    Target target(boolean gold)throws Exception{
        Cms.Site site=selectedSite(gold);WatchHistory.Entry recent=null;
        for(WatchHistory.Entry entry:records)if(site.key.equals(entry.site)&&(!gold?entry.title!=null&&entry.title.contains("鬼灭"):true))
            if(recent==null||entry.updated>recent.updated)recent=entry;
        SourceEngine engine=source(()->activity.engine(site));String id=recent==null?null:recent.id;
        if(id==null||id.isEmpty())for(String term:new String[]{"鬼灭之刃 柱训练篇","鬼灭之刃"}){
            Cms.Listing listing=Cms.listing(source(()->engine.search(term,1)));
            for(Cms.Video video:listing.videos)if(video.title!=null&&video.title.contains("鬼灭")){id=video.id;break;}
            if(id!=null&&!id.isEmpty())break;
        }
        check(id!=null&&!id.isEmpty(),gold?"gold_existing_or_matching_video_found":"same_demon_slayer_video_found");
        final String identity=id;Cms.Listing detail=Cms.listing(source(()->engine.detail(identity)));check(!detail.videos.isEmpty(),"real_source_detail_loaded");
        Target value=new Target();value.site=site;value.video=detail.videos.get(0);
        for(Cms.Line line:value.video.lines)if(!line.episodes.isEmpty()&&(value.line==null||recent!=null&&line.name.equals(recent.line)))value.line=line;
        check(value.line!=null,"real_source_has_playable_episode");
        int index=recent==null?0:Math.max(0,Math.min(recent.index,value.line.episodes.size()-1));value.episode=value.line.episodes.get(index);
        value.resume=recent==null?0:Math.max(0,recent.position);
        if(recent!=null&&recent.duration>0&&recent.duration-value.resume<120000)value.resume=0;
        report.put("tested_source",site.name).put("tested_video",value.video.title).put("tested_line",safe(value.line.name))
                .put("episode_index",index).put("resume_ms",value.resume);
        return value;
    }
    void open(Target value)throws Exception{
        muted();ui(()->{activity.changeEpisode(value.site,value.video,value.line,value.episode,value.resume);return null;});
        long deadline=SystemClock.elapsedRealtime()+50000;JSONObject first=null;JSONArray samples=new JSONArray();
        while(SystemClock.elapsedRealtime()<deadline){
            JSONObject state=playerState();samples.put(state);JSONObject decoder=state.optJSONObject("decoder");
            if(state.optBoolean("prepared")&&state.optBoolean("is_playing")&&state.optInt("position_ms")>=value.resume-1000&&decoder!=null&&decoder.optInt("video_rendered")>10){
                if(first==null)first=state;else if(state.optInt("position_ms")>first.optInt("position_ms")+1000){report.put("startup_samples",samples);check(true,"real_selected_exo_decodes_and_advances");return;}
            }
            if(!state.optString("error").isEmpty()){report.put("startup_samples",samples);throw new AssertionError("real_source_playback_error");}
            SystemClock.sleep(500);
        }
        report.put("startup_samples",samples);throw new AssertionError("real_source_no_decoded_progress_within_startup_budget");
    }
    JSONObject overlayState()throws Exception{
        return ui(()->{
            JSONObject state=new JSONObject();PlaybackControls controls=activity.playbackControls;
            if(controls==null)return state.put("has_overlay",false);
            DanmakuView view=controls.danmaku;state.put("has_overlay",true).put("enabled",view.enabled).put("scroll_enabled",view.showScroll)
                    .put("legacy_data_count",view.legacyItems.size()).put("segmented",view.hasSegmentCache()).put("active_slots",view.layoutEngine.getActiveCount())
                    .put("natural_draw_has_items",view.getFrameItemsForTest().size());
            Map<String,Float> now=new HashMap<>();int moved=0,pinned=0;
            for(DanmuSegmentCache.ActiveSlot slot:view.layoutEngine.getSlots())if(slot.active&&slot.id!=null){
                if(slot.mode==1){Float before=previousScroll.get(slot.id);if(before!=null&&slot.x<before-3)moved++;now.put(slot.id,slot.x);}else pinned++;
            }
            previousScroll.clear();previousScroll.putAll(now);return state.put("scroll_slots",now.size()).put("pinned_slots",pinned).put("rolling_pairs_advanced",moved);
        });
    }
    void gold()throws Exception{
        Target value=target(true);open(value);observeLoads();JSONObject first=playerState(),previous=first;JSONArray samples=new JSONArray();
        long start=SystemClock.elapsedRealtime(),last=start,flat=0,maxFlat=0;int buffers=0,stalls=0,previousState=3;
        while(SystemClock.elapsedRealtime()-start<90000){
            SystemClock.sleep(500);JSONObject state=playerState();long now=SystemClock.elapsedRealtime();state.put("elapsed_ms",now-start);samples.put(state);
            if(!state.optString("error").isEmpty()){report.put("continuous_samples",samples);throw new AssertionError("gold_error_during_continuity_window");}
            int code=state.optInt("state");if(code==2&&previousState!=2)buffers++;previousState=code;
            JSONObject decoder=state.optJSONObject("decoder"),oldDecoder=previous.optJSONObject("decoder");
            boolean advancing=state.optInt("position_ms")>previous.optInt("position_ms")+100
                    ||decoder!=null&&oldDecoder!=null&&decoder.optInt("video_rendered")>oldDecoder.optInt("video_rendered")+3;
            if(advancing)flat=0;else{flat+=now-last;if(flat>=1000&&flat-(now-last)<1000)stalls++;maxFlat=Math.max(maxFlat,flat);}
            previous=state;last=now;
            if(samples.length()%30==0)check(true,"gold_continuity_sampled_"+((now-start)/1000)+"s");
        }
        int exactBuffers=ui(()->{observingContinuity=false;int count=0;for(int i=0;i<transitions.length();i++){JSONObject event=transitions.getJSONObject(i);if(event.optBoolean("within_continuity_window")&&event.optInt("state")==2)count++;}return count;});
        report.put("continuous_samples",samples).put("continuous_window_ms",last-start).put("rebuffer_events",exactBuffers).put("sampled_rebuffer_events",buffers).put("stalls_at_least_one_second",stalls)
                .put("max_nonadvancing_ms",maxFlat).put("continuity_first",first).put("continuity_last",previous);
        check(previous.optInt("position_ms")>first.optInt("position_ms")+80000,"gold_media_time_advances_for_ninety_second_window");
        check(exactBuffers==0&&buffers==0&&stalls==0,"gold_no_repeated_buffer_or_one_second_freeze_in_window");
        int target=previous.optInt("position_ms")+15000;
        ui(()->{activity.playbackControls.recordUserSeek(target);activity.player.seekTo(target);return null;});SystemClock.sleep(5000);
        JSONObject seek=playerState();report.put("after_seek",seek);check(seek.optBoolean("is_playing")&&seek.optInt("position_ms")>=target-1000,"gold_seek_resumes_on_selected_exo");
        ui(()->{activity.leavePlayback();return null;});value.resume=target;open(value);report.put("reopen_state",playerState());check(true,"gold_exit_and_reopen_advances");
    }
    int motionWindow(long millis,JSONArray samples)throws Exception{
        int moving=0;long end=SystemClock.elapsedRealtime()+millis;
        while(SystemClock.elapsedRealtime()<end){JSONObject state=overlayState();samples.put(state);moving+=state.optInt("rolling_pairs_advanced");if(moving>=4)return moving;SystemClock.sleep(400);}
        return moving;
    }
    void fixture()throws Exception{
        ui(()->{
            DanmakuView view=activity.playbackControls.danmaku;view.detachSegmentCache();view.setBlockFilter(DanmuProvider.BlockFilter.EMPTY);view.setTimeOffsetMs(0);
            view.showScroll=true;List<DanmuProvider.DanmuItem> values=new ArrayList<>();long start=Math.max(0,activity.player.getCurrentPosition()-1000);
            for(int i=0;i<180;i++)values.add(new DanmuProvider.DanmuItem("motion-fixture-"+i,start+i*350,1,0xffffff,"弹幕恢复测试 · "+i));
            view.setLegacyItems(values);view.enabled(true);return null;
        });previousScroll.clear();
    }
    void danmu()throws Exception{
        Target value=target(false);open(value);previousScroll.clear();JSONArray actual=new JSONArray();
        int moving=motionWindow(35000,actual);boolean real=moving>=4;report.put("real_danmu_samples",actual).put("real_danmu_motion_verified",real);
        if(!real){report.put("synthetic_overlay_fixture_used",true);fixture();JSONArray synthetic=new JSONArray();check(motionWindow(7000,synthetic)>=4,"separately_labelled_synthetic_overlay_moves_on_real_player");report.put("synthetic_overlay_samples",synthetic);}
        else report.put("synthetic_overlay_fixture_used",false);
        JSONArray recoveries=new JSONArray();
        for(int attempt=0;attempt<3;attempt++){
            // A native-only 180ms pause models a short buffering edge without touching saved preferences.
            ui(()->{activity.player.pause();return null;});SystemClock.sleep(180);ui(()->{activity.player.start();return null;});
            previousScroll.clear();JSONArray samples=new JSONArray();int recovered=motionWindow(6000,samples);recoveries.put(new JSONObject().put("samples",samples).put("moving_pairs",recovered));
            check(recovered>=4,"danmu_recovers_after_short_native_pause_"+attempt);
        }
        report.put("short_pause_recoveries",recoveries).put("short_pause_is_not_an_upstream_network_loss_test",true);
        check(ui(()->activity.player.isPlaying()),"real_player_running_before_user_pause");
        ui(()->{PlaybackController.togglePlayback(activity);return null;});SystemClock.sleep(350);
        JSONObject paused=playerState();Map<String,Float> before=new HashMap<>();ui(()->{for(DanmuSegmentCache.ActiveSlot slot:activity.playbackControls.danmaku.layoutEngine.getSlots())if(slot.active&&slot.mode==1)before.put(slot.id,slot.x);return null;});
        SystemClock.sleep(1200);JSONObject after=playerState();boolean frozen=ui(()->{for(DanmuSegmentCache.ActiveSlot slot:activity.playbackControls.danmaku.layoutEngine.getSlots())if(slot.active&&before.containsKey(slot.id)&&Math.abs(slot.x-before.get(slot.id))>2)return false;return true;});
        check(!before.isEmpty()&&!after.optBoolean("is_playing")&&Math.abs(after.optInt("position_ms")-paused.optInt("position_ms"))<200&&frozen,"user_pause_freezes_media_and_danmu");
        ui(()->{PlaybackController.togglePlayback(activity);return null;});JSONArray resumed=new JSONArray();previousScroll.clear();check(motionWindow(7000,resumed)>=4,"user_resume_restarts_natural_danmu_draws");report.put("resume_samples",resumed);
        int target=ui(()->activity.player.getCurrentPosition()+15000);ui(()->{activity.playbackControls.recordUserSeek(target);activity.player.seekTo(target);return null;});
        SystemClock.sleep(2000);previousScroll.clear();JSONArray seek=new JSONArray();check(motionWindow(10000,seek)>=4,"danmu_advances_after_fifteen_second_seek");report.put("after_seek_danmu_samples",seek);
        report.put("danmu_runtime_rendering_checks_passed",true).put("real_danmu_acceptance_passed",real);
    }
    @Override void sourceCase()throws Exception{
        Map<String,Object> settings=danmuPrefs();
        try{
            if("diagnose".equals(args.getString("mode"))){
                JSONArray saved=new JSONArray();
                for(CrashReportStore.CrashReport entry:CrashReportStore.loadUnsubmittedReports(activity.getFilesDir()))
                    if(entry.stackTrace.contains("AbstractMethodError")&&entry.stackTrace.contains("androidx.media3.exoplayer.analytics.AnalyticsListener"))
                        saved.put(new JSONObject().put("summary",safe(entry.summary)).put("stack",safe(entry.stackTrace.substring(0,Math.min(7000,entry.stackTrace.length())))));
                report.put("known_probe_crash_reports",saved);
                Class<?> observer=Class.forName("com.pilipala.marcomovie.TvGoldDanmuContinuityProbe$1");
                Set<String> methods=new HashSet<>();for(java.lang.reflect.Method method:observer.getDeclaredMethods())methods.add(method.getName());
                report.put("observer_declared_method_count",observer.getDeclaredMethods().length);
                check(methods.contains("onEvents")&&methods.contains("onRenderedFirstFrame")&&methods.contains("onAudioPositionAdvancing"),"analytics_default_interface_forwarders_present_in_test_dex");
                java.lang.reflect.Constructor<?> constructor=observer.getDeclaredConstructor(TvGoldDanmuContinuityProbe.class);constructor.setAccessible(true);
                AnalyticsListener listener=(AnalyticsListener)constructor.newInstance(this);
                listener.onEvents(null,null);listener.onRenderedFirstFrame(null,null,0);listener.onAudioPositionAdvancing(null,0);
                check(true,"analytics_default_callbacks_execute_without_abstract_method_error");
            }else if("gold".equals(args.getString("mode")))gold();else danmu();
        }
        finally{report.put("danmu_settings_including_server_and_secret_unchanged",settings.equals(danmuPrefs()));
            report.put("media_load_events",ui(()->new JSONArray(loads.toString()))).put("playback_state_transitions",ui(()->new JSONArray(transitions.toString())))
                    .put("playback_anomalies",ui(()->new JSONArray(playbackAnomalies.toString())));}
    }
}
