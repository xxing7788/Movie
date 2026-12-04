package android.widget;
public class Button extends TextView {
    public boolean enabled=true;android.view.View.OnClickListener click;
    public void setEnabled(boolean enabled){this.enabled=enabled;}
    public void setOnClickListener(android.view.View.OnClickListener listener){click=listener;}
    public void performClick(){if(enabled&&click!=null)click.onClick(this);}
}
