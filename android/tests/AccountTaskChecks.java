package com.pilipala.marcomovie;

import com.pilipala.emby.AccountTask;
import com.pilipala.emby.RequestCancellation;
import java.io.*;
import java.net.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class AccountTaskChecks {
    static int checks;
    static void ok(boolean value, String message) { if (!value) throw new AssertionError(message); checks++; }
    static final class Ui implements AccountTask.Ui {
        final List<Runnable> queue = new ArrayList<>();
        boolean accepting = true;
        public synchronized boolean post(Runnable task) { if (!accepting) return false; queue.add(task); notifyAll(); return true; }
        public synchronized void remove(Runnable task) { queue.remove(task); }
        synchronized Runnable await() throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (queue.isEmpty() && System.nanoTime() < end) wait(20);
            if (queue.isEmpty()) throw new AssertionError("account UI delivery missing");
            return queue.remove(0);
        }
        synchronized int pending() { return queue.size(); }
    }
    static final class State<T> {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean alive = new AtomicBoolean(true);
        volatile T value;
        volatile Exception error;
        AccountTask<T> owner(Ui ui, ExecutorService pool, long timeout) {
            return new AccountTask<>(ui, alive::get, (v,e) -> { value=v;error=e;calls.incrementAndGet(); }, pool, timeout);
        }
    }
    static ThreadPoolExecutor pool(int workers, int queue) {
        ThreadPoolExecutor p = new ThreadPoolExecutor(workers, workers, 1, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), r -> { Thread t=new Thread(r,"account-test");t.setDaemon(true);return t; },
                new ThreadPoolExecutor.AbortPolicy());
        p.allowCoreThreadTimeOut(true); return p;
    }
    static void gate(CountDownLatch latch) throws Exception { if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("account gate timeout"); }
    static void awaitIdle(ThreadPoolExecutor p) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        int stable=0;
        while(stable<3&&System.nanoTime()<end) {
            stable=p.getActiveCount()==0&&p.getQueue().isEmpty()?stable+1:0;Thread.sleep(10);
        }
        ok(stable==3,"account workers release after test");
    }
    static void uiLifetimes() throws Exception {
        ThreadPoolExecutor p=pool(1,2);
        try {
            Ui ui=new Ui();State<String> state=new State<>();AccountTask<String> owner=state.owner(ui,p,3000);
            owner.start(()->"first"); Runnable first=ui.await();
            ok(state.calls.get()==0&&owner.busy(),"success waits for UI owner consumption");
            first.run();ok("first".equals(state.value)&&state.calls.get()==1&&!owner.busy(),"normal result delivered once");
            owner.start(()->{throw new IOException("synthetic denial");});Runnable failure=ui.await();failure.run();
            ok(state.calls.get()==2&&state.error instanceof IOException&&!owner.busy(),"error restores retry opportunity");
            owner.start(()->"retry");Runnable retry=ui.await();first.run();
            ok(owner.busy(),"old UI runnable cannot close a newer attempt");retry.run();
            ok("retry".equals(state.value)&&state.error==null&&state.calls.get()==3,"retry succeeds without old error");
            owner.start(()->"closed");Runnable closed=ui.await();owner.close();closed.run();
            ok(state.calls.get()==3&&!owner.busy()&&!owner.start(()->"no"),"dismissed owner cannot deliver or restart");

            ui=new Ui();state=new State<>();owner=state.owner(ui,p,3000);owner.start(()->"stale-config");Runnable stale=ui.await();
            state.alive.set(false);stale.run();ok(state.calls.get()==0&&!owner.busy(),"configuration/page/privacy guard precedes save callback");
            ui=new Ui();state=new State<>();owner=state.owner(ui,p,3000);owner.start(()->"pending");
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(ui.pending()==0&&System.nanoTime()<end)Thread.sleep(5);
            ok(ui.pending()==1,"terminal queued");owner.close();ok(ui.pending()==0,"close removes queued UI delivery and result");
            ui=new Ui();ui.accepting=false;state=new State<>();owner=state.owner(ui,p,3000);owner.start(()->"rejected-post");
            awaitIdle(p);ok(!owner.busy()&&state.calls.get()==0,"Handler rejection drops callback without leaking busy owner");
            owner.close();
        } finally {p.shutdownNow();}
    }
    static void queueAndDeadline() throws Exception {
        ThreadPoolExecutor p=pool(1,1);CountDownLatch release=new CountDownLatch(1),entered=new CountDownLatch(1);
        final CountDownLatch firstRelease = release;
        try {
            p.execute(()->{entered.countDown();try{firstRelease.await();}catch(InterruptedException ignored){}});gate(entered);
            Ui ui=new Ui();State<String> state=new State<>();AccountTask<String> queued=state.owner(ui,p,3000);AtomicBoolean executed=new AtomicBoolean();
            queued.start(()->{executed.set(true);return"queued";});ok(p.getQueue().size()==1,"account work uses finite executor queue");
            ok(!queued.start(()->"double"),"double click cannot create another attempt");queued.close();
            ok(p.getQueue().isEmpty()&&!executed.get(),"dismiss removes exact queued Future before execution");
            AccountTask<String> timed=state.owner(ui,p,100);timed.start(()->{executed.set(true);return"late";});
            ui.await().run();ok(state.error!=null&&state.error.getMessage().contains("超时")&&!executed.get(),"deadline includes time waiting for worker");
            ok(p.getQueue().isEmpty()&&!timed.busy(),"timed-out queued attempt releases admission");timed.close();
            p.execute(()->{});State<String> rejectedState=new State<>();AccountTask<String> rejected=rejectedState.owner(ui,p,3000);
            rejected.start(()->{executed.set(true);return"overload";});
            ui.await().run();ok(rejectedState.error!=null&&rejectedState.error.getMessage().contains("繁忙")&&!executed.get(),"overload explicit, no UI CallerRuns");rejected.close();
        } finally {release.countDown();p.shutdownNow();}

        p=pool(1,2);release=new CountDownLatch(1);final CountDownLatch held=release,started=new CountDownLatch(1);
        try {
            Ui ui=new Ui();State<String> state=new State<>();AccountTask<String> owner=state.owner(ui,p,100);
            owner.start(()->{started.countDown();while(held.getCount()>0){try{held.await();}catch(InterruptedException ignored){}}return"late physical result";});gate(started);
            ui.await().run();ok(state.error!=null&&state.error.getMessage().contains("超时"),"uninterruptible-like work returns timeout to UI");
            ok(p.getActiveCount()==1,"timeout does not pretend native physical work stopped");
            release.countDown();awaitIdle(p);ok(state.calls.get()==1&&ui.pending()==0,"late physical result cannot replace timeout");owner.close();
        } finally {release.countDown();p.shutdownNow();}
    }
    static final class Connection extends HttpURLConnection {
        final CountDownLatch disconnected = new CountDownLatch(1);
        Connection() throws Exception {super(new URL("http://127.0.0.1/never-contacted"));}
        public void connect(){} public boolean usingProxy(){return false;}
        public void disconnect(){disconnected.countDown();}
    }
    static void socketOwnership() throws Exception {
        HostRequestWork.installSharedTransport();
        ThreadPoolExecutor p=pool(1,2);
        try {
            Ui ui=new Ui();State<String> state=new State<>();AccountTask<String> owner=state.owner(ui,p,3000);
            Connection connection=new Connection();CountDownLatch attached=new CountDownLatch(1);
            owner.start(()->{
                RequestCancellation.Connection binding=RequestCancellation.bind(connection);attached.countDown();
                try{connection.disconnected.await();RequestCancellation.check();return"not allowed";}finally{binding.close();}
            });gate(attached);owner.close();gate(connection.disconnected);awaitIdle(p);
            ok(state.calls.get()==0&&ui.pending()==0,"dismiss disconnects dialog-owned socket and removes all callbacks");
            RequestScope parent=new RequestScope();Connection parentConnection=new Connection();
            RequestCancellation.Connection binding=parent.call(()->RequestCancellation.bind(parentConnection));
            ok(parent.connections.contains(parentConnection),"shared library binding joins original host scope");
            parent.cancel();gate(parentConnection.disconnected);binding.close();ok(parent.connections.isEmpty(),"parent cancels shared Emby network request");
            RequestScope normal=new RequestScope();Connection normalConnection=new Connection();
            RequestCancellation.Connection normalBinding=normal.call(()->RequestCancellation.bind(normalConnection));
            normalBinding.close();normal.cancel();ok(normalConnection.disconnected.getCount()==1,"closed binding never cancels already-consumed response");
            Thread.currentThread().interrupt();boolean stopped=false;try{RequestCancellation.bind(new Connection());}catch(InterruptedIOException expected){stopped=true;}finally{Thread.interrupted();}
            ok(stopped,"cancellation precedes any transport admission");
        } finally {p.shutdownNow();}
    }
    static void compiledCaptureBoundaries() throws Exception {
        for(Class<?> type:AccountTask.class.getDeclaredClasses()) if(type.getSimpleName().equals("Attempt")) {
            for(Field f:type.getDeclaredFields())ok(f.getType()!=AccountTask.class&&!f.getName().equals("this$0"),"worker ticket has no strong callback owner");
            for(Class<?> nested:type.getDeclaredClasses())for(Field f:nested.getDeclaredFields())ok(f.getType()!=AccountTask.class,"nested worker does not capture AccountTask.this");
        }
        ok(!Arrays.asList(AccountTask.class.getInterfaces()).contains(AutoCloseable.class),"shared owner does not require API19 AutoCloseable");
        Field callback=AccountTask.class.getDeclaredField("callback"),guard=AccountTask.class.getDeclaredField("guard");callback.setAccessible(true);guard.setAccessible(true);
        ThreadPoolExecutor p=pool(1,1);try{AccountTask<String> task=new State<String>().owner(new Ui(),p,1000);task.close();
            ok(callback.get(task)==null&&guard.get(task)==null,"close clears callback and UI guard references");
        }finally{p.shutdownNow();}
    }
    public static void main(String[] args) throws Exception {
        uiLifetimes();queueAndDeadline();socketOwnership();compiledCaptureBoundaries();
        System.out.println("ALL PASS AccountTaskChecks: "+checks+"; fake UI and sockets, not Android visuals");
    }
}
