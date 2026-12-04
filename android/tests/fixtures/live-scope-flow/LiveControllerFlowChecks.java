package com.pilipala.marcomovie;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class LiveControllerFlowChecks {
    static int checks;
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
    static void await(Callable<Boolean> condition)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!condition.call()&&System.nanoTime()<until)Thread.sleep(5);if(!condition.call())throw new AssertionError("timed out");}
    static LiveCatalog.Source source(String url){LiveCatalog.Source source=new LiveCatalog.Source();source.url=url;source.origin=url;return source;}
    static void reset(){Transport.release.countDown();LiveEpgService.release.countDown();LiveControllerFlow.clearCatalogCache();Transport.requests.set(0);Transport.scopes.clear();Transport.body="channel";Transport.userContext=null;}
    static Thread start(RequestScope owner,Callable<?> task,AtomicReference<Object> result,AtomicReference<Throwable> error){Thread t=new Thread(()->{try{result.set(owner.call(task));}catch(Throwable failed){error.set(failed);}},"actual-live-flow-caller");t.setDaemon(true);t.start();return t;}
    static void stop(MainActivity a,RequestScope owner,Thread t)throws Exception{owner.cancel();Transport.release.countDown();LiveEpgService.release.countDown();t.interrupt();t.join(3000);a.metadataUi.close();a.worker.shutdownNow();}
    static void six()throws Exception{
        reset();MainActivity a=new MainActivity();for(int i=0;i<9;i++)a.sources.add(source("http://127.0.0.1/source-"+i));LiveCatalog.Catalog all=LiveControllerFlow.loadCatalog(a,source(LiveQualityPolicy.MERGED_SOURCE_URL),true);
        check(Transport.requests.get()==9&&all.channelCount()==9,"actual live merge must attempt every directory, not only the first six");
        check(Transport.scopes.size()==9&&!Transport.scopes.contains(null),"actual controller merge uses independent scoped children");a.worker.shutdownNow();
    }
    static void cancel()throws Exception{
        reset();MainActivity a=new MainActivity();for(int i=0;i<9;i++)a.sources.add(source("http://127.0.0.1/held-"+i));Transport.hold(6);RequestScope owner=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> error=new AtomicReference<>();Thread caller=start(owner,()->LiveControllerFlow.loadCatalog(a,source(LiveQualityPolicy.MERGED_SOURCE_URL),true),result,error);
        try{check(Transport.entered.await(2,TimeUnit.SECONDS),"actual merged controller entered six held sources");owner.cancel();caller.join(650);check(!caller.isAlive()&&result.get()==null,"leaving live page must revoke child batch promptly");check(error.get()!=null&&LiveControllerFlow.peekCachedCatalog(a,source(LiveQualityPolicy.MERGED_SOURCE_URL))==null,"canceled live controller cannot cache a partial old catalogue");}
        finally{stop(a,owner,caller);}
    }
    static void config()throws Exception{
        reset();MainActivity a=new MainActivity();LiveCatalog.Source selected=source("http://127.0.0.1/held-config");Transport.hold(1);RequestScope owner=new RequestScope();AtomicReference<Object> result=new AtomicReference<>();AtomicReference<Throwable> error=new AtomicReference<>();Thread caller=start(owner,()->LiveControllerFlow.loadCatalog(a,selected,true),result,error);
        try{check(Transport.entered.await(2,TimeUnit.SECONDS),"actual single live source entered old configuration");a.engineEpoch++;a.config=new Cms.Config();Transport.release.countDown();caller.join(2000);check(LiveControllerFlow.peekCachedCatalog(a,selected)==null&&error.get()!=null,"stale live configuration must not publish into its replacement cache");}
        finally{stop(a,owner,caller);}
    }
    static void namespace()throws Exception{
        reset();MainActivity normal=new MainActivity(),privateView=new MainActivity();privateView.privateMode=true;LiveCatalog.Source selected=source("http://127.0.0.1/same");Transport.body="normal";LiveCatalog.Catalog first=LiveControllerFlow.loadCatalog(normal,selected,false);Transport.body="private";LiveCatalog.Catalog second=LiveControllerFlow.loadCatalog(privateView,selected,false);
        check(first!=second&&second.groups.get(0).channels.get(0).name.equals("private"),"live catalogue cache must not cross Activity/private namespace");
        normal.privateMode=true;Transport.body="same-activity-private";LiveCatalog.Catalog switched=LiveControllerFlow.loadCatalog(normal,selected,false);check(switched!=first&&switched.groups.get(0).channels.get(0).name.equals("same-activity-private"),"same Activity privacy switch cannot reuse its normal-space live catalogue");
        LiveControllerFlow.destroy(normal);check(LiveControllerFlow.peekCachedCatalog(normal,selected)==null&&LiveControllerFlow.peekCachedCatalog(privateView,selected)==second,"destroyed live owner is revoked without evicting another Activity");normal.worker.shutdownNow();privateView.worker.shutdownNow();
    }
    static void headers()throws Exception{
        reset();MainActivity a=new MainActivity();LiveCatalog.Source first=source("http://127.0.0.1/auth-list"),second=first.copy();first.headers.put("X-Fixture","synthetic-first");second.headers.put("X-Fixture","synthetic-second");
        LiveControllerFlow.loadCatalog(a,first,false);LiveControllerFlow.loadCatalog(a,second,false);check(Transport.requests.get()==2,"live cache identity must include exact source request headers");
        a.prefs.put(Prefs.LIVE_SOURCES_JSON,"synthetic-replacement");LiveControllerFlow.loadCatalog(a,second,false);check(Transport.requests.get()==3,"user live subscription settings participate in cache identity");
        LiveControllerFlow.loadCatalog(a,second,false);check(Transport.requests.get()==3,"unchanged same-owner cache hit preserves normal fast return");
        LiveControllerFlow.loadCatalog(a,second,true);check(Transport.requests.get()==4,"force refresh still bypasses a valid live cache");
        first.headers.clear();second.headers.clear();first.headers.put("A","b, C=d");second.headers.put("A","b");second.headers.put("C","d");
        LiveControllerFlow.loadCatalog(a,first,false);LiveControllerFlow.loadCatalog(a,second,false);check(Transport.requests.get()==6,"structured header selectors do not collide when Map.toString representations match");
        a.config=new Cms.Config();LiveControllerFlow.loadCatalog(a,second,false);check(Transport.requests.get()==7,"new config identity cannot reuse cache even without an engine-epoch increment");a.worker.shutdownNow();
    }
    static void epg(boolean onlyScope)throws Exception{
        reset();MainActivity a=new MainActivity();LiveCatalog.Source selected=source("http://127.0.0.1/live");LiveCatalog.Catalog catalog=LiveCatalog.parse("channel","",null);a.liveSession=new LiveSession(selected,catalog);a.prefs.put(Prefs.LIVE_EPG_URL,"held-guide");LiveEpgService.entered=new CountDownLatch(1);LiveEpgService.release=new CountDownLatch(1);LiveEpgService.lastScope=null;
        try{LiveControllerFlow.showEpgAndCatchupDialog(a);check(LiveEpgService.entered.await(2,TimeUnit.SECONDS),"actual EPG action entered its guide lookup");
            if(onlyScope)check(LiveEpgService.lastScope!=null,"manual EPG lookup must own a cancellable request scope");
            LiveSession replacement=new LiveSession(selected,catalog);a.liveSession=replacement;a.metadataUi.clear();LiveEpgService.release.countDown();await(()->a.worker.getActiveCount()==0);a.ui.drain();
            check(replacement.epgGuide==null&&a.presented==0,"late EPG must not write into a replaced live session");
        }finally{LiveEpgService.release.countDown();a.metadataUi.close();a.worker.shutdownNow();}
    }
    static void backendsAndGuide()throws Exception{
        reset();MainActivity a=new MainActivity();LiveCatalog.Source official=source(UserTelevisionSource.ADDRESS);LiveControllerFlow.loadCatalog(a,official,true);check(((Context)Transport.userContext).getApplicationContext()==a.app&&UserTelevisionHealth.promotions>0,"official television path keeps health promotion and an application-backed IO context");
        a.privateMode=true;LiveControllerFlow.loadCatalog(a,official,true);check(Transport.userFiles.equals(a.getFilesDir())&&!Transport.userFiles.equals(a.app.getFilesDir()),"application-backed loader preserves private-space television cache directory");a.privateMode=false;
        LiveCatalog.Source emby=source(com.pilipala.emby.EmbyLibrary.LIVE_CATALOG_PREFIX+"synthetic");LiveCatalog.Catalog channels=LiveControllerFlow.loadCatalog(a,emby,true);check(channels.channelCount()==1&&((Context)com.pilipala.emby.EmbyAccounts.lastContext).getApplicationContext()==a.app,"actual Emby channel conversion stays available with application-backed Context");
        LiveControllerFlow.loadCatalog(a,source("catpaw://fixture/live"),true);check(((Context)com.pilipala.catpaw.CatPawHost.lastContext).getApplicationContext()==a.app,"CatPaw materialization branch does not retain Activity in child input");
        LiveCatalog.Source plugin=source("http://127.0.0.1/plugin");plugin.plugin=new Cms.Site();check(LiveControllerFlow.loadCatalog(a,plugin,true).channelCount()==1&&a.proxies>0,"plugin liveContent and local proxy preparation remain reachable");
        a.prefs.put(Prefs.LIVE_EPG_URL,"guide");LiveCatalog.Catalog plain=LiveControllerFlow.loadCatalog(a,source("http://127.0.0.1/guide-list"),true);LiveCatalog.Source selected=source("http://127.0.0.1/guide-list");check(LiveControllerFlow.peekCachedGuide(a,selected)!=null,"catalogue enrichment still stores guide for existing TV UI cache consumers");
        a.liveSession=new LiveSession(selected,plain);LiveControllerFlow.showEpgAndCatchupDialog(a);await(()->a.metadataUi.pendingUi()==1);a.ui.drain();check(a.liveSession.epgGuide!=null&&a.presented==1,"current manual EPG result publishes to the expected session on UI");
        LiveControllerFlow.showEpgAndCatchupDialog(a);check(a.presented==2,"already loaded guide remains an immediate UI path");a.metadataUi.close();a.worker.shutdownNow();
    }
    public static void main(String[] args)throws Exception{
        try{if(args.length>0){switch(args[0]){case"--six":six();break;case"--cancel":cancel();break;case"--config":config();break;case"--namespace":namespace();break;case"--headers":headers();break;case"--epg":epg(false);break;case"--epg-scope":epg(true);break;default:throw new AssertionError("unknown mode");}return;}
            six();cancel();config();namespace();headers();epg(false);epg(true);backendsAndGuide();System.out.println("ALL PASS LiveControllerFlowChecks: "+checks+" checks; actual controller methods, stubbed platform/providers only");
        }finally{Transport.release.countDown();LiveEpgService.release.countDown();LiveControllerFlow.clearCatalogCache();}
    }
}
