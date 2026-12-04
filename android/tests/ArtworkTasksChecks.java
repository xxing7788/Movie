package com.pilipala.marcomovie;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class ArtworkTasksChecks {
    static int checks;
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); checks++; System.out.println("PASS " + message); }
    static void await(Callable<Boolean> condition) throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(!condition.call()&&System.nanoTime()<until) Thread.sleep(5);
        if(!condition.call()) throw new AssertionError("timed out");
    }
    static final class Ui implements MetadataUiScope.Ui {
        final List<Runnable> pending=new ArrayList<>(); boolean reject;
        public synchronized boolean post(Runnable r){if(reject)return false;pending.add(r);return true;}
        public synchronized void remove(Runnable r){pending.remove(r);}
        void drain(){for(;;){Runnable r;synchronized(this){if(pending.isEmpty())return;r=pending.remove(0);}r.run();}}
    }
    static void ignoreInterrupt(CountDownLatch latch) { for(;;)try{latch.await();return;}catch(InterruptedException ignored){} }
    public static void main(String[] args) throws Exception {
        Ui ui=new Ui(); AtomicInteger generation=new AtomicInteger(1), calls=new AtomicInteger();
        ArtworkTasks owner=new ArtworkTasks(ui,g->g==generation.get());
        ArtworkWorkScheduler pool=new ArtworkWorkScheduler(1,2,40,TimeUnit.MILLISECONDS);
        Object key=new Object();
        try {
            check(owner.submit(key,1,pool,()->"first",v->calls.incrementAndGet()),"ordinary optional image work admitted");
            await(()->owner.pendingUi()==1);
            check(owner.listeners()==1&&ArtworkTasks.flights()==0,"finished image stays strongly owned until UI consumes it, producer registry released");
            owner.submit(key,1,pool,()->"second",v->calls.addAndGet(10));
            await(()->owner.pendingUi()==1);ui.drain();
            check(calls.get()==10&&owner.listeners()==0,"latest same-view request revokes an already queued old delivery");
            CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AtomicReference<RequestScope> scope=new AtomicReference<>();
            owner.submit(key,1,pool,()->{scope.set(RequestScope.current());entered.countDown();ignoreInterrupt(release);return "late";},v->calls.incrementAndGet());
            check(entered.await(2,TimeUnit.SECONDS)&&scope.get()!=null,"HD producer executes inside its own cancellable HTTP scope");
            owner.submit(new Object(),1,pool,()->"queued",v->calls.incrementAndGet());
            await(()->pool.getQueue().size()==1);owner.clear();
            check(pool.getQueue().isEmpty()&&owner.listeners()==0&&owner.pendingUi()==0&&ArtworkTasks.flights()==0,"page clear releases queued task, callbacks and global flight ownership");
            check(scope.get().cancelled,"page cancellation reaches the running image request scope");
            release.countDown();await(()->pool.getActiveCount()==0);ui.drain();
            check(calls.get()==10,"late noninterruptible decode cannot revive a canceled callback");
            owner.submit(key,1,pool,()->"obsolete-generation",v->calls.incrementAndGet());await(()->owner.pendingUi()==1);generation.set(2);ui.drain();
            check(calls.get()==10&&owner.listeners()==0,"generation changes suppress stale HD UI even without explicit page clear");
            check(!owner.submit(key,1,pool,()->"bad",v->calls.incrementAndGet()),"obsolete generation cannot enqueue new work");
            generation.set(1);ui.reject=true;owner.submit(key,1,pool,()->"no-handler",v->calls.incrementAndGet());
            await(()->owner.listeners()==0&&ArtworkTasks.flights()==0);
            check(owner.pendingUi()==0,"Handler rejection releases image delivery ownership");ui.reject=false;
            owner.submit(key,1,pool,()->{throw new IllegalStateException("synthetic");},v->calls.incrementAndGet());
            await(()->owner.pendingUi()==1);ui.drain();
            check(owner.listeners()==0&&calls.get()==10,"optional lookup failure completes bookkeeping without replacing ordinary fallback");
            Object view=new Object();check(owner.keyFor(view)==owner.keyFor(view)&&owner.keyFor(view)!=view,"latest-task key is stable and opaque, never a retained view key");
            CountDownLatch block=new CountDownLatch(1),running=new CountDownLatch(1);
            pool.execute(()->{running.countDown();ignoreInterrupt(block);});running.await();pool.execute(()->{});pool.execute(()->{});
            AtomicBoolean onUi=new AtomicBoolean();
            check(!owner.submit(key,1,pool,()->{onUi.set(true);return "busy";},v->calls.incrementAndGet()),"bounded HD pool rejects overload without CallerRuns on UI");
            check(!onUi.get()&&owner.listeners()==0&&ArtworkTasks.flights()==0,"admission rejection releases waiter and flight immediately");block.countDown();await(()->pool.getActiveCount()==0&&pool.getQueue().isEmpty());
            Ui otherUi=new Ui();ArtworkTasks other=new ArtworkTasks(otherUi,g->true);
            owner.submit(key,1,pool,()->"one",v->calls.incrementAndGet());other.submit(key,1,pool,()->"two",v->calls.addAndGet(100));
            await(()->owner.pendingUi()==1&&other.pendingUi()==1);owner.clear();otherUi.drain();
            check(calls.get()==110,"one Activity clear does not revoke another Activity's image work");other.close();
            owner.close();check(!owner.submit(key,1,pool,()->"destroyed",v->calls.incrementAndGet()),"destroyed image owner cannot accept new callbacks");
            await(()->pool.getPoolSize()==0);check(pool.allowsCoreThreadTimeOut(),"HD worker threads retire when idle");
            ArtworkWorkScheduler defaults=new ArtworkWorkScheduler();
            check(defaults.getCorePoolSize()==4&&defaults.getQueue().remainingCapacity()==32&&defaults.getKeepAliveTime(TimeUnit.SECONDS)==30,"production HD domain has four workers, thirty-two queued tasks and thirty-second idle retirement");defaults.shutdownNow();
        } finally {owner.close();pool.shutdownNow();}
        System.out.println("ALL PASS ArtworkTasksChecks: "+checks+" checks; synthetic work only");
    }
}
