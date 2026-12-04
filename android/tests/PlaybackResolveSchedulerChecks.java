package com.pilipala.marcomovie;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounded admission, immediate queue reclamation and logical cancellation.
 * Synthetic Java delegates may ignore interrupt; this never claims to stop JNI. */
public final class PlaybackResolveSchedulerChecks {
    static int checks;
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
    static void await(CountDownLatch latch)throws Exception {check(latch.await(3,TimeUnit.SECONDS),"resolver synchronization gate completes");}
    static void ignoreInterrupt(CountDownLatch latch) {
        boolean interrupted=false;
        for(;;)try{latch.await();break;}catch(InterruptedException error){interrupted=true;}
        if(interrupted)Thread.currentThread().interrupt();
    }
    static final class Connection extends HttpURLConnection {
        final CountDownLatch closed;
        Connection(CountDownLatch closed)throws Exception {super(new URL("http://127.0.0.1/synthetic-no-socket"));this.closed=closed;}
        public void disconnect(){closed.countDown();}public boolean usingProxy(){return false;}public void connect()throws IOException{}
    }
    static void queueControl()throws Exception {
        PlaybackResolveScheduler pool=new PlaybackResolveScheduler(1,2,30,TimeUnit.SECONDS);
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        Future<?> running=null,queued=null;
        try {
            running=RequestScope.submit(pool,()->{entered.countDown();ignoreInterrupt(release);});await(entered);
            queued=RequestScope.submit(pool,()->{throw new AssertionError("cancelled task body must not start");});
            check(pool.getQueue().size()==1,"queued resolver occupies one bounded slot");queued.cancel(true);
            check(pool.getQueue().isEmpty(),"cancelled resolver task must immediately reclaim its queue slot");
        }finally{if(queued!=null)queued.cancel(true);if(running!=null)running.cancel(true);release.countDown();pool.shutdownNow();pool.awaitTermination(3,TimeUnit.SECONDS);}
    }
    public static void main(String[] args)throws Exception {
        if(args.length>0){queueControl();return;}
        queueControl();
        PlaybackResolveScheduler pool=new PlaybackResolveScheduler();
        CountDownLatch entered=new CountDownLatch(4),closed=new CountDownLatch(4),cancelled=new CountDownLatch(4);
        CountDownLatch[] release=new CountDownLatch[4];for(int i=0;i<4;i++)release[i]=new CountDownLatch(1);
        AtomicInteger completed=new AtomicInteger(),queuedBodies=new AtomicInteger(),wrongThread=new AtomicInteger();
        List<Future<?>> tasks=new ArrayList<>();Thread caller=Thread.currentThread();
        try {
            check(pool.getCorePoolSize()==4&&pool.getMaximumPoolSize()==4&&pool.getQueue().remainingCapacity()==8,
                    "production process lane is four workers plus eight queued tasks");
            check(pool.allowsCoreThreadTimeOut()&&pool.getKeepAliveTime(TimeUnit.SECONDS)==30,"production idle resolver workers retire after thirty seconds");
            for(int i=0;i<4;i++){final int index=i;tasks.add(RequestScope.submit(pool,()->{
                try {RequestScope.attach(new Connection(closed));}catch(Exception error){throw new RuntimeException(error);}
                RequestScope.onCancel(cancelled::countDown);entered.countDown();ignoreInterrupt(release[index]);
            },completed::incrementAndGet));}
            await(entered);
            for(int i=0;i<8;i++)tasks.add(RequestScope.submit(pool,()->{queuedBodies.incrementAndGet();if(Thread.currentThread()==caller)wrongThread.incrementAndGet();},completed::incrementAndGet));
            check(pool.getQueue().size()==8&&pool.getLargestPoolSize()==4,"saturation does not multiply plugin resolution threads");
            try{RequestScope.submit(pool,()->wrongThread.incrementAndGet(),completed::incrementAndGet);throw new AssertionError("expected explicit admission failure");}
            catch(RejectedExecutionException expected){check(completed.get()==1,"rejected scoped task completes cleanup exactly once");}
            check(wrongThread.get()==0&&queuedBodies.get()==0,"saturated lane never runs delegate on submitting UI thread or discards silently");
            for(int i=4;i<12;i++)tasks.get(i).cancel(true);
            check(pool.getQueue().isEmpty()&&completed.get()==9,"all eight canceled queued futures release slots and completion ownership immediately");
            for(int i=0;i<4;i++)tasks.get(i).cancel(true);
            await(cancelled);await(closed);
            check(completed.get()==13,"logical cancel reaches four active request scopes without waiting for interrupt-ignoring plugins");
            CountDownLatch fresh=new CountDownLatch(1);Future<?> retry=RequestScope.submit(pool,fresh::countDown);
            tasks.add(retry);check(pool.getQueue().size()==1&&fresh.getCount()==1,"cancel does not pretend an interrupt-ignoring physical worker has already exited");
            release[0].countDown();await(fresh);retry.get(3,TimeUnit.SECONDS);
            check(pool.getLargestPoolSize()==4&&queuedBodies.get()==0,"a returning worker admits the fresh request without executing canceled stale bodies");
        }finally{for(Future<?> task:tasks)task.cancel(true);for(CountDownLatch latch:release)latch.countDown();pool.shutdownNow();check(pool.awaitTermination(3,TimeUnit.SECONDS),"test process lane releases all owned workers");}
        PlaybackResolveScheduler idle=new PlaybackResolveScheduler(1,2,20,TimeUnit.MILLISECONDS);
        try {
            RequestScope.submit(idle,()->{}).get(3,TimeUnit.SECONDS);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(idle.getPoolSize()!=0&&System.nanoTime()<deadline)Thread.sleep(5);
            check(idle.getPoolSize()==0,"actual idle core worker exits instead of staying resident");
            RequestScope.submit(idle,()->{}).get(3,TimeUnit.SECONDS);check(true,"idle lane restarts normally for later playback");
        }finally{idle.shutdownNow();idle.awaitTermination(3,TimeUnit.SECONDS);}
        System.out.println("ALL PASS PlaybackResolveSchedulerChecks: "+checks+" checks; synthetic Java scopes, no native/TV/network");
    }
}
