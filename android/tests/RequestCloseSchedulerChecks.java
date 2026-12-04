package com.pilipala.marcomovie;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Lossless reserved cleanup, not a promise to forcibly terminate blocking native close. */
public final class RequestCloseSchedulerChecks {
    static int checks;
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    static void ignoreInterrupt(CountDownLatch latch){for(;;)try{latch.await();return;}catch(InterruptedException ignored){}}
    static final class Connection extends HttpURLConnection {
        final CountDownLatch done;final AtomicInteger closes=new AtomicInteger();
        Connection(CountDownLatch done)throws Exception{super(new URL("http://127.0.0.1/no-real-socket"));this.done=done;}
        public void disconnect(){closes.incrementAndGet();done.countDown();}public boolean usingProxy(){return false;}public void connect()throws IOException{}
    }
    public static void main(String[] args)throws Exception {
        Field f=RequestScope.class.getDeclaredField("CLOSER");f.setAccessible(true);ThreadPoolExecutor actual=(ThreadPoolExecutor)f.get(null);
        check(actual.allowsCoreThreadTimeOut(),"request-close domain must retire idle core workers");if(args.length>0)return;
        check(actual.getMaximumPoolSize()==2&&actual.getKeepAliveTime(TimeUnit.SECONDS)==30,"actual cancellation keeps the reserved two-worker thirty-second idle policy");
        RequestCloseScheduler pool=new RequestCloseScheduler(20,TimeUnit.MILLISECONDS);CountDownLatch entered=new CountDownLatch(2),release=new CountDownLatch(1),pending=new CountDownLatch(1000);AtomicInteger callerRuns=new AtomicInteger();Thread caller=Thread.currentThread();
        try {
            for(int i=0;i<2;i++)pool.execute(()->{entered.countDown();ignoreInterrupt(release);});check(entered.await(2,TimeUnit.SECONDS),"controlled close delegates occupy both physical workers");
            for(int i=0;i<1000;i++)pool.execute(()->{if(Thread.currentThread()==caller)callerRuns.incrementAndGet();pending.countDown();});
            check(pool.getQueue().size()==1000&&pool.getLargestPoolSize()==2&&callerRuns.get()==0,"pending critical closes are retained rather than rejected, dropped or run on UI");
            release.countDown();check(pending.await(3,TimeUnit.SECONDS),"all thousand admitted close tasks actually execute");
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(pool.getPoolSize()!=0&&System.nanoTime()<deadline)Thread.sleep(5);
            check(pool.getPoolSize()==0,"idle reserved close workers exit only after the pending queue drains");
            CountDownLatch restarted=new CountDownLatch(1);pool.execute(restarted::countDown);check(restarted.await(2,TimeUnit.SECONDS),"later disconnect restarts the idle lane normally");
        }finally{release.countDown();pool.shutdown();pool.awaitTermination(3,TimeUnit.SECONDS);}
        RequestScope scope=new RequestScope();CountDownLatch allClosed=new CountDownLatch(200);Connection[] connections=new Connection[200];
        scope.call(()->{for(int i=0;i<connections.length;i++){connections[i]=new Connection(allClosed);RequestScope.attach(connections[i]);}return null;});
        Thread one=new Thread(scope::cancel),two=new Thread(scope::cancel);one.start();two.start();one.join(2000);two.join(2000);
        check(allClosed.await(3,TimeUnit.SECONDS)&&scope.connections.isEmpty(),"concurrent actual RequestScope cancellation delivers every attached connection to cleanup");
        boolean once=true;for(Connection c:connections)once&=c.closes.get()==1;check(once,"each scope-owned connection is dispatched once even when cancel races");
        System.out.println("ALL PASS RequestCloseSchedulerChecks: "+checks+" checks; synthetic connections only");
    }
}
