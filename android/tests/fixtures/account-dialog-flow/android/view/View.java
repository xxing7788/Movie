package android.view;
import java.util.*;
public class View {
    public static final int VISIBLE=0;
    public interface OnClickListener {void onClick(View view);}
    public interface OnAttachStateChangeListener {void onViewAttachedToWindow(View view);void onViewDetachedFromWindow(View view);}
    final List<OnAttachStateChangeListener> listeners=new ArrayList<OnAttachStateChangeListener>();
    public void addOnAttachStateChangeListener(OnAttachStateChangeListener listener){listeners.add(listener);}
    public void removeOnAttachStateChangeListener(OnAttachStateChangeListener listener){listeners.remove(listener);}
    public void detach(){for(OnAttachStateChangeListener listener:new ArrayList<OnAttachStateChangeListener>(listeners))listener.onViewDetachedFromWindow(this);}
}
