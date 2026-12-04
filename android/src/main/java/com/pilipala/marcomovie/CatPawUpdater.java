package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawHost;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Explicit, per-bundle update. No background auto-update and no playback/account preference edits. */
final class CatPawUpdater {
    private static final AtomicReference<MainActivity> BUSY=new AtomicReference<>();
    private static final Map<MainActivity,android.app.Dialog> PROGRESS=new WeakHashMap<>();
    static void destroyed(MainActivity a){
        BUSY.compareAndSet(a,null);android.app.Dialog progress=PROGRESS.remove(a);if(progress!=null)progress.dismiss();
    }
    private static void finish(MainActivity a,android.app.Dialog progress){
        BUSY.compareAndSet(a,null);a.ui.post(()->{if(PROGRESS.get(a)==progress)PROGRESS.remove(a);progress.dismiss();});
    }
    static void choose(MainActivity a) {
        if(a.player!=null){a.toast("请先退出播放，再更新猫源");return;}
        if(BUSY.get()!=null){a.toast("猫源正在更新，请稍候");return;}
        LinkedHashMap<String,Cms.Site> bundles=new LinkedHashMap<>();
        if(a.config!=null)for(Cms.Site site:a.config.sites){String hash=CatSubscriptionUpdate.hash(site.api);
            if(!hash.isEmpty()&&new File(a.getFilesDir(),"catpaw/"+hash+"/index.cjs").isFile()&&!bundles.containsKey(hash))bundles.put(hash,site);}
        if(bundles.isEmpty()){a.notice("当前没有原生猫源服务包。请先导入原始订阅；普通 JS/Python 来源请从原配置更新。");return;}
        List<String> hashes=new ArrayList<>(bundles.keySet());
        if(hashes.size()==1){update(a,hashes.get(0));return;}
        String[] names=new String[hashes.size()+1];
        names[0]="更新全部已配置猫源 · "+hashes.size()+" 个服务包 / "+siteCount(a.config,hashes)+" 个片源";
        for(int i=0;i<hashes.size();i++)names[i+1]="猫源服务包 "+(i+1)+" · 更新其全部 "+siteCount(a.config,Collections.singletonList(hashes.get(i)))+" 个片源";
        final Cms.Config shown=a.config;
        final android.content.SharedPreferences shownPrefs=a.prefs;
        final ConfigStore shownStore=a.configStore;
        final boolean shownPrivate=a.privateMode;
        new AppDialog.Builder(a).setTitle("手动更新猫源 · 按整份服务包更新")
                .setMessage("这里选择的是服务包，不是豆瓣首页等单个站点。每次会更新所选范围内的全部片源列表和接口配置。")
                .wrapChoices().setItems(names,(dialog,index)->{
                    if(a.isDestroyed()||a.isFinishing()||a.config!=shown||a.prefs!=shownPrefs||a.configStore!=shownStore||a.privateMode!=shownPrivate){
                        a.notice("配置已变化，请重新打开猫源更新面板");return;
                    }
                    if(index==0)update(a,hashes);else update(a,hashes.get(index-1));
                }).show();
    }
    private static int siteCount(Cms.Config config,Collection<String> hashes) {
        int count=0;if(config!=null)for(Cms.Site site:config.sites)if(hashes.contains(CatSubscriptionUpdate.hash(site.api)))count++;return count;
    }
    private static void update(MainActivity a,String hash) { update(a,Collections.singletonList(hash)); }
    private static void update(MainActivity a,List<String> requested) {
        if(a.player!=null){a.toast("请先退出播放，再更新猫源");return;}
        final List<String> hashes=new ArrayList<>(new LinkedHashSet<>(requested));
        if(hashes.isEmpty())return;
        for(String hash:hashes){
            boolean present=false;
            if(a.config!=null)for(Cms.Site site:a.config.sites)if(hash.equals(CatSubscriptionUpdate.hash(site.api)))present=true;
            if(!present){a.notice("当前猫源已变化，请重新打开更新面板");return;}
        }
        if(!BUSY.compareAndSet(null,a)){a.toast("猫源正在更新，请稍候");return;}
        final AppDialog progress=new AppDialog.Builder(a).setTitle("正在更新整个猫源 · "+siteCount(a.config,hashes)+" 个片源")
                .setMessage("将重新读取所选 "+hashes.size()+" 个服务包内的全部站点，不是只刷新豆瓣推荐页。保存原订阅的会同时检查远端服务包；原配置和登录状态会保留。")
                .create();
        progress.setCancelable(false);progress.setCanceledOnTouchOutside(false);progress.show();PROGRESS.put(a,progress);
        final Cms.Config before=a.config;final boolean privateMode=a.privateMode;
        final String origin=a.configOrigin;
        final android.content.SharedPreferences prefs=a.prefs;
        final ConfigStore store=a.configStore;
        final long seq=store.latestWriteSeq();
        a.toast("正在检查猫源更新…");
        try {a.worker.execute(()->{
            try {
                CatPawHost host=new CatPawHost(a);
                CatSubscriptionRepository repository=new CatSubscriptionRepository(store.directory,
                        new CatSubscriptionRepository.Transport(){
                            public String subscriptionAddress(String hash){return host.subscriptionAddress(hash);}
                            public String refreshInstalled(String hash)throws Exception{return host.refreshInstalled(hash);}
                            public String fetch(String address,String hash)throws Exception{return SourceController.fetchImport(a,address,hash);}
                            public String importOrigin(String address){return SourceController.importOrigin(address);}
                        });
                CatSubscriptionRepository.Prepared prepared=repository.prepare(before,origin,hashes,()->{
                    if(BUSY.get()!=a||a.isDestroyed()||a.isFinishing()||Thread.currentThread().isInterrupted()
                            ||a.config!=before||a.privateMode!=privateMode||a.prefs!=prefs||a.configStore!=store||store.latestWriteSeq()!=seq)
                        throw new InterruptedIOException("更新上下文已变化，本轮原配置未替换");
                });
                final Cms.Config next=prepared.config;
                final String completion=prepared.describe();
                a.ui.post(()->{
                    if(BUSY.get()!=a||a.isDestroyed()||a.isFinishing()||a.config!=before||a.privateMode!=privateMode||a.prefs!=prefs
                            ||a.configStore!=store||store.latestWriteSeq()!=seq||a.player!=null){finish(a,progress);return;}
                    try {
                        String selected=a.prefs.getString(Prefs.SELECTED_SITE,"");boolean retained=false;
                        for(Cms.Site site:next.sites)if(site.key.equals(selected))retained=true;
                        Future<Boolean> saved=SourceController.saveConfig(a,next,origin,retained?selected:SubscriptionMerge.preferredSite(next));
                        a.worker.execute(()->{
                            boolean ok=false;
                            try {ok=saved==null||Boolean.TRUE.equals(saved.get(20,TimeUnit.SECONDS));}
                            catch(Exception failed){/* ConfigStore owns rollback/error notification. */}
                            finally{finish(a,progress);}
                            if(ok)a.ui.post(()->{if(!a.isDestroyed()&&!a.isFinishing()&&a.config==next&&a.prefs==prefs
                                    &&a.privateMode==privateMode&&a.configStore==store)a.notice(completion);});
                        });
                    }catch(Exception failed){finish(a,progress);a.notice("猫源更新未完成："+a.message(failed));}
                });
            }catch(Exception failed){finish(a,progress);a.ui.post(()->{if(!a.isDestroyed()&&!a.isFinishing()&&a.config==before&&a.prefs==prefs
                        &&a.privateMode==privateMode&&a.configStore==store)a.notice("猫源更新失败，本轮原配置未替换："+a.message(failed));});}
        });}catch(RejectedExecutionException closed){finish(a,progress);}
    }
}
