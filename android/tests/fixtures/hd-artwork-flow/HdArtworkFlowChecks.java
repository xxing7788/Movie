package com.pilipala.marcomovie;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class HdArtworkFlowChecks {
    static int checks;
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
    static void await(Callable<Boolean> condition)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!condition.call()&&System.nanoTime()<until)Thread.sleep(5);if(!condition.call())throw new AssertionError("timed out");}
    static AssertionError settleFailure(String phase) {
        System.err.println("HD fixture timeout phase="+phase+" active="+HdArtworkFlow.HD_POOL.getActiveCount()
                +" queued="+HdArtworkFlow.HD_POOL.getQueue().size()+" flights="+ArtworkTasks.flights());
        for(Map.Entry<Thread,StackTraceElement[]> entry:Thread.getAllStackTraces().entrySet())
            if(entry.getKey().getName().contains("movie-hd")||entry.getKey()==Thread.currentThread()) {
                System.err.println("THREAD "+entry.getKey().getName()+" "+entry.getKey().getState());
                for(StackTraceElement frame:entry.getValue())System.err.println("  "+frame);
            }
        return new AssertionError("HD fixture quiescence timed out: "+phase);
    }
    static void settle(MainActivity a)throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        for(;;) {
            if(System.nanoTime()>=until)throw settleFailure("deadline");
            CountDownLatch fence=new CountDownLatch(1);
            try {HdArtworkFlow.HD_POOL.execute(fence::countDown);}
            catch(RejectedExecutionException full) {
                if(HdArtworkFlow.HD_POOL.isShutdown())throw full;
                Thread.sleep(1);continue;
            }
            long remaining=until-System.nanoTime();
            if(remaining<=0||!fence.await(remaining,TimeUnit.NANOSECONDS))throw settleFailure("executor-fence");
            // A callback may enqueue another transform. Fence once more after any
            // delivery, rather than trusting a dequeue/active-count snapshot.
            int delivered=a.ui.drain();
            if(delivered==0&&HdArtworkFlow.HD_POOL.getQueue().isEmpty()
                    &&a.artworkJobs.listeners()==0&&a.artworkJobs.pendingUi()==0)return;
        }
    }
    static Cms.Video video(String title){Cms.Video v=new Cms.Video();v.title=title;return v;}
    static void reset(){HdArtworkFlow.sourceOrder.clear();HdArtworkFlow.WIDE_MEM_CACHE.clear();HdArtworkFlow.HERO_FEATHERED_CACHE.clear();HdArtworkFlow.PORTRAIT_HD_MEM_CACHE.clear();HdArtworkFlow.available="W";HdArtworkFlow.heldLabel="";}
    static void baseline(String mode)throws Exception{
        MainActivity a=new MainActivity();HdArtworkFlow flow=new HdArtworkFlow(a);Bitmap first=new Bitmap("old",1280),second=new Bitmap("new",1280);
        HdArtworkFlow.secondEntered=new CountDownLatch(1);HdArtworkFlow.secondRelease=new CountDownLatch(0);
        HdArtworkFlow.hold("old");flow.wide(first);check(HdArtworkFlow.entered.await(2,TimeUnit.SECONDS),"old cached-wide blur started");
        if(mode.equals("--wide")){HdArtworkFlow.secondRelease=new CountDownLatch(1);flow.wide(second);}
        else if(mode.equals("--page"))a.cancelArtwork();
        else a.generation++;
        HdArtworkFlow.release.countDown();
        if(mode.equals("--wide")){check(HdArtworkFlow.secondEntered.await(2,TimeUnit.SECONDS),"new bitmap transform held while old UI delivery is consumed");a.ui.drain();}
        else settle(a);
        if(mode.equals("--wide"))check(flow.backdrop.wideBlurredBitmap==null||flow.backdrop.wideBlurredBitmap.label.equals("soft:new"),"latest cached-wide bitmap must keep its own blur and ambient result");
        else if(mode.equals("--page"))check(flow.backdrop.wideBlurredBitmap==null,"page cancellation must revoke an active cached-wide blur delivery");
        else check(flow.backdrop.wideBlurredBitmap==null,"cached-wide blur must not repaint a new page generation");
        HdArtworkFlow.secondRelease.countDown();settle(a);
        a.artworkJobs.close();
    }
    public static void main(String[] args)throws Exception{
        try{
            if(args.length>0){baseline(args[0]);return;}
            baseline("--wide");baseline("--page");baseline("--generation");
            MainActivity a=new MainActivity();HdArtworkFlow flow=new HdArtworkFlow(a);reset();
            HdArtworkFlow.hold("old");flow.wide(new Bitmap("old",1280));check(HdArtworkFlow.entered.await(2,TimeUnit.SECONDS),"actual cached-wide transform entered");
            Bitmap newest=new Bitmap("new",1280);flow.wide(newest);HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.wideBitmap==newest&&flow.backdrop.wideBlurredBitmap.label.equals("soft:new"),"latest cached-wide bitmap must keep its own blur and ambient result");
            check(flow.backdrop.ambientColor=="new".hashCode(),"ambient callback uses the same latest bitmap");
            flow.backdrop.wideBlurredBitmap=null;HdArtworkFlow.hold("page");flow.wide(new Bitmap("page",1280));HdArtworkFlow.entered.await();a.cancelArtwork();HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.wideBlurredBitmap==null&&a.artworkJobs.listeners()==0,"actual cancelArtwork revokes HD task and pending UI result");
            HdArtworkFlow.hold("generation");flow.wide(new Bitmap("generation",1280));HdArtworkFlow.entered.await();a.generation++;HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.wideBlurredBitmap==null,"cached-wide blur must not repaint a new page generation");
            HdArtworkFlow.hold("portrait-old");flow.soften(new Bitmap("portrait-old",720));HdArtworkFlow.entered.await();Bitmap portrait=new Bitmap("portrait-new",720);flow.soften(portrait);HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.rawBitmap==portrait&&flow.backdrop.bitmap.label.equals("soft:portrait-new"),"actual ordinary portrait blur is latest-only");
            HdArtworkFlow.hold("clear");flow.soften(new Bitmap("clear",720));HdArtworkFlow.entered.await();flow.soften(null);HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.rawBitmap==null&&flow.backdrop.bitmap==null,"clearing ordinary artwork cannot be revived by its late transform");
            reset();flow.currentTitle="retained";HdArtworkFlow.hold("retained");flow.wide(new Bitmap("retained",1280));HdArtworkFlow.entered.await();flow.resolveHdBackdrop("retained","2026","a","d","",false);HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.wideBlurredBitmap!=null&&flow.backdrop.wideBlurredBitmap.label.equals("soft:retained"),"reusing a displayed wide poster after cache eviction preserves its still-running blur");
            HdArtworkFlow.hold("before-title-change");flow.wide(new Bitmap("before-title-change",1280));HdArtworkFlow.entered.await();flow.loadNew("http://synthetic/image","next-title");HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.wideBitmap==null&&flow.backdrop.wideBlurredBitmap==null,"actual load changing title cancels old wide lookup and blur before reuse");
            reset();flow.resolveHdBackdrop("official","2026","a","d","",false);settle(a);
            check(flow.backdrop.wideBitmap.label.equals("W")&&HdArtworkFlow.sourceOrder.equals(Arrays.asList("W/R","download:W-fixture")),"official landscape W/R is still preferred before fallback sources");
            reset();HdArtworkFlow.available="B";flow.loadNew("http://synthetic/b","bilibili");flow.resolveHdBackdrop("bilibili","2026","a","d","",false);settle(a);
            check(flow.backdrop.wideBitmap.label.equals("B")&&HdArtworkFlow.sourceOrder.equals(Arrays.asList("W/R","B","download:B-fixture")),"verified Bilibili horizontal fallback order preserved");
            reset();HdArtworkFlow.available="S";flow.loadNew("http://synthetic/s","still");flow.resolveHdBackdrop("still","2026","a","d","",false);settle(a);
            check(flow.backdrop.wideBitmap.label.equals("S")&&HdArtworkFlow.sourceOrder.equals(Arrays.asList("W/R","B","S","download:S-fixture")),"filtered official still fallback order preserved");
            reset();HdArtworkFlow.available="none";flow.loadNew("http://synthetic/p","portrait-fallback");flow.backdrop.rawBitmap=null;HdArtworkFlow.hold("portrait-fallback");flow.resolveHdBackdrop("portrait-fallback","2026","a","d","",false);HdArtworkFlow.entered.await();Bitmap arrived=new Bitmap("ordinary-arrived",720);flow.soften(arrived);HdArtworkFlow.release.countDown();settle(a);
            check(flow.backdrop.rawBitmap==arrived,"late verified portrait fallback does not replace a valid ordinary poster that just arrived");
            reset();ImageView hero=new ImageView();int[] seq={0};AtomicInteger colors=new AtomicInteger();
            HdArtworkFlow.loadOfficialLandscapeInto(a,video("hero"),hero,seq,1920,640,(c0,c1)->colors.incrementAndGet());settle(a);
            check(hero.bitmap.label.equals("hero:W")&&colors.get()==1,"actual home hero lookup composes and delivers colors normally");
            HdArtworkFlow.loadOfficialLandscapeInto(a,video("hero"),hero,seq,1920,640,(c0,c1)->colors.incrementAndGet());
            check(colors.get()==2&&a.artworkJobs.listeners()==0,"home hero cache hit remains immediate and owns no background callback");
            reset();HdArtworkFlow.hold("slow-hero");HdArtworkFlow.loadOfficialLandscapeInto(a,video("slow-hero"),hero,seq,1920,640,null);HdArtworkFlow.entered.await();Bitmap cached=new Bitmap("cached-new-hero",960);HdArtworkFlow.HERO_FEATHERED_CACHE.put("cached-hero#2026@1920x640",cached);HdArtworkFlow.loadOfficialLandscapeInto(a,video("cached-hero"),hero,seq,1920,640,null);HdArtworkFlow.release.countDown();settle(a);
            check(hero.bitmap==cached,"immediate hero cache hit revokes a preceding lookup for the same view");
            reset();HdArtworkFlow.loadOfficialLandscapeInto(a,video("prewarm"),null,null,0,0,null);settle(a);
            check(HdArtworkFlow.WIDE_MEM_CACHE.size()==1&&HdArtworkFlow.HERO_FEATHERED_CACHE.isEmpty(),"prewarm only fills raw shared cache without retaining a view or composing hero pixels");
            reset();AtomicReference<Bitmap> hd=new AtomicReference<>();HdArtworkFlow.resolveHdPortraitPoster(a,"portrait","2026","a","d","http://p",false,hd::set);settle(a);
            check(hd.get()!=null&&HdArtworkFlow.sourceOrder.equals(Arrays.asList("download:http://p-upgrade")),"portrait direct-upgrade mode does not query third-party sources");
            reset();HdArtworkFlow.hold("slow-portrait");HdArtworkFlow.resolveHdPortraitPoster(a,"slow-portrait","2026","a","d","",true,hd::set);HdArtworkFlow.entered.await();Bitmap cachedPortrait=new Bitmap("cache-portrait",720);HdArtworkFlow.PORTRAIT_HD_MEM_CACHE.put("portrait_v4|cached|2026|hd:",cachedPortrait);HdArtworkFlow.resolveHdPortraitPoster(a,"cached","2026","a","d","",true,hd::set);HdArtworkFlow.release.countDown();settle(a);
            check(hd.get()==cachedPortrait,"portrait cache hit revokes prior same-page portrait work");
            reset();HdArtworkFlow.hold("cancel-page");HdArtworkFlow.loadOfficialLandscapeInto(a,video("cancel-page"),hero,seq,1920,640,null);HdArtworkFlow.entered.await();a.cancelPageRequests();HdArtworkFlow.release.countDown();settle(a);
            check(a.artworkJobs.listeners()==0&&a.artworkJobs.pendingUi()==0,"actual cancelPageRequests also revokes HD producers and queued deliveries");
            check(!portrait.isRecycled()&&!newest.isRecycled(),"shared input bitmap snapshots are never recycled by cancellation");
            CountDownLatch blocker=new CountDownLatch(1),started=new CountDownLatch(1);
            HdArtworkFlow.HD_POOL.execute(()->{started.countDown();for(;;)try{blocker.await();return;}catch(InterruptedException ignored){}});started.await();
            for(int i=0;i<8;i++)HdArtworkFlow.HD_POOL.execute(()->{});
            Bitmap visibleFallback=new Bitmap("visible-while-busy",1280);flow.wide(visibleFallback);
            check(flow.backdrop.wideBitmap==visibleFallback&&flow.backdrop.wideBlurredBitmap==null&&a.artworkJobs.listeners()==0,"HD overload keeps the immediately visible bitmap and releases optional blur ownership");
            blocker.countDown();settle(a);
            a.artworkJobs.close();
            System.out.println("ALL PASS HdArtworkFlowChecks: "+checks+" checks; actual methods, fake public sources/bitmap transforms only");
        }finally{HdArtworkFlow.release.countDown();HdArtworkFlow.secondRelease.countDown();HdArtworkFlow.HD_POOL.shutdownNow();}
    }
}
