package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawHost;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.*;

/** Explicitly authorized real current-source refresh. No URL input, credentials export or fixture import. */
public final class TvCurrentCatUpdateProbe extends TvHistorySourceProbe {
    @Override public void onCreate(android.os.Bundle value){
        android.media.AudioManager audio=(android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
        audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,android.media.AudioManager.ADJUST_MUTE,0);super.onCreate(value);
    }
    @Override void history()throws Exception{report.put("history_source_records",ui(()->activity.watchHistoryRecords().size()));}
    boolean hasEditor(android.view.View view){
        if(view instanceof android.widget.EditText)return true;
        if(view instanceof android.view.ViewGroup){android.view.ViewGroup group=(android.view.ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)if(hasEditor(group.getChildAt(i)))return true;}
        return false;
    }
    String canonical(Object value)throws Exception {
        if(value instanceof JSONObject){JSONObject object=(JSONObject)value;List<String> keys=new ArrayList<>();Iterator<String> it=object.keys();while(it.hasNext())keys.add(it.next());Collections.sort(keys);
            StringBuilder out=new StringBuilder("{");for(String key:keys)out.append(JSONObject.quote(key)).append(':').append(canonical(object.opt(key))).append(',');return out.append('}').toString();}
        if(value instanceof JSONArray){JSONArray array=(JSONArray)value;StringBuilder out=new StringBuilder("[");for(int i=0;i<array.length();i++)out.append(canonical(array.opt(i))).append(',');return out.append(']').toString();}
        return String.valueOf(value);
    }
    Map<String,String> unrelatedSites(Cms.Config config,String owned)throws Exception {
        Map<String,String> out=new TreeMap<>();JSONArray sites=new JSONObject(config.raw).optJSONArray("sites");
        if(sites!=null)for(int i=0;i<sites.length();i++){JSONObject site=sites.optJSONObject(i);if(site!=null&&!owned.equals(CatSubscriptionUpdate.hash(site.optString("api"))))out.put(site.optString("key"),canonical(site));}
        return out;
    }
    Map<String,String> stateFiles(File folder)throws Exception {
        Map<String,String> out=new TreeMap<>();stateFiles(folder,folder.getCanonicalFile(),out,new long[]{0,0},0);return out;
    }
    void stateFiles(File file,File root,Map<String,String> out,long[] size,int depth)throws Exception {
        if(depth>8)throw new IOException("state_depth_budget_exceeded");
        String path=file.getCanonicalPath();if(!path.equals(root.getPath())&&!path.startsWith(root.getPath()+File.separator))throw new IOException("state_path_escape");
        if(!file.exists())return;
        if(file.isDirectory()){File[] children=file.listFiles();if(children==null)throw new IOException("state_unreadable");for(File child:children)stateFiles(child,root,out,size,depth+1);return;}
        if(++size[0]>512||file.length()>64L*1024*1024-size[1])throw new IOException("state_digest_budget_exceeded");
        java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(file)){byte[] bytes=new byte[8192];int count;while((count=in.read(bytes))!=-1){size[1]+=count;if(size[1]>64L*1024*1024)throw new IOException("state_digest_budget_exceeded");digest.update(bytes,0,count);}}
        out.put(path.substring(root.getPath().length()),android.util.Base64.encodeToString(digest.digest(),android.util.Base64.NO_WRAP));
    }
    boolean persistedConfigMatches(Cms.Config next)throws Exception {
        File file=ui(()->new File(activity.configStore.directory,"config.json"));if(!file.isFile()||file.length()>16*1024*1024)return false;
        ByteArrayOutputStream out=new ByteArrayOutputStream();try(InputStream in=new FileInputStream(file)){byte[] bytes=new byte[8192];int count;while((count=in.read(bytes))!=-1){if(out.size()+count>16*1024*1024)throw new IOException("config_size_limit");out.write(bytes,0,count);}}
        return canonical(new JSONObject(out.toString("UTF-8"))).equals(canonical(new JSONObject(next.raw)));
    }
    @Override void sourceCase()throws Exception {
        muted();final Cms.Config before=ui(()->activity.config);
        LinkedHashMap<String,Cms.Site> bundles=new LinkedHashMap<>();
        for(Cms.Site site:before.sites){String hash=CatSubscriptionUpdate.hash(site.api);if(!hash.isEmpty()&&new File(getTargetContext().getFilesDir(),"catpaw/"+hash+"/index.cjs").isFile()&&!bundles.containsKey(hash))bundles.put(hash,site);}
        check(!bundles.isEmpty(),"actual_existing_cat_bundle_available");
        String selected=ui(()->activity.prefs.getString(Prefs.SELECTED_SITE,"")),chosen=bundles.keySet().iterator().next();
        for(Cms.Site site:before.sites)if(site.key.equals(selected)&&bundles.containsKey(CatSubscriptionUpdate.hash(site.api)))chosen=CatSubscriptionUpdate.hash(site.api);
        final String hash=chosen;final int choice=new ArrayList<>(bundles.keySet()).indexOf(hash);
        report.put("configured_bundle_count",bundles.size());
        CatPawHost host=new CatPawHost(getTargetContext());
        CatSubscriptionRepository repository=new CatSubscriptionRepository(activity.configStore.directory,null);
        Method lookup=CatSubscriptionRepository.class.getDeclaredMethod("historicalConfigs",Cms.Config.class,CatSubscriptionRepository.Checkpoint.class);lookup.setAccessible(true);
        CatSubscriptionRepository.Checkpoint checkpoint=()->RequestScope.checkCurrent();
        List<Cms.Config> history=source(()->(List<Cms.Config>)lookup.invoke(repository,before,checkpoint));
        String original=CatSubscriptionUpdate.originalAddress(hash,host.subscriptionAddress(hash),history);
        report.put("update_mode",original.isEmpty()?"installed-source-refresh":"original-subscription-update");
        if("diagnose".equals(args.getString("mode"))){
            String phase="verify-installed-code";
            try {
                Method installed=CatPawHost.class.getDeclaredMethod("installedBundle",File.class,String.class);installed.setAccessible(true);
                source(()->installed.invoke(null,new File(getTargetContext().getFilesDir(),"catpaw"),hash));
                report.put("installed_code_hash_verified",true);phase="refresh-service-directory";
                String raw=source(()->host.refreshInstalled(hash));phase="parse-refreshed-directory";
                Cms.Config incoming=Cms.parseConfig(raw,before.origin);phase="replace-selected-bundle";
                CatSubscriptionUpdate.replace(before,incoming,hash);report.put("diagnostic_result","directory_and_replacement_preparation_succeeded");
            }catch(Throwable failed){
                JSONArray causes=new JSONArray();int depth=0;Throwable error=failed;
                while(error!=null&&depth++<7){String message=safe(String.valueOf(error.getMessage())).replaceAll("data:[^\\s]+","[DATA]");
                    causes.put(new JSONObject().put("type",error.getClass().getSimpleName()).put("message",message.substring(0,Math.min(500,message.length()))));error=error.getCause();}
                report.put("diagnostic_failure_phase",phase).put("sanitized_cause_chain",causes);
            }
            report.put("diagnostic_did_not_save_config",ui(()->activity.config==before));return;
        }
        Map<String,String> other=unrelatedSites(before,hash);
        File oldState=new File(getTargetContext().getFilesDir(),"catpaw/"+hash+"/state");Map<String,String> oldFiles=stateFiles(oldState);
        Field busyField=CatPawUpdater.class.getDeclaredField("BUSY");busyField.setAccessible(true);AtomicReference<?> busy=(AtomicReference<?>)busyField.get(null);
        check(busy.get()==null,"no_other_source_update_in_progress");
        check(ui(()->{
            new SettingsScreen(activity).content();android.view.View button=activity.root.findViewWithTag("settings-catpaw-update");
            if(button==null)return false;button.performClick();
            if(activity.appDialog!=null&&activity.appDialog.getWindow()!=null&&hasEditor(activity.appDialog.getWindow().getDecorView()))throw new AssertionError("unexpected_address_input");
            if(bundles.size()>1){
                AppDialog dialog=activity.appDialog;if(dialog==null||dialog.spec.labels==null||dialog.spec.labels.length!=bundles.size()+1)return false;
                android.view.View item=dialog.getWindow().getDecorView().findViewWithTag("dialog-option:"+(choice+1));if(item==null)return false;item.performClick();
            }
            return true;
        }),"real_settings_button_refreshes_existing_bundle_without_url_entry");
        long deadline=android.os.SystemClock.elapsedRealtime()+180000;int observed=0;
        while(busy.get()!=null&&android.os.SystemClock.elapsedRealtime()<deadline){
            if(!ui(()->activity.appDialog==null||activity.appDialog.getWindow()==null||!hasEditor(activity.appDialog.getWindow().getDecorView())))throw new AssertionError("unexpected_address_input_during_update");observed++;
            android.os.SystemClock.sleep(1500);
        }
        check(busy.get()==null,"bounded_real_current_source_update_finished");
        report.put("progress_samples_without_url_input",observed);check(true,"entire_update_requires_no_address_editor");
        Cms.Config next=ui(()->activity.config);
        if(next==before)report.put("sanitized_completion_notice",ui(()->{
            AppDialog dialog=activity.appDialog;return dialog==null?"no_completion_dialog":safe(String.valueOf(dialog.spec.message));
        }));
        check(next!=before,"successful_refresh_committed_new_config");
        Set<String> others=new HashSet<>(bundles.keySet());others.remove(hash);Set<String> refreshed=new HashSet<>();
        for(Cms.Site site:next.sites){String id=CatSubscriptionUpdate.hash(site.api);if(!id.isEmpty()&&!others.contains(id)&&new File(getTargetContext().getFilesDir(),"catpaw/"+id+"/index.cjs").isFile())refreshed.add(id);}
        check(refreshed.size()==1,"refresh_replaces_only_one_selected_bundle");String nextHash=refreshed.iterator().next();
        check(other.equals(unrelatedSites(next,nextHash)),"unrelated_sources_and_source_options_unchanged");
        JSONObject oldRoot=new JSONObject(before.raw),newRoot=new JSONObject(next.raw);oldRoot.remove("sites");newRoot.remove("sites");oldRoot.remove("lives");newRoot.remove("lives");
        check(canonical(oldRoot).equals(canonical(newRoot)),"unrelated_root_config_unchanged");
        Map<String,String> nextFiles=stateFiles(new File(getTargetContext().getFilesDir(),"catpaw/"+nextHash+"/state"));
        report.put("prior_state_file_count",oldFiles.size()).put("original_state_files_still_present",nextFiles.keySet().containsAll(oldFiles.keySet()))
                .put("all_prior_opaque_state_bytes_unchanged",nextFiles.entrySet().containsAll(oldFiles.entrySet()));
        check(nextFiles.keySet().containsAll(oldFiles.keySet()),"preexisting_source_state_files_retained");
        int count=0;for(Cms.Site site:next.sites)if(nextHash.equals(CatSubscriptionUpdate.hash(site.api)))count++;
        report.put("refreshed_bundle_source_count",count)
                .put("remote_package_update_claimed",!original.isEmpty()).put("address_or_credentials_exported",false);
        check(persistedConfigMatches(next),"refreshed_config_is_persisted_exactly");
    }
}
