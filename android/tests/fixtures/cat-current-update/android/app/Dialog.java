package android.app;
public class Dialog {
    public boolean showing;
    public void show(){showing=true;}
    public void dismiss(){showing=false;}
    public void setCancelable(boolean value){}
    public void setCanceledOnTouchOutside(boolean value){}
}
