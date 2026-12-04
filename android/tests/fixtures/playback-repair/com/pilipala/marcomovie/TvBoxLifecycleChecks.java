package com.pilipala.marcomovie;
import android.os.Handler; import android.content.Context; import tv.danmaku.ijk.media.player.IjkMediaPlayer; import java.util.*;
public final class TvBoxLifecycleChecks {
 static int passed; static void check(boolean ok,String n){if(!ok)throw new AssertionError(n);passed++;}
 public static void main(String[] a)throws Exception {
  TvBoxPlayer player=new TvBoxPlayer(new Context()); IjkMediaPlayer nativePlayer=IjkMediaPlayer.last;
  check(nativePlayer.options.get("start-on-prepared")==0L,"no native autoplay race");
  check(nativePlayer.options.get("enable-accurate-seek")==1L,"accurate seek");
  check(TvBoxPlayer.normalizedError(-10000,-1004)==2001,"IJK network errors trigger transport policy");
  check(TvBoxPlayer.normalizedError(-10000,-110)==2002,"IJK timeout classification");
  check(TvBoxPlayer.normalizedError(-10000,-1010)==4005,"IJK unsupported format classification");
  check(TvBoxPlayer.normalizedError(-10000,-12345)==1000,"unknown IJK errors are not decoder errors");
  List<Long> observed=new ArrayList<>(); player.setOnSeekPositionListener((p,t)->observed.add(t));
  player.seekTo(10000); player.seekTo(20000); player.seekTo(30000);
  check(nativePlayer.seeks.equals(Arrays.asList(10000)),"one seek in flight"); check(observed.isEmpty(),"request is not acknowledgement");
  nativePlayer.position=9500; nativePlayer.seek.call(nativePlayer); Handler.drain();
  check(nativePlayer.seeks.equals(Arrays.asList(10000,30000)),"coalesce to newest seek"); check(observed.isEmpty(),"intermediate seek is not final");
  nativePlayer.position=29800; nativePlayer.seek.call(nativePlayer); Handler.drain();
  check(observed.equals(Arrays.asList(29800L)),"observe actual completed seek position");
  nativePlayer.duration=Long.MAX_VALUE; check(player.getDuration()==Integer.MAX_VALUE,"duration saturates instead of overflowing");
  Throwable[] workerError={null}; Thread worker=new Thread(()->{try{player.start();player.getCurrentPosition();player.pause();}catch(Throwable t){workerError[0]=t;}});
  worker.start(); long deadline=System.nanoTime()+5_000_000_000L; while(worker.isAlive()&&System.nanoTime()<deadline){Handler.drain();Thread.sleep(1);} worker.join(100);
  check(!worker.isAlive()&&workerError[0]==null,"commands and reads marshal to main");
  int[] callbacks={0}; player.setOnErrorListener((p,w,e)->{callbacks[0]++;return true;});
  long t=System.nanoTime(); check(nativePlayer.error.call(nativePlayer,-1,3),"native error handled immediately");
  check(System.nanoTime()-t<100_000_000L,"no one-second main-looper wait"); Handler.drain();
  check(callbacks[0]==1&&!player.getLastError().isEmpty(),"error reaches controller");
  nativePlayer.position=0;
  check(player.getCurrentPosition()==29800,"retain progress after native failure");
  check(player.getDuration()==Integer.MAX_VALUE,"retain duration after native failure");
  nativePlayer.error.call(nativePlayer,-1,3); Handler.drain();check(callbacks[0]==1,"error delivered once");
  player.release(); player.release(); check(nativePlayer.releaseCount==1,"release idempotent");
  TvBoxPlayer fresh=new TvBoxPlayer(new Context()); IjkMediaPlayer next=IjkMediaPlayer.last; int[] prepared={0}; fresh.setOnPreparedListener(p->prepared[0]++);
  next.prepared.call(next); fresh.release(); Handler.drain(); check(prepared[0]==0,"discard callbacks queued before exit");
  check(next.prepared==null&&next.error==null&&next.seek==null,"detach native listeners on release");
  System.out.println("PASS TvBoxLifecycleChecks ("+passed+" checks)");
 }
}