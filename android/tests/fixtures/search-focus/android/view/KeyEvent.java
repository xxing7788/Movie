package android.view;

public class KeyEvent {
    public static final int ACTION_DOWN = 0, ACTION_UP = 1;
    public static final int KEYCODE_DPAD_DOWN = 20, KEYCODE_DPAD_UP = 19, KEYCODE_DPAD_CENTER = 23;
    private final int action;
    public KeyEvent(int action) { this.action = action; }
    public int getAction() { return action; }
}
