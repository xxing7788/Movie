package com.pilipala.marcomovie;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
public final class MetadataFlowChecks {
    static int checks;
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    static Cms.Video video(String title){Cms.Video v=new Cms.Video();v.title=title;return v;}
    static void reset(){MetadataFlow.lookupEntered=new CountDownLatch(1);MetadataFlow.lookupRelease=new CountDownLatch(1);MetadataFlow.firstUiPosted=new CountDownLatch(1);MetadataFlow.legacyJoin=false;MetadataFlow.immediateRt=-1;MetadataFlow.lookups.set(0);MetadataFlow.MEDIA_RATINGS_CACHE.clear();MetadataFlow.SUBJECT_DETAILS_CACHE.clear();}
    static void idle()throws Exception {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while((MetadataFlow.RATING_POOL.getActiveCount()!=0||!MetadataFlow.RATING_POOL.getQueue().isEmpty())&&System.nanoTime()<end)Thread.sleep(2);}
    static void release(){MetadataFlow.lookupRelease.countDown();}
    static void ownerControl()throws Exception {
        reset();MainActivity a=new MainActivity();MetadataFlow.resolveMediaRatings(a,video("owner"),v->{});check(MetadataFlow.lookupEntered.await(2,TimeUnit.SECONDS),"actual ratings producer entered synthetic lookup");
        a.cancelArtwork();a.generation++;
        check(MetadataFlow.flights()==0&&MetadataFlow.ratingListeners()==0&&a.metadataUi.listeners()==0,"page cancellation must detach actual metadata waiters and in-flight key");release();idle();
        check(MetadataFlow.MEDIA_RATINGS_CACHE.isEmpty(),"actual canceled producer cannot cache an empty/late result");
    }
    static void rejectControl()throws Exception {
        reset();CountDownLatch entered=new CountDownLatch(1),unblock=new CountDownLatch(1);Future<?> active=MetadataFlow.RATING_POOL.submit(()->{entered.countDown();try{unblock.await();}catch(InterruptedException ignored){}});entered.await();
        Future<?> queued=MetadataFlow.RATING_POOL.submit(()->{});MainActivity a=new MainActivity();
        try {
            try{MetadataFlow.resolveMediaRatings(a,video("reject"),v->{});}catch(RejectedExecutionException oldAdmission){}
            a.ui.drain();check(MetadataFlow.flights()==0&&a.metadataUi.listeners()==0,"rejected metadata must release its in-flight key and UI callback");
        }finally{queued.cancel(true);unblock.countDown();active.get(2,TimeUnit.SECONDS);a.metadataUi.close();}
    }
    static void joinControl()throws Exception {
        reset();MetadataFlow.immediateRt=90;MainActivity a=new MainActivity(),b=new MainActivity();AtomicInteger first=new AtomicInteger(),second=new AtomicInteger();
        MetadataFlow.resolveMediaRatings(a,video("join"),v->{if(v.douban>=2)first.incrementAndGet();});MetadataFlow.lookupEntered.await(2,TimeUnit.SECONDS);
        MetadataFlow.legacyJoin=true;MetadataFlow.resolveMediaRatings(b,video("join"),v->{if(v.douban>=2)second.incrementAndGet();});release();idle();a.ui.drain();b.ui.drain();
        check(first.get()==1&&second.get()==1,"joining metadata listener must not be stranded when producer completes");
    }
    public static void main(String[] args)throws Exception {
        try {
            if(args.length>0){if(args[0].equals("--baseline-owner"))ownerControl();else if(args[0].equals("--baseline-reject"))rejectControl();else joinControl();return;}
            ownerControl();rejectControl();reset();MainActivity a=new MainActivity(),b=new MainActivity();List<String> first=new ArrayList<>(),second=new ArrayList<>();
            MetadataFlow.resolveMediaRatings(a,video("shared"),v->first.add(v.douban+":"+v.rtPercent));MetadataFlow.lookupEntered.await(2,TimeUnit.SECONDS);
            MetadataFlow.resolveMediaRatings(b,video("shared"),v->second.add(v.douban+":"+v.rtPercent));
            check(MetadataFlow.lookups.get()==1&&MetadataFlow.ratingListeners()==2,"actual ratings function coalesces public lookup but retains both live callbacks");release();idle();a.ui.drain();b.ui.drain();
            check(first.equals(Arrays.asList("8.4:-1","8.4:91"))&&first.equals(second),"actual partial Douban then terminal RT values arrive for both live views");
            check(a.metadataUi.listeners()==0&&b.metadataUi.listeners()==0&&MetadataFlow.flights()==0,"actual terminal producer releases registry and page ownership");
            int before=MetadataFlow.lookups.get();MainActivity cached=new MainActivity();AtomicInteger hit=new AtomicInteger();MetadataFlow.resolveMediaRatings(cached,video("shared"),v->{if(v.douban==8.4&&v.rtPercent==91)hit.incrementAndGet();});
            check(hit.get()==1&&MetadataFlow.lookups.get()==before,"existing ten-minute ratings cache still delivers immediately without another lookup");
            reset();MainActivity gone=new MainActivity(),live=new MainActivity();AtomicInteger removed=new AtomicInteger(),kept=new AtomicInteger();
            MetadataFlow.resolveMediaRatings(gone,video("two-owners"),v->removed.incrementAndGet());MetadataFlow.lookupEntered.await(2,TimeUnit.SECONDS);MetadataFlow.resolveMediaRatings(live,video("two-owners"),v->kept.incrementAndGet());
            gone.cancelPageRequests();gone.generation++;release();idle();gone.ui.drain();live.ui.drain();
            check(removed.get()==0&&kept.get()==2,"actual page-request cancel removes only the leaving Activity's metadata subscriber");
            reset();release();MainActivity subject=new MainActivity();AtomicInteger details=new AtomicInteger();MetadataFlow.resolveSubjectDetails(subject,video("subject"),v->{if(v.year.equals("2026")&&v.episodesCount==12&&v.doubanScore==8.4)details.incrementAndGet();});idle();subject.ui.drain();
            check(details.get()==1&&MetadataFlow.SUBJECT_DETAILS_CACHE.size()==1&&subject.metadataUi.listeners()==0,"actual subject-details path preserves parsed fields/cache and terminal callback cleanup");
            System.out.println("ALL PASS MetadataFlowChecks: "+checks+" checks; actual producer/control methods, stubbed public lookups only");
        }finally{release();MetadataFlow.RATING_POOL.shutdownNow();MetadataFlow.RATING_POOL.awaitTermination(3,TimeUnit.SECONDS);}
    }
}
