package com.pilipala.marcomovie;
import com.pilipala.catpaw.CatPawHost;
import java.nio.file.*;
import java.util.*;

/** Real production updater with synthetic UI/host/persistence; no Android device or upstream traffic. */
public final class CatPawUpdaterFlowChecks {
    static int checks;
    static final String A=String.join("",Collections.nCopies(64,"a")),B=String.join("",Collections.nCopies(64,"b"));
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    static MainActivity activity(String...hashes)throws Exception {
        SourceController.reset();CatPawHost.addresses.clear();CatPawHost.refreshed.clear();
        Path root=Files.createTempDirectory("cat-updater-flow");MainActivity a=new MainActivity(root.toFile());a.config=new Cms.Config();
        for(String hash:hashes){a.config.sites.add(new Cms.Site(hash));Path script=root.resolve("catpaw/"+hash+"/index.cjs");Files.createDirectories(script.getParent());Files.write(script,new byte[]{1});}
        Cms.parsed=new Cms.Config();Cms.parsed.sites.addAll(a.config.sites);return a;
    }
    static void scopes()throws Exception {
        MainActivity a=activity(A,A,B);a.config.sites.get(0).name="豆瓣首页";a.config.sites.get(2).name="配置中心";
        CatPawUpdater.choose(a);
        check(a.dialog.items!=null&&a.dialog.items[0].contains("全部")&&a.dialog.items[0].contains("3 个片源"),"update chooser must offer complete package scope, not the first Douban site name");
        check(a.dialog.items.length==3&&!a.dialog.items[1].contains("豆瓣")&&a.dialog.items[1].contains("2 个片源"),"bundle labels show child-source counts rather than representative names");
        AppDialog chooser=a.dialog;chooser.choice.click(chooser,0);a.worker.drain();
        check(CatPawHost.refreshed.equals(Arrays.asList(A,B))&&SourceController.saves==1,"update-all must enumerate every configured native bundle and commit once");
        check(a.notices.stream().anyMatch(text->text.contains("片源：")&&text.contains("新增")&&text.contains("移除")),"completion remains visible and reports source-directory changes");
        check(a.notices.stream().anyMatch(text->text.contains("未检查远端")),"local-only refresh is never advertised as completed remote update");
    }
    public static void main(String[] args)throws Exception {
        if(args.length>0&&args[0].equals("--baseline-scope")){scopes();return;}
        scopes();
        MainActivity a=activity(A,A);CatPawHost.addresses.put(A,"https://fixture.invalid/current.js.md5?opaque=synthetic");
        android.content.SharedPreferences prefs=a.prefs;CatPawUpdater.choose(a);
        check(a.dialog!=null&&a.dialog.items==null&&a.dialog.showing,"single current bundle opens progress directly, not a chooser or address editor");
        check(SourceController.fetches==0&&a.worker.jobs.size()==1,"network work is scheduled off the UI entry");
        CatPawUpdater.choose(a);check(a.worker.jobs.size()==1,"repeated click cannot queue a second update");
        a.worker.drain();
        check(SourceController.fetches==1&&A.equals(SourceController.hash),"existing subscription URL is fetched once with the selected previous hash");
        check(SourceController.address.endsWith("?opaque=synthetic"),"recorded URL query is preserved");
        check(SourceController.saves==1&&a.config==Cms.parsed,"successful result is saved once");
        check(a.prefs==prefs&&!a.dialog.showing,"preferences identity is retained and progress closes");
        check(CatPawHost.refreshed.isEmpty(),"known remote URL is not silently downgraded to local refresh");

        a=activity(A);CatPawUpdater.choose(a);a.worker.drain();
        check(SourceController.fetches==0&&CatPawHost.refreshed.equals(Collections.singletonList(A)),"legacy metadata-free source refreshes its own installed service without URL input");
        check(SourceController.saves==1&&a.notices.stream().anyMatch(s->s.contains("未检查远端服务包")),"installed-only refresh is saved with an honest completion message");

        a=activity(A);Cms.Config before=a.config;CatPawHost.addresses.put(A,"https://fixture.invalid/current.js");SourceController.fail=true;
        CatPawUpdater.choose(a);a.worker.drain();
        check(a.config==before&&SourceController.saves==0,"failed remote update does not replace current config");
        check(CatPawHost.refreshed.isEmpty()&&!a.notices.isEmpty(),"failed remote update is explicit, not a false successful local fallback");
        SourceController.fail=false;CatPawUpdater.choose(a);a.worker.drain();check(SourceController.saves==1,"failure releases busy state for a later manual retry");

        a=activity(A,A,B);CatPawUpdater.choose(a);
        check(a.dialog.items.length==3&&a.worker.jobs.isEmpty(),"multiple bundles choose only among existing subscriptions and deduplicate sites");
        AppDialog chooser=a.dialog;chooser.choice.click(chooser,2);a.worker.drain();
        check(CatPawHost.refreshed.equals(Collections.singletonList(B)),"chooser refreshes only the selected current bundle");

        a=activity(A);CatPawUpdater.choose(a);a.config=new Cms.Config();a.worker.drain();check(SourceController.saves==0,"configuration replacement rejects stale commit");
        a=activity(A);CatPawUpdater.choose(a);a.privateMode=true;a.worker.drain();check(SourceController.saves==0,"profile change rejects stale commit");
        a=activity(A);CatPawUpdater.choose(a);a.prefs=(key,fallback)->"changed";a.worker.drain();check(SourceController.saves==0,"preference-store replacement rejects stale commit");
        a=activity(A);CatPawUpdater.choose(a);a.configStore=new ConfigStore(a.directory);a.worker.drain();check(SourceController.saves==0,"config-store replacement rejects stale commit");
        a=activity(A);CatPawUpdater.choose(a);a.configStore.seq++;a.worker.drain();check(SourceController.saves==0,"newer config write rejects stale commit");
        a=activity(A);CatPawUpdater.choose(a);a.destroyed=true;CatPawUpdater.destroyed(a);a.worker.drain();check(SourceController.saves==0,"destroyed activity never commits a completed update");
        a=activity(A);a.player=new Object();CatPawUpdater.choose(a);check(a.worker.jobs.isEmpty()&&a.dialog==null,"manual refresh cannot interrupt active playback");
        a=activity(A,B);CatPawUpdater.choose(a);chooser=a.dialog;a.config=new Cms.Config();chooser.choice.click(chooser,1);
        check(a.worker.jobs.isEmpty()&&!a.notices.isEmpty(),"stale chooser cannot update a removed bundle");
        a=activity(A,B);before=a.config;CatPawHost.addresses.put(A,"https://fixture.invalid/a.js");CatPawHost.addresses.put(B,"https://fixture.invalid/b.js");
        SourceController.failHash=B;CatPawUpdater.choose(a);chooser=a.dialog;chooser.choice.click(chooser,0);a.worker.drain();
        check(SourceController.fetches==2&&SourceController.saves==0&&a.config==before,"later bundle failure cannot partially save update-all");
        check(a.notices.stream().anyMatch(text->text.contains("原配置未替换")),"batch failure is explicit instead of false completion");
        a=activity(A);before=a.config;SourceController.saveFailure=true;CatPawUpdater.choose(a);a.worker.drain();
        check(a.config==before&&a.notices.stream().noneMatch(text->text.contains("刷新结果")),"failed persistence cannot show successful directory statistics");
        a=activity(A,B);CatPawUpdater.choose(a);chooser=a.dialog;a.privateMode=true;chooser.choice.click(chooser,0);
        check(a.worker.jobs.isEmpty(),"stale chooser cannot cross a private-profile switch");
        a=activity(A,B);CatPawUpdater.choose(a);chooser=a.dialog;a.prefs=(key,fallback)->fallback;chooser.choice.click(chooser,0);
        check(a.worker.jobs.isEmpty(),"stale chooser cannot cross a preference-store switch");
        a=activity(A,B);CatPawUpdater.choose(a);chooser=a.dialog;a.configStore=new ConfigStore(a.directory);chooser.choice.click(chooser,0);
        check(a.worker.jobs.isEmpty(),"stale chooser cannot cross a config-store switch");
        a=activity(A,B);CatPawHost.addresses.put(A,"https://fixture.invalid/a.js");CatPawHost.addresses.put(B,"https://fixture.invalid/b.js");
        final MainActivity batchTarget=a;SourceController.onFetch=()->batchTarget.privateMode=true;
        CatPawUpdater.choose(a);chooser=a.dialog;chooser.choice.click(chooser,0);a.worker.drain();
        check(SourceController.fetches==1&&SourceController.saves==0,"profile change during update-all stops remaining remote requests before saving");
        a=activity(A);final MainActivity noticeTarget=a;SourceController.onSave=()->noticeTarget.privateMode=true;
        CatPawUpdater.choose(a);a.worker.drain();
        check(a.notices.stream().noneMatch(text->text.contains("刷新结果")),"completion dialog cannot leak into a switched profile while persistence finishes");
        System.out.println("ALL PASS CatPawUpdaterFlowChecks: "+checks+"; synthetic local flow, no device/network");
    }
}
