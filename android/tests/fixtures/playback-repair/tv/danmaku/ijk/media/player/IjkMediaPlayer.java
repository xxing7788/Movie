package tv.danmaku.ijk.media.player;
import java.util.*; import android.os.Looper;
public final class IjkMediaPlayer {
 public static final int OPT_CATEGORY_PLAYER=4, OPT_CATEGORY_FORMAT=1;
 public interface Prepared {void call(IjkMediaPlayer p);} public interface Completion {void call(IjkMediaPlayer p);}
 public interface Size {void call(IjkMediaPlayer p,int w,int h,int sar,int dar);}
 public interface Error {boolean call(IjkMediaPlayer p,int what,int extra);}
 public interface Seek {void call(IjkMediaPlayer p);} public interface Info {boolean call(IjkMediaPlayer p,int what,int extra);}
 public static IjkMediaPlayer last; public Prepared prepared; public Completion completed; public Size size; public Error error; public Seek seek; public Info info;
 public final List<Integer> seeks=new ArrayList<>(); public final Map<String,Long> options=new HashMap<>();
 public long position,duration=100000; public int releaseCount; public boolean playing;
 public IjkMediaPlayer(){checkMain();last=this;}
 static void checkMain(){if(Looper.myLooper()!=Looper.getMainLooper()) throw new AssertionError("native access off owner looper");}
 public void setOption(int c,String k,long v){checkMain();options.put(k,v);}
 public void setOnPreparedListener(Prepared l){checkMain();prepared=l;} public void setOnCompletionListener(Completion l){checkMain();completed=l;}
 public void setOnVideoSizeChangedListener(Size l){checkMain();size=l;} public void setOnErrorListener(Error l){checkMain();error=l;}
 public void setOnSeekCompleteListener(Seek l){checkMain();seek=l;} public void setOnInfoListener(Info l){checkMain();info=l;}
 public void setDataSource(String u,Map<String,String> h)throws java.io.IOException {checkMain();if(u.equals("bad"))throw new java.io.IOException("bad input");}
 public void setSurface(android.view.Surface s){checkMain();} public void prepareAsync(){checkMain();} public void start(){checkMain();playing=true;}
 public void pause(){checkMain();playing=false;} public void stop(){checkMain();playing=false;} public void seekTo(long t){checkMain();seeks.add((int)t);}
 public boolean isPlaying(){checkMain();return playing;} public long getCurrentPosition(){checkMain();return position;} public long getDuration(){checkMain();return duration;}
 public int getVideoWidth(){checkMain();return 1920;} public int getVideoHeight(){checkMain();return 1080;} public int getAudioSessionId(){checkMain();return 1;}
 public void setSpeed(float s){checkMain();} public float getSpeed(float d){checkMain();return d;} public void setLooping(boolean b){checkMain();}
 public void release(){checkMain();releaseCount++;}
}