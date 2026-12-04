package com.pilipala.marcomovie;

/** Deterministic execution of the real synchronization method; no device, provider or stored preferences. */
public final class DanmuPlaybackSyncChecks {
    static int checks;
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    public static void main(String[] args){
        PlaybackControls c=new PlaybackControls();c.syncDanmuPlaybackState();
        check(c.danmaku.animationScheduled,"initial real playback schedules danmu rendering");
        // A 200ms buffer occurs entirely between two one-second controller ticks.
        // The View's draw sees false and stops its own frame chain, but the controller misses the edge.
        c.a.player.playing=false;c.danmaku.draw(c.a.player.isPlaying());c.a.player.playing=true;
        check(!c.danmaku.animationScheduled,"buffer stops the view animation chain between controller ticks");
        c.syncDanmuPlaybackState();
        check(c.danmaku.animationScheduled,"short_buffer_missed_by_tick_must_wake_danmu_rendering");
        int count=c.danmaku.invalidations;c.syncDanmuPlaybackState();
        check(c.danmaku.invalidations==count+1,"steady actual playback supplies a cheap periodic recovery kick");
        c.a.player.playing=false;c.syncDanmuPlaybackState();
        check(!c.lastDanmuPlaying&&!c.danmuSegmentCache.playing,"buffer state follows actual player, not still-true user play intent");
        c.danmaku.draw(false);count=c.danmaku.invalidations;
        for(int i=0;i<20;i++)c.syncDanmuPlaybackState();
        check(c.danmaku.invalidations==count&&!c.danmaku.animationScheduled,"buffered or paused playback does not create a redraw loop");
        c.a.playing=false;c.a.player.playing=true;c.syncDanmuPlaybackState();
        check(c.lastDanmuPlaying&&c.danmaku.animationScheduled,"actual resumed playback wakes overlay even before intent bookkeeping catches up");
        check(c.danmuSegmentCache.playing,"segment cache and overlay agree on actual resume state");
        c.a.player.playing=false;c.syncDanmuPlaybackState();c.danmaku.draw(false);c.a.player.playing=true;c.syncDanmuPlaybackState();
        check(c.danmaku.animationScheduled,"pause-to-play transition restarts the animation chain");
        c=new PlaybackControls();c.a.player.playing=false;c.syncDanmuPlaybackState();
        check(!c.lastDanmuPlaying,"initial buffering does not masquerade as actual playback");
        c.danmaku.draw(false);c.a.player.playing=true;c.syncDanmuPlaybackState();
        check(c.danmaku.animationScheduled,"initial buffer completion schedules the first moving frame");
        c.danmaku.enabled=false;count=c.danmaku.invalidations;c.syncDanmuPlaybackState();
        check(c.danmaku.invalidations==count,"disabled danmu does not request recovery frames");
        c.danmaku.enabled=true;c.syncDanmuPlaybackState();check(c.danmaku.invalidations>count,"re-enabled danmu can recover while native playback state remains true");
        c.a.tv=true;c.a.seekGesture.active=true;c.syncDanmuPlaybackState();check(c.seeksStarted==1,"TV seek initiation is still delivered");
        c.a.seekGesture.active=false;c.syncDanmuPlaybackState();check(c.seeksSettled==1,"TV seek completion is still delivered");
        c.a.player.speed=2;c.syncDanmuPlaybackState();check(c.lastDanmuSpeed==2&&c.speedChanges==1,"speed changes still update the overlay clock");
        c.a.prepared=false;c.syncDanmuPlaybackState();check(!c.lastDanmuPlaying,"unprepared player cannot drive danmu as playing");
        c.a.player=null;count=c.danmaku.invalidations;c.syncDanmuPlaybackState();check(c.danmaku.invalidations==count,"released player does not schedule a perpetual redraw");
        c.danmaku.closed=true;int reconciles=c.reconciles;c.syncDanmuPlaybackState();check(c.reconciles==reconciles,"closed overlay receives no new synchronization work");
        System.out.println("ALL PASS DanmuPlaybackSyncChecks: "+checks+"; real method with synthetic clocks/player/view");
    }
}
