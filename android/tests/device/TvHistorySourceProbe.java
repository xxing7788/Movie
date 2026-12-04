package com.pilipala.marcomovie;

import android.app.*;
import android.content.*;
import android.media.AudioManager;
import android.os.*;
import androidx.media3.exoplayer.ExoPlayer;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Temporary same-signed TV acceptance probe. No account/settings writes or history deletion. */
public class TvHistorySourceProbe extends Instrumentation {
    volatile MainActivity activity;
    Bundle args;
    final CountDownLatch launched=new CountDownLatch(1);
    final JSONObject report=new JSONObject();
    int checks;
    final ExecutorService worker=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"history-source-probe");t.setDaemon(true);return t;});
    final String[] protectedKeys={Prefs.PLAYER_ENGINE,Prefs.TUNNELED_PLAYBACK,Prefs.DECODER_MODE,
            Prefs.VIDEO_OUTPUT,Prefs.GOLD_TOKEN,Prefs.GOLD_DEVICE,Prefs.ORIGIN};
    final Map<String,Object> before=new HashMap<>();
    @Override public void onCreate(Bundle value){super.onCreate(value);args=value==null?new Bundle():value;start();}
    @Override public void callActivityOnCreate(Activity a,Bundle state){super.callActivityOnCreate(a,state);if(a instanceof MainActivity){activity=(MainActivity)a;launched.countDown();}}
    void awaitReadyActivity()throws Exception {
        // onCreate/config != null precede the first layout. Density calibration may
        // recreate that first Activity, so do not start playback against its stale token.
        MainActivity candidate=null;int stable=0;long end=SystemClock.elapsedRealtime()+25000;
        while(SystemClock.elapsedRealtime()<end){
            MainActivity current=ui(()->{
                MainActivity latest=MainActivity.activeActivity;
                if(latest!=null&&"true".equals(args.getString("dismiss_known_test_crash"))&&latest.appDialog!=null
                        &&"上次异常退出 · 提交崩溃日志".equals(latest.appDialog.spec.title)){
                    java.util.List<CrashReportStore.CrashReport> pending=CrashReportStore.loadUnsubmittedReports(latest.getFilesDir());
                    boolean onlyKnown=!pending.isEmpty();
                    for(CrashReportStore.CrashReport entry:pending)if(!entry.stackTrace.contains("AbstractMethodError")
                            ||!entry.stackTrace.contains("androidx.media3.exoplayer.analytics.AnalyticsListener"))onlyKnown=false;
                    android.widget.Button decline=latest.appDialog.getButton(-2);
                    if(onlyKnown&&decline!=null&&"暂不提交".contentEquals(decline.getText())){
                        decline.performClick();report.put("known_test_crash_prompt_declined_without_upload_or_deletion",true);
                    }
                }
                return latest!=null&&!latest.isDestroyed()&&!latest.isFinishing()&&latest.foreground
                        &&latest.layoutReady&&latest.config!=null&&latest.root!=null
                        &&latest.root.isAttachedToWindow()&&latest.root.getWidth()>0&&latest.root.getHeight()>0
                        &&latest.hasWindowFocus()?latest:null;
            });
            if(current!=null){stable=current==candidate?stable+1:1;candidate=current;if(stable>=5){activity=current;report.put("stable_activity_layout_ready",true);return;}}
            else {candidate=null;stable=0;}
            SystemClock.sleep(400);
        }
        throw new AssertionError("activity_layout_not_stable_before_test");
    }
    <T>T ui(Callable<T> task)throws Exception{
        Object[] value={null};Throwable[] error={null};runOnMainSync(()->{try{value[0]=task.call();}catch(Throwable e){error[0]=e;}});
        if(error[0]!=null)throw new Exception(error[0]);return (T)value[0];
    }
    <T>T source(Callable<T> task)throws Exception{
        RequestScope scope=new RequestScope();Future<T> future=worker.submit(()->scope.call(task));
        try{return future.get(55,TimeUnit.SECONDS);}catch(Exception e){scope.cancel();future.cancel(true);throw e;}
    }
    void check(boolean ok,String name)throws Exception{if(!ok)throw new AssertionError(name);checks++;Bundle b=new Bundle();b.putString("check",name);sendStatus(0,b);}
    void muted()throws Exception{check(((AudioManager)getTargetContext().getSystemService(Context.AUDIO_SERVICE)).isStreamMute(AudioManager.STREAM_MUSIC),"media_muted");}
    String safe(String value){return value==null?"":value.replaceAll("https?://[^\\s]+","[URL]").replaceAll("(?i)(token|cookie|authorization|password)\\s*[:=]\\s*[^\\s,;]+","$1=[REDACTED]");}
    void history()throws Exception{
        List<WatchHistory.Entry> raw=ui(()->activity.watchHistoryRecords());
        List<WatchHistory.Entry> grouped=ui(()->activity.watchHistory());
        JSONArray merges=new JSONArray();int variants=0;
        for(WatchHistory.Entry group:grouped){variants+=group.sourceEntries().size();if(group.sourceEntries().size()>1)merges.put(new JSONObject().put("title",group.title).put("variants",group.sourceEntries().size()));}
        report.put("history_raw_source_records",raw.size()).put("history_display_films",grouped.size()).put("history_merged_groups",merges);
        check(variants==raw.size(),"history_grouping_retains_original_source_records");
        check(grouped.size()<=raw.size(),"history_display_count_valid");
        WatchHistory.Entry a=new WatchHistory.Entry(),b=new WatchHistory.Entry();
        a.site="fixture-a";a.id="1";a.title="synthetic fixture";a.year="2026";a.updated=1;a.position=9000;
        b.site="fixture-b";b.id="2";b.title=a.title;b.year=a.year;b.updated=2;b.position=2000;
        List<WatchHistory.Entry> test=WatchHistory.grouped(Arrays.asList(a,b));
        check(test.size()==1&&test.get(0).position==2000&&test.get(0).sourceEntries().size()==2,"installed_history_grouping_latest_record_in_memory_only");
    }
    void sites()throws Exception{
        JSONArray array=new JSONArray();List<Cms.Site> sites=ui(()->new ArrayList<>(activity.config.sites));
        for(int i=0;i<sites.size();i++){
            Cms.Site s=sites.get(i);String api=s.api==null?"":s.api;
            array.put(new JSONObject().put("index",i).put("name",s.name).put("type",s.type)
                    .put("kind",api.startsWith("catpaw://")?"catpaw":api.startsWith("csp_")?"csp":api.startsWith("http")?"http":"other")
                    .put("fresh_detail",DynamicSourcePolicy.freshDetail(s)));
        }
        report.put("sites",array);
    }
    void routes()throws Exception{
        JSONArray array=new JSONArray();
        for(int index:new int[]{12,42}){
            Cms.Site site=ui(()->activity.config.sites.get(index));
            java.net.URI api=new java.net.URI(site.api);
            JSONObject item=new JSONObject().put("index",index).put("name",site.name)
                    .put("drpy_route","/api/drpy".equals(api.getPath()));
            if("catpaw".equals(api.getScheme())&&api.getHost()!=null&&api.getHost().matches("[a-f0-9]{64}")){
                java.io.File folder=new java.io.File(getTargetContext().getFilesDir(),"catpaw/"+api.getHost());
                java.io.File manifest=new java.io.File(folder,"drpy.json");
                item.put("has_drpy_manifest",manifest.isFile()).put("has_bundle",new java.io.File(folder,"index.cjs").isFile());
                if(manifest.isFile()&&manifest.length()<8*1024*1024){
                    java.io.ByteArrayOutputStream buffer=new java.io.ByteArrayOutputStream();
                    try(java.io.InputStream in=new java.io.FileInputStream(manifest)){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)buffer.write(b,0,n);}
                    JSONObject data=new JSONObject(new String(buffer.toByteArray(),"UTF-8"));
                    String origin=data.optString("origin");
                    if(!origin.isEmpty())item.put("public_origin_host",new java.net.URI(origin).getHost());
                    java.util.regex.Matcher adapter=java.util.regex.Pattern.compile("\\\"adapter\\\"\\s*:\\s*\\\"([a-z0-9-]{1,64})\\\"").matcher(data.optString("rule"));
                    if(adapter.find())item.put("adapter",adapter.group(1));
                }
            }
            array.put(item);
        }
        report.put("route_metadata",array);
        Cms.Site site=ui(()->activity.config.sites.get(12));
        if(!"金牌影视".equals(site.name))return;
        SourceEngine engine=source(()->activity.engine(site));String home=source(engine::home);
        Cms.Listing listing=homeListing(home);
        if(listing.videos.isEmpty()){List<Cms.Category> categories=Cms.categories(home);String category=categories.get(0).id;listing=Cms.listing(source(()->engine.category(category,1)));}
        final String videoId=listing.videos.get(0).id;Cms.Video video=Cms.listing(source(()->engine.detail(videoId))).videos.get(0);
        Cms.Line line=video.lines.get(0);Cms.Episode episode=line.episodes.get(0);
        Cms.Episode media=MediaOptions.episode(site,episode,new JSONObject(source(()->engine.player(line.name,episode.url))));
        java.net.URI address=new java.net.URI(media.url);
        boolean owned="http".equals(address.getScheme())&&"127.0.0.1".equals(address.getHost())
                &&address.getPath().matches("/[a-f0-9]{64}/[a-f0-9]{64}/.+");
        JSONObject diagnostic=new JSONObject().put("source",site.name).put("own_capability_proxy_url",owned)
                .put("header_names",new JSONArray(new ArrayList<>(media.headers.keySet())));
        if(owned){
            for(boolean strip:new boolean[]{false,true}){
                java.net.HttpURLConnection connection=(java.net.HttpURLConnection)new java.net.URL(media.url).openConnection(java.net.Proxy.NO_PROXY);
                try{
                    connection.setConnectTimeout(5000);connection.setReadTimeout(8000);connection.setInstanceFollowRedirects(false);
                    connection.setRequestProperty("Range","bytes=0-511");
                    for(Map.Entry<String,String> header:media.headers.entrySet())if(!strip||!"origin".equalsIgnoreCase(header.getKey()))connection.setRequestProperty(header.getKey(),header.getValue());
                    int code=connection.getResponseCode();java.io.InputStream input=code>=400?connection.getErrorStream():connection.getInputStream();
                    byte[] bytes=new byte[512];int n=input==null?-1:input.read(bytes);if(input!=null)input.close();String prefix=n>0?new String(bytes,0,n,"UTF-8"):"";
                    diagnostic.put(strip?"without_browser_origin":"original_headers",new JSONObject().put("http_status",code)
                            .put("local_guard_forbidden",prefix.contains("\"error\":\"forbidden\""))
                            .put("hls_prefix",prefix.startsWith("#EXTM3U")).put("bytes_read",Math.max(0,n)));
                }catch(Exception error){diagnostic.put(strip?"without_browser_origin":"original_headers",new JSONObject().put("failure",error.getClass().getSimpleName()));}
                finally{connection.disconnect();}
            }
        }
        report.put("origin_guard_diagnostic",diagnostic);
    }
    JSONObject playerState()throws Exception{
        return ui(()->{
            MoviePlayer p=activity.player;JSONObject d=new JSONObject().put("has_player",p!=null).put("prepared",activity.prepared);
            if(p!=null){d.put("position_ms",p.getCurrentPosition()).put("is_playing",p.isPlaying()).put("error",safe(p.getLastError())).put("decoder",p.decoderDiagnostics());
                if(!(p instanceof TvBoxPlayer)){
                    java.lang.reflect.Field status=MoviePlayer.class.getDeclaredField("lastHttpStatus");status.setAccessible(true);d.put("last_http_status",status.getInt(p));
                    java.lang.reflect.Field f=MoviePlayer.class.getDeclaredField("exo");f.setAccessible(true);ExoPlayer exo=(ExoPlayer)f.get(p);
                    d.put("actual_tunneling",exo.isTunnelingEnabled()).put("state",exo.getPlaybackState()).put("play_when_ready",exo.getPlayWhenReady()).put("suppression",exo.getPlaybackSuppressionReason());
                }
            }return d;
        });
    }
    void startPlayback(Cms.Site site,Cms.Video video,Cms.Line line,Cms.Episode episode)throws Exception{
        muted();ui(()->{activity.changeEpisode(site,video,line,episode,0);return null;});
        JSONArray samples=new JSONArray();long end=SystemClock.elapsedRealtime()+40000;Integer first=null;
        while(SystemClock.elapsedRealtime()<end){
            JSONObject state=playerState();samples.put(state);int p=state.optInt("position_ms",0);
            if(state.optBoolean("prepared")&&state.optBoolean("is_playing")){
                if(first==null)first=p;else if(p>first+1800){report.put("startup_samples",samples);return;}
            }
            if(state.optString("error").length()>0)break;
            SystemClock.sleep(750);
        }
        report.put("startup_samples",samples);throw new AssertionError("playback_progress_not_observed");
    }
    void sourceCase()throws Exception{
        int index=Integer.parseInt(args.getString("site_index","-1"));
        Cms.Site site=ui(()->activity.config.sites.get(index));
        report.put("tested_source",site.name).put("tested_type",site.type);
        SourceEngine engine=source(()->activity.engine(site));
        String home=source(engine::home);JSONObject shape=new JSONObject(home);
        report.put("home_has_list",shape.has("list")).put("home_has_categories",shape.has("class"));
        Cms.Listing listing=homeListing(home);
        if(listing.videos.isEmpty())listing=homeListing(source(engine::homeVideos));
        if(listing.videos.isEmpty()){
            List<Cms.Category> categories=Cms.categories(home);check(!categories.isEmpty(),"source_has_categories");
            String category=categories.get(0).id;listing=Cms.listing(source(()->engine.category(category,1)));
        }
        check(!listing.videos.isEmpty(),"source_returns_live_catalogue");
        Cms.Video card=null;for(Cms.Video v:listing.videos)if(!ListingRoute.isRedirect(v.tag,v.action,v.id)&&v.id!=null&&!v.id.isEmpty()){card=v;break;}
        check(card!=null,"catalogue_has_video");final String id=card.id;
        Cms.Listing first=Cms.listing(source(()->engine.detail(id))),second=Cms.listing(source(()->engine.detail(id)));
        check(!first.videos.isEmpty()&&!second.videos.isEmpty(),"fresh_detail_requested_twice");
        Cms.Video video=second.videos.get(0);if(video.id==null||video.id.isEmpty())video.id=id;
        report.put("tested_video",video.title).put("detail_line_count",video.lines.size());
        Cms.Line line=null;for(Cms.Line value:video.lines)if(!value.episodes.isEmpty()){line=value;break;}
        check(line!=null,"detail_has_playable_episode_ids");Cms.Episode episode=line.episodes.get(0);final Cms.Line selected=line;
        JSONObject play=new JSONObject(source(()->engine.player(selected.name,episode.url)));
        Cms.Episode resolved=MediaOptions.episode(site,episode,play);
        JSONArray fields=new JSONArray();java.util.Iterator<String> keys=play.keys();while(keys.hasNext())fields.put(keys.next());
        report.put("player_result_field_names",fields).put("media_header_names",new JSONArray(new ArrayList<>(resolved.headers.keySet())));
        report.put("resolved_url_present",resolved.url!=null&&!resolved.url.isEmpty()).put("resolved_parse",play.optInt("parse",0));
        check(resolved.url!=null&&!resolved.url.isEmpty(),"source_resolves_current_media_address");
        if(!"play".equals(args.getString("mode")))return;
        startPlayback(site,video,line,episode);check(true,"initial_actual_playback_progress");
        JSONObject before=playerState();SystemClock.sleep(12000);JSONObject after=playerState();
        report.put("continuity_before",before).put("continuity_after",after);
        check(after.optInt("position_ms")>before.optInt("position_ms")+7000,"twelve_second_continuity");
        int target=after.optInt("position_ms")+15000;ui(()->{activity.player.seekTo(target);return null;});SystemClock.sleep(5000);
        JSONObject seek=playerState();report.put("after_seek",seek);check(seek.optInt("position_ms")>=target-1000&&seek.optBoolean("is_playing"),"seek_advances_without_permanent_stall");
        ui(()->{activity.leavePlayback();return null;});SystemClock.sleep(750);
        check(ui(()->activity.player==null),"exit_releases_player");
        startPlayback(site,video,line,episode);check(true,"exit_then_reopen_same_video_progress");
        report.put("reopen_state",playerState());
    }
    Cms.Listing homeListing(String raw)throws Exception{
        JSONObject root=new JSONObject(raw);
        if(!root.has("list")&&root.has("class"))return new Cms.Listing();
        return Cms.listing(raw);
    }
    @Override public void onStart(){
        try{
            Context target=getTargetContext();android.content.SharedPreferences prefs=target.getSharedPreferences(Prefs.FILE,0);
            Map<String,?> initial=prefs.getAll();for(String key:protectedKeys)before.put(key,initial.get(key));
            muted();target.startActivity(new Intent(target,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            check(launched.await(20,TimeUnit.SECONDS),"normal_activity_created");
            awaitReadyActivity();
            long end=SystemClock.elapsedRealtime()+15000;while(SystemClock.elapsedRealtime()<end&&ui(()->activity.config==null))SystemClock.sleep(300);
            check(ui(()->activity.config!=null),"existing_subscription_loaded");
            history();
            report.put("saved_tunneling",prefs.getBoolean(Prefs.TUNNELED_PLAYBACK,false)).put("saved_engine",prefs.getInt(Prefs.PLAYER_ENGINE,2));
            if("routes".equals(args.getString("mode")))routes();
            else if("inspect".equals(args.getString("mode","inspect")))sites();else sourceCase();
            muted();report.put("passed",true);
        }catch(Throwable error){try{report.put("passed",false).put("failure_type",error.getClass().getSimpleName()).put("failure",safe(String.valueOf(error.getMessage())));if(activity!=null)report.put("last_player_state",playerState());}catch(Exception ignored){}}
        finally{
            worker.shutdownNow();
            try{
                if(activity!=null)ui(()->{activity.releasePlayer();activity.home();return null;});
                Map<String,?> now=getTargetContext().getSharedPreferences(Prefs.FILE,0).getAll();boolean same=true;
                for(String key:protectedKeys)if(!Objects.equals(before.get(key),now.get(key)))same=false;
                report.put("protected_account_and_playback_settings_unchanged",same).put("checks",checks)
                    .put("saved_settings_edited",false).put("history_deleted",false).put("audible_av_sync_tested",false);
            }catch(Exception ignored){}
            Bundle result=new Bundle();result.putString("result",report.toString());sendStatus(0,result);finish(Activity.RESULT_OK,result);
        }
    }
}
