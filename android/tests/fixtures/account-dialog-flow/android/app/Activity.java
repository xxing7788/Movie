package android.app;
import android.content.SharedPreferences;
import java.util.*;
public class Activity {
    public boolean finishing,destroyed;
    public final Map<String,MemoryPrefs> stores=new HashMap<String,MemoryPrefs>();
    public boolean isFinishing(){return finishing;} public boolean isDestroyed(){return destroyed;}
    public void runOnUiThread(Runnable task){new android.os.Handler().post(task);}
    public SharedPreferences getSharedPreferences(String key,int flags){MemoryPrefs p=stores.get(key);if(p==null){p=new MemoryPrefs();stores.put(key,p);}return p;}
    public static class MemoryPrefs implements SharedPreferences {
        public final Map<String,String> values=new HashMap<String,String>();public boolean writable=true;public int commits;
        public String getString(String key,String fallback){return values.containsKey(key)?values.get(key):fallback;}
        public Editor edit(){return new Editor(){final Map<String,String> pending=new HashMap<String,String>();public Editor putString(String k,String v){pending.put(k,v);return this;}
            public boolean commit(){commits++;if(writable)values.putAll(pending);return writable;} public void apply(){values.putAll(pending);}};}
    }
}
