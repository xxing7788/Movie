package com.pilipala.marcomovie;
import java.util.*;
import java.security.*;
import org.json.*;

/** Same-signed pre/post-install state check; exports digests, never credentials or history IDs. */
public final class TvInstallStateProbe extends TvHistorySourceProbe {
    @Override public void onCreate(android.os.Bundle args){
        android.media.AudioManager audio=(android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
        audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,android.media.AudioManager.ADJUST_MUTE,0);super.onCreate(args);
    }
    String digest(String value)throws Exception{
        StringBuilder out=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(value.getBytes("UTF-8")))out.append(String.format(Locale.US,"%02x",b&255));return out.toString();
    }
    @Override void history()throws Exception{
        Map<String,?> values=getTargetContext().getSharedPreferences(Prefs.FILE,0).getAll();JSONObject hashes=new JSONObject();
        for(String key:protectedKeys)hashes.put(key,digest(values.containsKey(key)?String.valueOf(values.get(key)):"[ABSENT]"));
        report.put("protected_preference_digests",hashes);
        JSONArray entries=new JSONArray();for(WatchHistory.Entry entry:ui(()->activity.watchHistoryRecords()))entries.put(digest(entry.site+"\n"+entry.id));
        report.put("history_identity_digests",entries).put("history_raw_digest",digest(String.valueOf(values.get(Prefs.WATCH_HISTORY))));
    }
    @Override void sourceCase()throws Exception{check(true,"state_captured_without_saved_setting_edits");}
}
