package com.pilipala.marcomovie;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Minimal in-memory Android/config doubles for executing the real CatPawUpdater control flow. */
class MainActivity {
    final File directory;
    final Worker worker=new Worker(); final Ui ui=new Ui();
    final List<String> toasts=new ArrayList<>(),notices=new ArrayList<>();
    Cms.Config config;String configOrigin="";boolean privateMode,destroyed;Object player;
    android.content.SharedPreferences prefs=(key,fallback)->fallback;
    ConfigStore configStore;AppDialog dialog;
    MainActivity(File dir){directory=dir;configStore=new ConfigStore(dir);}
    File getFilesDir(){return directory;}
    void toast(String message){toasts.add(message);}void notice(String message){notices.add(message);}
    boolean isDestroyed(){return destroyed;}boolean isFinishing(){return false;}
    String message(Exception failure){return failure.getMessage();}
}
class Worker {
    final Queue<Runnable> jobs=new ArrayDeque<>();
    void execute(Runnable job){jobs.add(job);}
    void drain(){int count=0;while(!jobs.isEmpty()){if(count++>20)throw new AssertionError("unbounded update loop");jobs.remove().run();}}
}
class Ui {void post(Runnable job){job.run();}}
class ConfigStore {final File directory;long seq;ConfigStore(File dir){directory=dir;}long latestWriteSeq(){return seq;}}
class Prefs {static final String SELECTED_SITE="selected";}
class Cms {
    static class Site {String api,name,key;Site(String hash){api="catpaw://"+hash+"/api/site";name=key=hash;}}
    static class Config {final List<Site> sites=new ArrayList<>();String origin="",raw="before";}
    static Config parsed;
    static Config parseConfig(String raw,String origin){return parsed;}
    static boolean isHttp(String value){return value!=null&&(value.startsWith("http://")||value.startsWith("https://"));}
}
class CatSubscriptionUpdate {
    static String hash(String api){return java.net.URI.create(api).getHost();}
    static String originalAddress(String hash,String remembered,Collection<Cms.Config> saved){return Cms.isHttp(remembered)?remembered:"";}
    static String replace(Cms.Config before,Cms.Config incoming,String hash){return "next";}
    static class Summary {int before,after;String describe(){return "片源："+before+" → "+after+" 个；新增 0，配置变更 0，移除 0";}}
    static Summary summarize(Cms.Config before,Cms.Config after,Collection<String> oldHashes,Collection<String> newHashes){
        Summary result=new Summary();for(Cms.Site site:before.sites)if(oldHashes.contains(hash(site.api)))result.before++;
        for(Cms.Site site:after.sites)if(newHashes.contains(hash(site.api)))result.after++;return result;
    }
}
class ConfigLibrary {
    static class Entry {String origin;}
    ConfigLibrary(File dir){}List<Entry> entries(){return Collections.emptyList();}String raw(Entry entry){return "";}
}
class SubscriptionMerge {static String preferredSite(Cms.Config incoming){return "preferred";}}
class SourceController {
    static int fetches,saves;static String address,hash;static boolean fail,saveFailure;static String failHash;static Runnable onFetch,onSave;
    static String fetchImport(Object context,String value,String previous)throws Exception {
        fetches++;address=value;hash=previous;if(fail||previous.equals(failHash))throw new IOException("synthetic download failure");if(onFetch!=null)onFetch.run();return "incoming";
    }
    static String importOrigin(String value){return value;}
    static Future<Boolean> saveConfig(MainActivity a,Cms.Config next,String origin,String preferred){saves++;if(!saveFailure)a.config=next;if(onSave!=null)onSave.run();return CompletableFuture.completedFuture(!saveFailure);}
    static void reset(){fetches=saves=0;address=hash=failHash=null;fail=saveFailure=false;onFetch=onSave=null;}
}
class AppDialog extends android.app.Dialog {
    interface Choice {void click(android.app.Dialog dialog,int index);}
    String title,message;String[] items;Choice choice;
    static class Builder {
        final MainActivity a;final AppDialog d=new AppDialog();Builder(MainActivity a){this.a=a;}
        Builder setTitle(String title){d.title=title;return this;}Builder setMessage(String text){d.message=text;return this;}
        Builder wrapChoices(){return this;}Builder setItems(String[] items,Choice choice){d.items=items;d.choice=choice;return this;}
        AppDialog create(){a.dialog=d;return d;}AppDialog show(){AppDialog value=create();value.show();return value;}
    }
}
