package android.view;

/** Test-only view double; no Android UI, device, network or production shadowing. */
public class View {
    public boolean shown = true, enabled = true, focusable = true, acceptFocus = true;
    public int requests;
    public boolean isShown() { return shown; }
    public boolean isEnabled() { return enabled; }
    public boolean isFocusable() { return focusable; }
    public boolean requestFocus() { requests++; return acceptFocus; }
}
