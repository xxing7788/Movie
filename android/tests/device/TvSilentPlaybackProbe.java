package com.pilipala.marcomovie;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.AudioManager;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.FrameLayout;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

/** Same-signed temporary device test; local synthetic media only, no preference edits. */
public final class TvSilentPlaybackProbe extends Instrumentation {
    MainActivity activity;
    Bundle arguments;
    boolean productionSurfaceView;
    MoviePlayer player;
    TextureView texture;
    Surface surface;
    File fixture;
    final CountDownLatch launched=new CountDownLatch(1), surfaceReady=new CountDownLatch(1);
    final JSONObject result=new JSONObject();
    final JSONArray cases=new JSONArray();
    volatile int playerError;
    int checks;
    @Override public void onCreate(Bundle args){super.onCreate(args);arguments=args;productionSurfaceView="media3".equals(args.getString("engine"));start();}
    @Override public void callActivityOnCreate(Activity a,Bundle state){super.callActivityOnCreate(a,state);if(a instanceof MainActivity){activity=(MainActivity)a;launched.countDown();}}
    <T> T ui(Callable<T> work)throws Exception {
        Object[] value={null};Throwable[] error={null};
        runOnMainSync(()->{try{value[0]=work.call();}catch(Throwable t){error[0]=t;}});
        if(error[0]!=null)throw new Exception(error[0]);return (T)value[0];
    }
    void check(boolean ok,String name)throws Exception {if(!ok)throw new AssertionError(name);checks++;Bundle b=new Bundle();b.putString("check",name);sendStatus(0,b);}
    void muted()throws Exception {
        AudioManager audio=(AudioManager)getTargetContext().getSystemService(Context.AUDIO_SERVICE);
        check(audio!=null&&audio.isStreamMute(AudioManager.STREAM_MUSIC),"media_stream_muted");
    }
    void open(boolean ijk)throws Exception {
        playerError=0;
        CountDownLatch ready=new CountDownLatch(1);
        ui(()->{
            player=ijk?MoviePlayer.createIjk(activity):new MoviePlayer(activity);
            if(!ijk&&Boolean.parseBoolean(arguments.getString("no_tunnel","false"))){
                java.lang.reflect.Field field=MoviePlayer.class.getDeclaredField("exo");field.setAccessible(true);ExoPlayer exo=(ExoPlayer)field.get(player);
                DefaultTrackSelector selector=(DefaultTrackSelector)exo.getTrackSelector();selector.setParameters(selector.getParameters().buildUpon().setTunnelingEnabled(false));
            }
            player.configureDefaultAudio();player.setSurface(surface);
            player.setDataSource(activity,Uri.fromFile(fixture),Collections.emptyMap());
            player.setOnPreparedListener(p->{p.start();ready.countDown();});
            player.setOnErrorListener((p,w,e)->{playerError=w;ready.countDown();return true;});
            player.prepareAsync();return null;
        });
        check(ready.await(25,TimeUnit.SECONDS)&&playerError==0,"prepared_"+(ijk?"ijk":"media3"));
    }
    void release()throws Exception {if(player!=null){MoviePlayer old=player;player=null;ui(()->{old.release();return null;});}}
    int position(){return player.getCurrentPosition();}
    JSONObject diagnostics()throws Exception {
        return ui(()->{
            JSONObject d=player.decoderDiagnostics();
            if(player instanceof TvBoxPlayer){
                java.lang.reflect.Field f=TvBoxPlayer.class.getDeclaredField("ijk");f.setAccessible(true);IjkMediaPlayer nativePlayer=(IjkMediaPlayer)f.get(player);
                d.put("video_output_fps",nativePlayer.getVideoOutputFramesPerSecond()).put("video_decode_fps",nativePlayer.getVideoDecodeFramesPerSecond())
                    .put("audio_cached_ms",nativePlayer.getAudioCachedDuration()).put("video_cached_ms",nativePlayer.getVideoCachedDuration());
            }
            if(!(player instanceof TvBoxPlayer)){
                java.lang.reflect.Field ef=MoviePlayer.class.getDeclaredField("exo");ef.setAccessible(true);ExoPlayer exo=(ExoPlayer)ef.get(player);
                d.put("playback_state",exo.getPlaybackState()).put("play_when_ready",exo.getPlayWhenReady()).put("suppression",exo.getPlaybackSuppressionReason()).put("loading",exo.isLoading()).put("buffered_ms",exo.getBufferedPosition()).put("effective_tunneling",((DefaultTrackSelector)exo.getTrackSelector()).getParameters().tunnelingEnabled);
            }
            d.put("audio_session",player.getAudioSessionId()).put("position_ms",player.getCurrentPosition());return d;
        });
    }
    int frameColors()throws Exception {
        if(productionSurfaceView)return diagnostics().optInt("video_rendered",0);
        return ui(()->{Bitmap frame=texture.getBitmap(320,180);if(frame==null)return 0;Set<Integer> colors=new HashSet<>();int[] pixels=new int[320*180];frame.getPixels(pixels,0,320,0,0,320,180);for(int i=0;i<pixels.length;i+=23)colors.add(pixels[i]);frame.recycle();return colors.size();});
    }
    long frameFingerprint()throws Exception {
        if(productionSurfaceView)return diagnostics().optLong("video_rendered",0);
        return ui(()->{Bitmap frame=texture.getBitmap(160,90);if(frame==null)return -1L;int[] pixels=new int[160*90];frame.getPixels(pixels,0,160,0,0,160,90);long hash=1125899906842597L;for(int i=0;i<pixels.length;i+=13)hash=31*hash+pixels[i];frame.recycle();return hash;});
    }
    void seekTo(int target)throws Exception {
        player.seekTo(target);
        long end=SystemClock.elapsedRealtime()+10000;
        while(SystemClock.elapsedRealtime()<end){int p=position();if(p>=target-1000&&p<=target+3500)return;SystemClock.sleep(100);}
        throw new AssertionError("seek_target_"+target+"_actual_"+position());
    }
    void runEngine(boolean ijk)throws Exception {
        JSONObject item=new JSONObject().put("engine",ijk?"tvbox-ijk":"media3");cases.put(item);muted();open(ijk);
        int start=position();JSONArray startup=new JSONArray();item.put("startup_samples_ms",startup);long startupEnd=SystemClock.elapsedRealtime()+12000;while(SystemClock.elapsedRealtime()<startupEnd){int value=position();startup.put(value);if(value>start+3000)break;SystemClock.sleep(400);}int end=position();
        check(end>start+2500,"initial_progress_"+(ijk?"ijk":"media3"));
        int colors=frameColors();item.put(productionSurfaceView?"initial_rendered_video_buffers":"frame_colors",colors);check(colors>(productionSurfaceView?0:20),"actual_decoded_video_frame_"+(ijk?"ijk":"media3"));
        player.pause();SystemClock.sleep(250);int paused=position();SystemClock.sleep(600);check(Math.abs(position()-paused)<200,"pause_stable");
        seekTo(35000);item.put("paused_seek_ms",position());check(!player.isPlaying(),"paused_seek_does_not_autoplay");
        player.start();JSONArray resumeSamples=new JSONArray();item.put("resume_samples_ms",resumeSamples);
        long resumeLimit=SystemClock.elapsedRealtime()+10000;
        while(SystemClock.elapsedRealtime()<resumeLimit){int p=position();resumeSamples.put(p);if(p>36000)break;SystemClock.sleep(400);}
        item.put("playing_after_seek",player.isPlaying());check(position()>36000&&playerError==0,"seek_resumes_within_10s");
        player.seekTo(60000);player.seekTo(10000);player.seekTo(20000);
        long limit=SystemClock.elapsedRealtime()+10000;while(SystemClock.elapsedRealtime()<limit&&(position()<19000||position()>27000))SystemClock.sleep(100);
        check(position()>=19000&&position()<27000,"rapid_seek_uses_latest_target");
        item.put("after_seek_ms",position());item.put("diagnostics",diagnostics());
        JSONArray continuity=new JSONArray();item.put("continuity_ms",continuity);
        int last=position();long lastFrame=frameFingerprint();int samples=ijk?6:2;
        for(int i=0;i<samples;i++){SystemClock.sleep(15000);int current=position();continuity.put(current);muted();check(current>last+9000&&playerError==0,"continuous_progress_"+i);long frame=frameFingerprint();check(frame!=-1L&&frame!=lastFrame,"continuous_video_frames_"+i);lastFrame=frame;last=current;}
        item.put("final_diagnostics",diagnostics());release();
        JSONArray reopen=new JSONArray();item.put("reopen_positions_ms",reopen);
        for(int n=0;n<(ijk?5:2);n++){muted();open(ijk);SystemClock.sleep(2200);int current=position();reopen.put(current);check(current>1000&&playerError==0,"release_and_reopen_"+n);release();}
        item.put("passed",true);
    }
    @Override public void onStart(){
        if("true".equals(arguments.getString("inspect"))){
            JSONObject state=new JSONObject();
            try{
                Context target=getTargetContext();android.content.SharedPreferences prefs=target.getSharedPreferences(Prefs.FILE,0);
                File owned=new File(target.getCacheDir(),"mm-silent-v2-synthetic.mp4");boolean removed=!owned.exists()||owned.delete();
                state.put("tunneled_saved",prefs.getBoolean(Prefs.TUNNELED_PLAYBACK,false)).put("engine_saved",prefs.getInt(Prefs.PLAYER_ENGINE,2))
                    .put("video_output_saved",prefs.getInt(Prefs.VIDEO_OUTPUT,0)).put("decoder_saved",prefs.getInt(Prefs.DECODER_MODE,0))
                    .put("fixture_removed",removed).put("package_uid",target.getApplicationInfo().uid)
                    .put("media_muted",((AudioManager)target.getSystemService(Context.AUDIO_SERVICE)).isStreamMute(AudioManager.STREAM_MUSIC)).put("preferences_edited",false);
            }catch(Throwable t){try{state.put("inspection_error",t.getClass().getSimpleName());}catch(Exception ignored){}}
            Bundle report=new Bundle();report.putString("state",state.toString());sendStatus(0,report);finish(Activity.RESULT_OK,report);return;
        }
        try{
            Context target=getTargetContext();muted();target.startActivity(new Intent(target,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            check(launched.await(20,TimeUnit.SECONDS),"activity_launched");
            fixture=new File(target.getCacheDir(),"mm-silent-v2-synthetic.mp4");
            try(InputStream in=getContext().getAssets().open("synthetic-180s.mp4");OutputStream out=new FileOutputStream(fixture)){byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
            ui(()->{activity.releasePlayer();FrameLayout root=new FrameLayout(activity);if(productionSurfaceView){SurfaceView output=new SurfaceView(activity);root.addView(output,new FrameLayout.LayoutParams(-1,-1));output.getHolder().addCallback(new SurfaceHolder.Callback(){public void surfaceCreated(SurfaceHolder holder){surface=holder.getSurface();surfaceReady.countDown();}public void surfaceChanged(SurfaceHolder holder,int f,int w,int h){}public void surfaceDestroyed(SurfaceHolder holder){}});}else{texture=new TextureView(activity);root.addView(texture,new FrameLayout.LayoutParams(-1,-1));texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener(){public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){surface=new Surface(t);surfaceReady.countDown();}public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){}public boolean onSurfaceTextureDestroyed(SurfaceTexture t){return true;}public void onSurfaceTextureUpdated(SurfaceTexture t){}});}activity.setContentView(root);activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);return null;});
            check(surfaceReady.await(15,TimeUnit.SECONDS),"surface_ready");result.put("cases",cases).put("surface",productionSurfaceView?"SurfaceView":"TextureView").put("no_tunnel_override",Boolean.parseBoolean(arguments.getString("no_tunnel","false")));
            result.put("configured_engine",activity.prefs.getInt(Prefs.PLAYER_ENGINE,2)).put("configured_video_output",activity.prefs.getInt(Prefs.VIDEO_OUTPUT,0)).put("configured_decoder",activity.prefs.getInt(Prefs.DECODER_MODE,0)).put("configured_tunneling",activity.prefs.getBoolean(Prefs.TUNNELED_PLAYBACK,false));
            if(!productionSurfaceView)runEngine(true);runEngine(false);muted();result.put("passed",true);
        }catch(Throwable failure){try{if(player!=null)result.put("failure_diagnostics",diagnostics());result.put("passed",false).put("failure_type",failure.getClass().getSimpleName()).put("failure",String.valueOf(failure.getMessage()));}catch(Exception ignored){}}
        finally{
            try{release();if(surface!=null&&!productionSurfaceView)surface.release();if(fixture!=null)fixture.delete();if(activity!=null)ui(()->{activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);activity.home();return null;});result.put("checks",checks).put("synthetic_local_media_only",true).put("preferences_edited",false).put("audio_sync_audible_verification",false);}catch(Throwable ignored){}
            Bundle report=new Bundle();report.putString("result",result.toString());sendStatus(0,report);finish(Activity.RESULT_OK,report);
        }
    }
}
