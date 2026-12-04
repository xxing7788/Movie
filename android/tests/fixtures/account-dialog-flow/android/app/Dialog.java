package android.app;
import android.content.DialogInterface;
import android.view.Window;
public class Dialog implements DialogInterface {
    final Window window=new Window();boolean showing;OnDismissListener dismiss;
    public Dialog(Activity activity){} public void show(){showing=true;}
    public boolean isShowing(){return showing;} public Window getWindow(){return window;}
    public void setOnDismissListener(OnDismissListener listener){dismiss=listener;}
    public void dismiss(){showing=false;window.getDecorView().detach();if(dismiss!=null)dismiss.onDismiss(this);}
}
