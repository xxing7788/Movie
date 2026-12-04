package com.pilipala.marcomovie;
import android.app.*;
import android.os.Handler;
import android.widget.*;
import com.pilipala.emby.*;
import java.lang.reflect.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Actual post-show admission/result/save bodies plus actual dialog lifecycle
 * adapter. Widgets/platform and provider login are stubs, not visual proof. */
public class AccountDialogFlowChecks {
    static int checks;
    static void ok(boolean v,String text){if(!v)throw new AssertionError(text);checks++;}
    public static void embyControls(Dialog d,Button b,TextView t,EditText p){Controls.emby=d;Controls.embySubmit=b;Controls.embyStatus=t;Controls.embyPass=p;}
    public static void providerRequest()throws Exception{Controls.request();}
    static void gate(CountDownLatch l)throws Exception{if(!l.await(4,TimeUnit.SECONDS))throw new AssertionError("dialog test timeout");}
    static void settle()throws Exception{
        // Join the actual legacy raw thread for negative controls; new producers
        // run in the actual AccountTask pool. Do not rely on arbitrary UI sleeps.
        for(Thread thread:Thread.getAllStackTraces().keySet())if(thread.getName().equals("alist-connect")||thread.getName().equals("emby-login"))thread.join(3000);
        Field f=AccountTask.class.getDeclaredField("WORK");f.setAccessible(true);ThreadPoolExecutor p=(ThreadPoolExecutor)f.get(null);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);int stable=0;
        while(stable<3&&System.nanoTime()<end){stable=p.getActiveCount()==0&&p.getQueue().isEmpty()?stable+1:0;Thread.sleep(5);}
        if(stable<3)throw new AssertionError("account pool did not settle");Handler.drain();
    }
    static void alistLate(String kind)throws Exception{
        Controls.reset(true);MainActivity a=new MainActivity();AlistAccounts.openEditor(a,null,null);Controls.alist.button.performClick();gate(Controls.entered);
        if(kind.equals("dismiss"))Controls.alist.dismiss();
        else if(kind.equals("config"))a.config=new Cms.Config();
        else if(kind.equals("private"))a.privateMode=true;
        else if(kind.equals("prefs"))a.prefs=new Activity.MemoryPrefs();
        else if(kind.equals("page"))a.generation++;
        else if(kind.equals("epoch"))a.engineEpoch++;
        else if(kind.equals("destroy")){a.destroyed=true;AccountDialogTask.closeFor(a);}
        else if(kind.equals("detach"))Controls.alist.getWindow().getDecorView().detach();
        Controls.release.countDown();settle();
        ok(a.saves==0&&a.merges==0&&a.opens==0&&a.toasts==0,kind.equals("dismiss")?
                "dismissed AList must not persist late mount":"stale AList context must not persist or open source");
        Controls.alist.dismiss();
    }
    static Activity.MemoryPrefs embyPrefs(MainActivity a){return(Activity.MemoryPrefs)a.getSharedPreferences("emby.accounts",0);}
    static void embyLate(String kind)throws Exception{
        Controls.reset(true);MainActivity a=new MainActivity();EmbyEngine.connect(a);Controls.embySubmit.performClick();gate(Controls.entered);
        if(kind.equals("dismiss"))Controls.emby.dismiss();
        else if(kind.equals("config"))a.config=new Cms.Config();
        else if(kind.equals("private"))a.privateMode=true;
        else if(kind.equals("prefs"))a.prefs=new Activity.MemoryPrefs();
        else if(kind.equals("page"))a.generation++;
        else if(kind.equals("epoch"))a.engineEpoch++;
        else if(kind.equals("destroy")){a.destroyed=true;AccountDialogTask.closeFor(a);}
        else if(kind.equals("detach"))Controls.emby.getWindow().getDecorView().detach();
        Controls.release.countDown();settle();
        ok(a.merges==0&&!embyPrefs(a).values.containsKey(EmbyLibrary.PREFIX+"stable-fake-id"),"stale Emby context must not persist or merge account");Controls.emby.dismiss();
    }
    static void happyAndRetry()throws Exception{
        Controls.reset(false);MainActivity a=new MainActivity();AtomicInteger updated=new AtomicInteger();
        AlistAccounts.openEditor(a,null,updated::incrementAndGet);Controls.alist.button.performClick();settle();
        ok(a.saves==1&&a.merges==1&&updated.get()==1&&!Controls.alist.isShowing(),"AList normal connection still saves, merges and updates once");
        Controls.reset(false);a=new MainActivity();Controls.fail=true;AlistAccounts.openEditor(a,null,null);Controls.alist.button.performClick();settle();
        ok(a.saves==0&&Controls.alist.button.enabled&&Controls.alist.isShowing(),"AList error re-enables retry without saving");
        Controls.fail=false;Controls.alist.button.performClick();settle();ok(a.saves==1&&a.opens==1,"AList retry reuses live dialog and opens mount");
        Controls.reset(false);a=new MainActivity();EmbyEngine.connect(a);Controls.embySubmit.performClick();settle();
        ok(a.merges==1&&embyPrefs(a).values.containsKey(EmbyLibrary.PREFIX+"stable-fake-id")&&!Controls.emby.isShowing(),"Emby normal login persists original account and merges source");
        ok(Controls.embyPass.getText().length()==0,"Emby successful login clears password field");
        Controls.reset(false);a=new MainActivity();Controls.fail=true;EmbyEngine.connect(a);Controls.embySubmit.performClick();settle();
        ok(a.merges==0&&Controls.embySubmit.enabled&&Controls.emby.isShowing(),"Emby failed login keeps retry enabled");
        Controls.fail=false;Controls.embySubmit.performClick();settle();ok(a.merges==1,"Emby same dialog retry succeeds");
        Controls.reset(false);a=new MainActivity();EmbyEngine.connect(a);embyPrefs(a).writable=false;Controls.embySubmit.performClick();settle();
        ok(a.merges==0&&Controls.embySubmit.enabled&&Controls.emby.isShowing(),"Emby persistence failure does not publish successful source");Controls.emby.dismiss();
    }
    static void pendingDismissAndReopen()throws Exception{
        Controls.reset(false);MainActivity a=new MainActivity();AlistAccounts.openEditor(a,null,null);Controls.alist.button.performClick();gate(Controls.ended);
        // Let worker queue delivery, but do NOT consume UI until after dismiss.
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(Handler.pending()==0&&System.nanoTime()<end)Thread.sleep(5);
        ok(Handler.pending()>0,"actual AList result is pending on UI queue");Controls.alist.dismiss();Handler.drain();
        ok(a.saves==0,"dismiss revokes already-queued actual AList save callback");
        Controls.reset(false);AlistAccounts.openEditor(a,null,null);Controls.alist.button.performClick();settle();
        ok(a.saves==1,"new AList editor works after old editor cancelled");
        Controls.reset(false);a=new MainActivity();EmbyEngine.connect(a);Controls.embySubmit.performClick();gate(Controls.ended);
        end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(Handler.pending()==0&&System.nanoTime()<end)Thread.sleep(5);
        Controls.emby.dismiss();Handler.drain();ok(a.merges==0,"dismiss revokes already-queued Emby save callback");
        Controls.reset(false);EmbyEngine.connect(a);Controls.embySubmit.performClick();settle();ok(a.merges==1,"Emby can log in again after cancelled dialog");
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0){if(args[0].equals("alist-dismiss"))alistLate("dismiss");else if(args[0].equals("alist-config"))alistLate("config");else if(args[0].equals("emby-config"))embyLate("config");return;}
        happyAndRetry();
        for(String kind:new String[]{"dismiss","config","private","prefs","page","epoch","destroy","detach"}){alistLate(kind);embyLate(kind);}
        pendingDismissAndReopen();
        ok(Handler.pending()==0,"all closed dialog deliveries removed");
        System.out.println("ALL PASS AccountDialogFlowChecks: "+checks+"; actual admission/save paths, synthetic UI/providers");
    }
}
