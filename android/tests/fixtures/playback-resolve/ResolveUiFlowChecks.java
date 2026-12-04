package com.pilipala.marcomovie;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
public final class ResolveUiFlowChecks {
    static int checks;
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    public static void main(String[] args)throws Exception {
        MainActivity a=new MainActivity();ResolveUiFlow.showPlaybackLoading(a);
        check(a.ui.delayed.size()==1&&a.ui.delay==60000L,"actual playback resolution keeps the existing sixty-second UI deadline");
        Runnable old=a.ui.delayed.get(0);ResolveUiFlow.clearPlaybackLoading(a);
        check(a.ui.delayed.isEmpty(),"cleared playback loading must release its delayed view/Activity callback immediately");
        if(args.length>0)return;
        check(a.playbackLoading==null&&a.playbackLoadingTimeout==null&&a.playbackLoadingFocus==null&&a.root.children.isEmpty(),"actual clear drops overlay, focus and timer ownership");
        check(a.focus.focuses==1,"clearing loading preserves original focus restoration");
        ResolveUiFlow.showPlaybackLoading(a);PlaybackLoading replacement=a.playbackLoading;Runnable current=a.ui.delayed.get(0);
        old.run();check(a.playbackLoading==replacement&&a.ui.delayed.size()==1&&a.cancels==0,"stale timeout cannot clear or cancel a replacement playback request");
        current.run();check(a.playbackLoading==null&&a.ui.delayed.isEmpty()&&a.cancels==1&&a.webStops==1&&!a.playerChrome.loading&&a.toasts==1,
                "actual deadline releases loading, cancels scoped requests and preserves timeout feedback");
        for(int i=0;i<500;i++){ResolveUiFlow.showPlaybackLoading(a);ResolveUiFlow.clearPlaybackLoading(a);}
        check(a.ui.delayed.isEmpty()&&a.root.children.isEmpty(),"repeated successful/aborted resolutions retain no sixty-second timer backlog");
        CountDownLatch active=new CountDownLatch(1),release=new CountDownLatch(1);
        ThreadPoolExecutor pool=new PlaybackResolveScheduler(1,1,30,TimeUnit.SECONDS);ResolveUiFlow.PLAYER_RESOLVE=pool;
        Future<?> busy=RequestScope.submit(pool,()->{active.countDown();try{release.await();}catch(InterruptedException ignored){}});
        check(active.await(3,TimeUnit.SECONDS),"saturation worker entered");
        Future<?> queued=RequestScope.submit(pool,()->{});
        try {
            MainActivity overloaded=new MainActivity();overloaded.changingMiniEpisode=true;ResolveUiFlow.showPlaybackLoading(overloaded);
            AtomicInteger bodies=new AtomicInteger();ResolveUiFlow.submitPlayerResolve(overloaded,overloaded.generation,overloaded.playbackResolveSerial,bodies::incrementAndGet);
            check(overloaded.errors==1&&overloaded.lastError.contains("繁忙")&&bodies.get()==0,"actual admission adapter reports retryable overload without executing work on UI");
            check(overloaded.playbackLoading==null&&overloaded.ui.delayed.isEmpty()&&!overloaded.changingMiniEpisode&&overloaded.pageRequests.isEmpty(),
                    "rejected admission immediately clears loading and leaves no orphan page future");
            MainActivity newer=new MainActivity();ResolveUiFlow.showPlaybackLoading(newer);PlaybackLoading keep=newer.playbackLoading;
            ResolveUiFlow.submitPlayerResolve(newer,newer.generation-1,newer.playbackResolveSerial,()->{});
            check(newer.errors==0&&newer.playbackLoading==keep&&newer.ui.delayed.size()==1,"stale generation overload cannot disturb current loading UI");
            ResolveUiFlow.submitPlayerResolve(newer,newer.generation,newer.playbackResolveSerial-1,()->{});
            check(newer.errors==0&&newer.playbackLoading==keep,"stale serial overload cannot disturb a newer resolution");
            queued.cancel(true);MainActivity accepted=new MainActivity();ResolveUiFlow.showPlaybackLoading(accepted);
            accepted.pageRequests.add(CompletableFuture.completedFuture(null));
            ResolveUiFlow.submitPlayerResolve(accepted,accepted.generation,accepted.playbackResolveSerial,bodies::incrementAndGet);
            check(accepted.pageRequests.size()==1&&accepted.errors==0&&pool.getQueue().size()==1,"canceled queue slot immediately admits replacement through actual adapter");
            accepted.cancelPageRequests();check(pool.getQueue().isEmpty()&&bodies.get()==0,"existing page cancellation reaches bounded queued resolver");
            MainActivity dead=new MainActivity();ResolveUiFlow.showPlaybackLoading(dead);dead.destroyed=true;
            ResolveUiFlow.submitPlayerResolve(dead,dead.generation,dead.playbackResolveSerial,bodies::incrementAndGet);
            check(dead.pageRequests.isEmpty()&&pool.getQueue().isEmpty(),"destroyed host cannot admit a new resolver even when capacity is available");
            MainActivity absent=new MainActivity();ResolveUiFlow.submitPlayerResolve(absent,absent.generation,absent.playbackResolveSerial,bodies::incrementAndGet);
            check(absent.pageRequests.isEmpty()&&pool.getQueue().isEmpty(),"cleared loading session cannot silently start an unowned resolver");
            ResolveUiFlow.clearPlaybackLoading(dead);
            ResolveUiFlow.clearPlaybackLoading(newer);ResolveUiFlow.clearPlaybackLoading(accepted);
        }finally{queued.cancel(true);busy.cancel(true);release.countDown();pool.shutdownNow();pool.awaitTermination(3,TimeUnit.SECONDS);}
        System.out.println("ALL PASS ResolveUiFlowChecks: "+checks+" checks; extracted actual methods, no Android rendering/TV");
    }
}
