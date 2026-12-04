package android.os;
import java.util.*;
public class Handler {
    public static final List<Runnable> QUEUE=new ArrayList<Runnable>();
    public Handler(){} public Handler(Looper ignored){}
    public boolean post(Runnable task){synchronized(QUEUE){QUEUE.add(task);QUEUE.notifyAll();}return true;}
    public void removeCallbacks(Runnable task){synchronized(QUEUE){QUEUE.remove(task);}}
    public static int pending(){synchronized(QUEUE){return QUEUE.size();}}
    public static void drain(){for(;;){Runnable task;synchronized(QUEUE){if(QUEUE.isEmpty())return;task=QUEUE.remove(0);}task.run();}}
}
