package com.pilipala.marcomovie;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Callback ownership/flight identity, synthetic values; no Android/network. */
public final class MetadataOwnershipChecks {
    static int checks;
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    static final class Ui implements MetadataUiScope.Ui {
        final List<Runnable> jobs=new ArrayList<>();boolean reject;
        public synchronized boolean post(Runnable action){if(reject)return false;jobs.add(action);return true;}
        public synchronized void remove(Runnable action){jobs.remove(action);}
        void drain(){for(;;){Runnable r;synchronized(this){if(jobs.isEmpty())return;r=jobs.remove(0);}r.run();}}
        synchronized int size(){return jobs.size();}
    }
    static void ignoreInterrupt(CountDownLatch latch){for(;;)try{latch.await();return;}catch(InterruptedException ignored){}}
    public static void main(String[] args)throws Exception {
        Ui ui=new Ui();AtomicInteger generation=new AtomicInteger(1);MetadataUiScope owner=new MetadataUiScope(ui,g->g==generation.get());
        List<String> values=new ArrayList<>();MetadataFlights<String> registry=new MetadataFlights<>();
        MetadataUiScope.Listener<String> first=owner.listen(1,values::add);MetadataFlights<String>.Flight flight=registry.register("movie",first);
        flight.partial("partial");flight.finish("final",true,null);ui.drain();
        check(values.equals(Arrays.asList("partial","final"))&&owner.listeners()==0&&registry.size()==0,"partial and terminal result preserve order and release all callback ownership");
        MetadataUiScope.Listener<String> pending=owner.listen(1,values::add);MetadataFlights<String>.Flight stale=registry.register("old",pending);stale.partial("stale");owner.clear();ui.drain();
        check(ui.size()==0&&owner.pendingUi()==0&&owner.listeners()==0&&registry.size()==0&&values.size()==2,"page clear removes queued UI callbacks and in-flight view delegates");
        AtomicInteger cached=new AtomicInteger();stale.finish("late",true,cached::incrementAndGet);
        check(cached.get()==0&&values.size()==2,"closed old flight cannot poison a replacement cache or callback");
        MetadataFlights<String>.Flight replacement=registry.register("old",owner.listen(1,values::add));stale.finish("wrong",true,null);
        check(registry.size()==1&&replacement.current(),"old producer completion cannot remove a same-key replacement flight");
        replacement.finish("replacement",true,null);ui.drain();check(values.get(values.size()-1).equals("replacement"),"new same-key flight still delivers normally");
        MetadataFlights<String>.Flight empty=registry.register("empty",owner.listen(1,values::add));empty.partial("keep-partial");empty.finish(null,false,null);ui.drain();
        check(values.get(values.size()-1).equals("keep-partial")&&owner.listeners()==0,"terminal no-result preserves an already queued partial without emitting a bogus null result");
        MetadataFlights<String>.Flight changed=registry.register("generation",owner.listen(1,values::add));changed.finish("old-page",true,null);generation.incrementAndGet();ui.drain();
        check(!values.contains("old-page")&&owner.listeners()==0,"generation guard closes a stale delivery even without a lifecycle clear");
        ui.reject=true;MetadataFlights<String>.Flight dropped=registry.register("ui-reject",owner.listen(2,values::add));dropped.finish("not-posted",true,null);
        check(owner.listeners()==0&&owner.pendingUi()==0&&registry.size()==0,"rejected Handler post releases callback ownership instead of waiting forever");ui.reject=false;
        owner.close();check(!owner.<String>listen(2,values::add).active()&&owner.listeners()==0,"destroyed Activity scope cannot register fresh callbacks");
        Ui aUi=new Ui(),bUi=new Ui();MetadataUiScope a=new MetadataUiScope(aUi,g->true),b=new MetadataUiScope(bUi,g->true);AtomicInteger aValues=new AtomicInteger(),bValues=new AtomicInteger();
        MetadataFlights<String>.Flight shared=registry.register("shared",a.listen(1,v->aValues.incrementAndGet()));registry.register("shared",b.listen(1,v->bValues.incrementAndGet()));a.clear();
        check(shared.current()&&registry.listeners()==1,"one Activity cancellation does not cancel another Activity's shared public lookup");
        shared.finish("ok",true,null);aUi.drain();bUi.drain();check(aValues.get()==0&&bValues.get()==1&&b.listeners()==0,"remaining shared lookup subscriber receives terminal result once");
        MetadataWorkScheduler pool=new MetadataWorkScheduler(1,1,20,TimeUnit.MILLISECONDS);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),cancelled=new CountDownLatch(1);
        try {
            MetadataFlights<String>.Flight active=registry.register("active",b.listen(1,v->{}));
            active.start(pool,()->{RequestScope.onCancel(cancelled::countDown);entered.countDown();ignoreInterrupt(release);active.finish("late",true,cached::incrementAndGet);});
            check(entered.await(2,TimeUnit.SECONDS),"scoped metadata producer entered");
            MetadataFlights<String>.Flight queued=registry.register("queued",a.listen(1,v->{}));queued.start(pool,()->{throw new AssertionError("canceled queued producer started");});a.clear();
            check(pool.getQueue().isEmpty()&&registry.size()==1,"last subscriber cancellation immediately releases a queued metadata slot and registry key");
            b.clear();check(cancelled.await(1,TimeUnit.SECONDS)&&registry.size()==0&&b.listeners()==0,"last subscriber cancellation reaches the active producer scope and releases view references");
            release.countDown();long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(pool.getActiveCount()!=0&&System.nanoTime()<end)Thread.sleep(2);
            check(cached.get()==0,"canceled active producer's finally cannot write a negative/late cache entry");
            Future<?> blocker=RequestScope.submit(pool,()->ignoreInterrupt(release));blocker.get(2,TimeUnit.SECONDS);
            CountDownLatch busy=new CountDownLatch(1),unblock=new CountDownLatch(1);Future<?> blocking=RequestScope.submit(pool,()->{busy.countDown();ignoreInterrupt(unblock);});busy.await();
            Future<?> queuedBlock=RequestScope.submit(pool,()->{});MetadataFlights<String>.Flight reject=registry.register("reject",a.listen(1,v->{}));
            check(!reject.start(pool,()->{throw new AssertionError("rejected producer body");}),"saturated metadata admission never runs optional work on UI");aUi.drain();
            check(registry.size()==0&&a.listeners()==0,"rejected task releases its in-flight key and waiting UI callback");
            queuedBlock.cancel(true);unblock.countDown();blocking.get(2,TimeUnit.SECONDS);
        }finally{release.countDown();pool.shutdownNow();pool.awaitTermination(2,TimeUnit.SECONDS);a.close();b.close();}
        MetadataWorkScheduler defaults=new MetadataWorkScheduler();check(defaults.getMaximumPoolSize()==4&&defaults.getQueue().remainingCapacity()==32&&defaults.allowsCoreThreadTimeOut(),"production metadata domain keeps four workers and adds a finite thirty-two-task queue with idle retirement");defaults.shutdownNow();
        for(int round=0;round<250;round++) {
            Ui q=new Ui();MetadataUiScope page=new MetadataUiScope(q,g->true);AtomicInteger one=new AtomicInteger(),two=new AtomicInteger();MetadataFlights<String> races=new MetadataFlights<>();
            MetadataFlights<String>.Flight old=races.register("key",page.listen(1,v->one.incrementAndGet()));CountDownLatch go=new CountDownLatch(1);
            Thread finish=new Thread(()->{try{go.await();old.finish("old",true,null);}catch(InterruptedException e){throw new RuntimeException(e);}});
            Thread join=new Thread(()->{try{go.await();MetadataFlights<String>.Flight result=races.register("key",page.listen(1,v->two.incrementAndGet()));if(result!=old)result.finish("new",true,null);}catch(InterruptedException e){throw new RuntimeException(e);}});
            finish.start();join.start();go.countDown();finish.join(2000);join.join(2000);q.drain();
            if(finish.isAlive()||join.isAlive()||one.get()!=1||two.get()!=1||races.size()!=0||page.listeners()!=0)throw new AssertionError("join/finish registration race lost a live listener");page.close();
        }
        check(true,"250 concurrent finish/join schedules deliver each live subscriber exactly once");
        Ui capUi=new Ui();MetadataUiScope cap=new MetadataUiScope(capUi,g->true);List<MetadataUiScope.Listener<String>> held=new ArrayList<>();
        for(int i=0;i<129;i++)held.add(cap.listen(1,v->{}));check(cap.listeners()==128&&!held.get(128).active(),"Activity callback count is finite without weakening active callback liveness");
        for(int i=0;i<128;i++){held.get(i).partial("p");held.get(i).finish("f",true);}check(cap.pendingUi()==256,"normal partial+final delivery obeys finite per-Activity UI queue budget");cap.clear();
        check(cap.pendingUi()==0&&capUi.size()==0&&cap.listeners()==0,"cancel releases the full callback/delivery budget");
        System.out.println("ALL PASS MetadataOwnershipChecks: "+checks+" checks; synthetic callbacks only");
    }
}
