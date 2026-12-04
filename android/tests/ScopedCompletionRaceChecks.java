package com.pilipala.marcomovie;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** No Android/network: exact queued handles, bounded completions and parent ownership. */
public final class ScopedCompletionRaceChecks {
    static int checks;
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    static void ignoreInterrupt(CountDownLatch latch){for(;;)try{latch.await();return;}catch(InterruptedException ignored){}}
    public static void main(String[] args)throws Exception {
        DohWorkScheduler defaults=new DohWorkScheduler();
        check(defaults.getMaximumPoolSize()==4&&defaults.getQueue().remainingCapacity()==32
                &&defaults.allowsCoreThreadTimeOut()&&defaults.getKeepAliveTime(TimeUnit.SECONDS)==30,"DoH domain has four workers, thirty-two queued slots and thirty-second idle retirement");
        defaults.shutdownNow();
        DohWorkScheduler pool=new DohWorkScheduler(1,2,20,TimeUnit.MILLISECONDS);
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),scopeCancelled=new CountDownLatch(1);
        AtomicReference<RequestScope> child=new AtomicReference<>();RequestScope parent=new RequestScope();
        ScopedCompletionRace<Integer> race=parent.call(()->new ScopedCompletionRace<>(pool,3));
        try {
            Future<Integer> first=race.submit(()->{child.set(RequestScope.current());RequestScope.onCancel(scopeCancelled::countDown);entered.countDown();ignoreInterrupt(release);return 1;});
            check(entered.await(2,TimeUnit.SECONDS),"scoped worker entered");
            check(child.get()!=null&&child.get()!=parent,"each endpoint owns a distinct child request scope");
            Future<Integer> queued=race.submit(()->2);
            check(pool.getQueue().peek()==queued,"completion handle is the exact queued Future, not an extra completion wrapper");
            queued.cancel(true);check(pool.getQueue().isEmpty(),"canceled completion future releases its queued slot immediately");
            check(race.poll(1,TimeUnit.SECONDS)==queued,"canceled live-group future delivers one completion notification");
            race.submit(()->3);
            AtomicReference<Future<Integer>> polled=new AtomicReference<>();CountDownLatch waiting=new CountDownLatch(1);
            Thread waiter=new Thread(()->{waiting.countDown();try{polled.set(race.poll(10,TimeUnit.SECONDS));}catch(InterruptedException ignored){}});
            waiter.start();waiting.await();parent.cancel();waiter.join(1000);
            check(!waiter.isAlive()&&polled.get()==null,"parent cancellation wakes a polling owner instead of waiting for the network deadline");
            check(scopeCancelled.await(1,TimeUnit.SECONDS)&&first.isCancelled()&&pool.getQueue().isEmpty(),"parent close cancels both active and queued child scopes");
            check(parent.cancelListeners.isEmpty()&&race.pending()==0,"close removes its parent listener and task ownership");
            check(!race.commit(()->{throw new AssertionError("late publication");}),"closed group cannot publish a late cache result");
            try{race.submit(()->4);throw new AssertionError("closed admission");}catch(RejectedExecutionException expected){check(true,"closed group refuses fresh admission");}
        }finally{race.close();release.countDown();pool.shutdownNow();pool.awaitTermination(2,TimeUnit.SECONDS);}
        DohWorkScheduler readyPool=new DohWorkScheduler(1,4,20,TimeUnit.MILLISECONDS);
        try(ScopedCompletionRace<Integer> ready=new ScopedCompletionRace<>(readyPool,2)) {
            ready.submit(()->11).get(2,TimeUnit.SECONDS);ready.submit(()->12).get(2,TimeUnit.SECONDS);
            // get() may return just before done(); wait until both completion records are observable.
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(ready.pending()!=0&&System.nanoTime()<end)Thread.yield();
            try{ready.submit(()->13);throw new AssertionError("unbounded completion retention");}catch(RejectedExecutionException expected){check(true,"completed-but-unconsumed results share the finite race budget");}
            check(ready.poll(1,TimeUnit.SECONDS).get()==11,"successful typed result is preserved");
            ready.submit(()->13).get(2,TimeUnit.SECONDS);check(true,"consuming a completion permits later bounded admission");
        }finally{readyPool.shutdownNow();readyPool.awaitTermination(2,TimeUnit.SECONDS);}
        DohWorkScheduler idle=new DohWorkScheduler(1,2,20,TimeUnit.MILLISECONDS);
        try {
            RequestScope.submit(idle,()->{}).get(2,TimeUnit.SECONDS);long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(idle.getPoolSize()!=0&&System.nanoTime()<end)Thread.sleep(5);
            check(idle.getPoolSize()==0,"actual idle DoH worker exits");
            RequestScope.submit(idle,()->{}).get(2,TimeUnit.SECONDS);check(true,"idle DoH worker restarts for a fresh request");
        }finally{idle.shutdownNow();idle.awaitTermination(2,TimeUnit.SECONDS);}
        RequestScope canceled=new RequestScope();DohWorkScheduler unused=new DohWorkScheduler(1,1,20,TimeUnit.MILLISECONDS);
        try {
            canceled.call(()->{canceled.cancel();try(ScopedCompletionRace<Integer> closed=new ScopedCompletionRace<>(unused)){
                check(closed.isClosed()&&canceled.cancelListeners.isEmpty(),"already-canceled parent cannot leave a newly registered listener");}return null;});
        }finally{unused.shutdownNow();}
        DohWorkScheduler commitPool=new DohWorkScheduler(1,1,20,TimeUnit.MILLISECONDS);RequestScope publishingOwner=new RequestScope();
        ScopedCompletionRace<Integer> publishing=publishingOwner.call(()->new ScopedCompletionRace<>(commitPool));
        CountDownLatch inCommit=new CountDownLatch(1),finishCommit=new CountDownLatch(1),cancelReturned=new CountDownLatch(1);
        Thread writer=new Thread(()->publishing.commit(()->{inCommit.countDown();ignoreInterrupt(finishCommit);}));
        Thread closer=new Thread(()->{publishingOwner.cancel();cancelReturned.countDown();});
        try {
            writer.start();inCommit.await(2,TimeUnit.SECONDS);closer.start();
            check(!cancelReturned.await(20,TimeUnit.MILLISECONDS),"parent close serializes with an already-started cache publication");
            finishCommit.countDown();writer.join(2000);closer.join(2000);
            check(!writer.isAlive()&&!closer.isAlive()&&!publishing.commit(()->{throw new AssertionError("late commit");})&&publishingOwner.cancelListeners.isEmpty(),
                    "after cancel returns no subsequent publication or parent listener remains");
        }finally{finishCommit.countDown();publishing.close();commitPool.shutdownNow();writer.join(2000);closer.join(2000);}
        DohWorkScheduler partialPool=new DohWorkScheduler(1,1,20,TimeUnit.MILLISECONDS);
        CountDownLatch blocked=new CountDownLatch(1),unblock=new CountDownLatch(1);
        Future<?> blocker=RequestScope.submit(partialPool,()->{blocked.countDown();ignoreInterrupt(unblock);});blocked.await(2,TimeUnit.SECONDS);
        try(ScopedCompletionRace<Integer> partial=new ScopedCompletionRace<>(partialPool)) {
            Future<Integer> admitted=partial.submit(()->42);
            try{partial.submit(()->43);throw new AssertionError("expected partial admission failure");}catch(RejectedExecutionException expected){}
            check(partial.pending()==1&&partial.poll(20,TimeUnit.MILLISECONDS)==null,"rejected endpoint cannot publish a phantom completion ahead of an admitted sibling");
            unblock.countDown();check(partial.poll(2,TimeUnit.SECONDS)==admitted&&admitted.get()==42,"partially saturated race still returns its admitted successful endpoint");
        }finally{unblock.countDown();blocker.cancel(true);partialPool.shutdownNow();partialPool.awaitTermination(2,TimeUnit.SECONDS);}
        System.out.println("ALL PASS ScopedCompletionRaceChecks: "+checks+" checks; synthetic Java scopes only");
    }
}
