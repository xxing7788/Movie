package com.pilipala.marcomovie;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
public final class ArtworkFlowChecks {
    static int checks;
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;}
    static void delivered(MainActivity a,int count)throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(a.ui.jobs.size()<count&&System.nanoTime()<deadline)Thread.sleep(5);
    }
    static void owners()throws Exception {
        try(MainActivity a=new MainActivity(1);MainActivity b=new MainActivity(2)){
            a.fetchGate=new CountDownLatch(1);b.fetchGate=new CountDownLatch(1);ImageView first=new ImageView(),second=new ImageView();
            ImageLoader.load(a,"https://fixture.invalid/same",first);check(a.started.await(2,TimeUnit.SECONDS),"first owner request starts");
            ImageLoader.load(b,"https://fixture.invalid/same",second);
            check(b.started.await(2,TimeUnit.SECONDS),"independent activities must own independent poster flights");
            ImageLoader.cancel(a);b.fetchGate.countDown();delivered(b,1);b.ui.drain();
            check(second.bitmap!=null&&second.bitmap.identity==2&&first.bitmap==null,"one owner's cancellation cannot block or paint another owner's poster");
        }
    }
    static void queuedCancel()throws Exception{
        try(MainActivity a=new MainActivity(1)){
            CountDownLatch busy=new CountDownLatch(1),release=new CountDownLatch(1);
            a.artwork.execute(()->{busy.countDown();try{release.await(3,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            check(busy.await(2,TimeUnit.SECONDS),"queue fixture entered");ImageView view=new ImageView();
            ImageLoader.load(a,"https://fixture.invalid/retry",view);a.artworkRequests.get(0).cancel(true);
            ImageLoader.load(a,"https://fixture.invalid/retry",view);release.countDown();delivered(a,1);a.ui.drain();
            check(view.bitmap!=null&&a.fetches.get()==1,"cancelled queued artwork must release its coalescing slot");
        }
    }
    static void sizes()throws Exception{
        try(MainActivity a=new MainActivity(3)){
            ImageView view=new ImageView();ImageLoader.load(a,"https://fixture.invalid/size",view);delivered(a,1);
            view.width=400;ImageLoader.load(a,"https://fixture.invalid/size",view);delivered(a,2);a.ui.drain();
            check(view.applied==1&&view.bitmap!=null&&view.bitmap.sample==400,"late small-size callback cannot overwrite a newer binding");
        }
        try(MainActivity a=new MainActivity(4)){
            a.fetchGate=new CountDownLatch(1);ImageView x=new ImageView(),y=new ImageView();
            ImageLoader.load(a,"https://fixture.invalid/coalesce",x);check(a.started.await(2,TimeUnit.SECONDS),"coalescing fixture entered");
            ImageLoader.load(a,"https://fixture.invalid/coalesce",y);a.fetchGate.countDown();delivered(a,1);a.ui.drain();
            check(a.fetches.get()==1&&x.bitmap!=null&&x.bitmap==y.bitmap,"same owner still fetches once and delivers to both views");
        }
        try(MainActivity a=new MainActivity(5)){
            a.artwork.shutdownNow();ImageLoader.load(a,"https://fixture.invalid/shutdown",new ImageView());
            check(a.artworkFlights.pendingCount()==0,"shutdown rejection does not crash or retain a request slot");
        }
    }
    static void disk()throws Exception{
        try(MainActivity a=new MainActivity(6)){
            Path folder=a.cacheDir.toPath().resolve("posters_v2");Files.createDirectories(folder);List<File> old=new ArrayList<>();
            for(int i=0;i<20;i++){File file=folder.resolve(String.format(Locale.ROOT,"%032x.img",i)).toFile();Files.write(file.toPath(),new byte[200]);file.setLastModified(System.currentTimeMillis()-TimeUnit.DAYS.toMillis(8));old.add(file);}
            Path foreign=folder.resolve("user-config.json");Files.write(foreign,new byte[]{1});ImageLoader.disk(a,"https://fixture.invalid/cache-miss");
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(old.stream().anyMatch(File::exists)&&System.nanoTime()<deadline)Thread.sleep(10);
            check(old.stream().noneMatch(File::exists),"poster disk cache must prune expired owned entries");
            check(Files.exists(foreign),"maintenance never removes a foreign config file");
        }
    }
    static void blankDrawable()throws Exception{
        try(MainActivity a=new MainActivity(7)){
            ImageView view=new ImageView();String url="https://fixture.invalid/cached";
            Bitmap cached=new Bitmap(7,100);a.images.put(ImageDecodePolicy.cacheKey(url,100,150,true,false),cached);
            ImageLoader.poster(a,url,view,false);check(view.bitmap==cached,"actual public poster entry uses existing sized cache");
            ImageLoader.poster(a,"",view,false);
            check(view.bitmap==null,"blank poster source must release the previous displayed bitmap");
            check(!cached.isRecycled()&&a.images.containsValue(cached),"blank binding never recycles a bitmap shared by cache or another view");
            ImageLoader.poster(a,url,view,false);check(view.bitmap==cached&&a.fetches.get()==0,"blank then valid cached retry remains usable without fetching");
        }
    }
    static void blankFlight()throws Exception{
        try(MainActivity a=new MainActivity(8)){
            a.fetchGate=new CountDownLatch(1);ImageView x=new ImageView(),y=new ImageView();String url="https://fixture.invalid/shared";
            ImageLoader.poster(a,url,x,false);check(a.started.await(2,TimeUnit.SECONDS),"actual poster producer entered");
            ImageLoader.poster(a,url,y,false);String key=ImageDecodePolicy.cacheKey(url,100,150,true,false);
            ImageLoader.poster(a,null,x,false);
            check(!a.artworkFlights.isBound(x,key),"blank poster source must revoke the previous view subscription");
            a.fetchGate.countDown();delivered(a,1);a.ui.drain();
            check(x.bitmap==null&&y.bitmap!=null&&a.fetches.get()==1,"unbinding one blank view preserves shared producer delivery for its neighbor");
        }
    }
    static void placeholders()throws Exception{
        try(MainActivity a=new MainActivity(9)){
            ImageView view=new ImageView();Bitmap placeholder=new Bitmap(9,100);view.bitmap=placeholder;view.setTag("local-placeholder");
            ImageLoader.poster(a,"",view,false);check(view.bitmap==placeholder&&a.fetches.get()==0,"fresh local placeholder is not erased by an empty remote address");
            String url="https://fixture.invalid/same";ImageLoader.poster(a,url,view,false);delivered(a,1);a.ui.drain();
            Bitmap shown=view.bitmap;ImageLoader.poster(a,url,view,false);
            check(view.bitmap==shown&&a.fetches.get()==1,"same-address cached refresh preserves the current bitmap");
            ImageLoader.poster(a,"unsupported://missing",view,false);check(view.bitmap==null,"unsupported replacement also clears a previously loader-owned image");
            ImageLoader.poster(a,"  //fixture.invalid/same  ",view,false);check(view.bitmap==shown,"normalization and retry preserve cached image behavior");
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0){if(args[0].equals("--blank-drawable"))blankDrawable();else if(args[0].equals("--blank-flight"))blankFlight();else if(args[0].equals("--baseline-owner"))owners();else if(args[0].equals("--baseline-cancel"))queuedCancel();else disk();return;}
        owners();queuedCancel();sizes();disk();blankDrawable();blankFlight();placeholders();System.out.println("ALL PASS ArtworkFlowChecks: "+checks+"; actual extracted methods, synthetic Android doubles");
    }
}
