package com.pilipala.marcomovie;

import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 迅雷云盘登录面板：手机号 + 短信验证码，成功后回调。 */
final class ThunderLogin {
    private ThunderLogin() {}

    static void show(MainActivity a, Runnable onLoggedIn) {
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(a, 4);
        box.setPadding(pad, dp(a, 8), pad, 0);

        TextView hint = a.text("登录后磁力可交给迅雷云端解析，不必等 P2P 做种。", 13, MainActivity.MUTED);
        box.addView(hint);

        final EditText phone = field(a, "手机号", InputType.TYPE_CLASS_PHONE);
        final TextView status = a.text("", 13, MainActivity.MUTED);
        status.setPadding(0, dp(a, 8), 0, 0);
        // 改一个字就把上一次的结果清掉：否则「请输入正确的 11 位手机号」会一直挂在
        // 屏幕上，号码已经补全了看着还像没生效。
        phone.addTextChangedListener(clearStatusOnEdit(status));

        final EditText code = field(a, "短信验证码", InputType.TYPE_CLASS_NUMBER);
        code.addTextChangedListener(clearStatusOnEdit(status));

        // 用 a.button 而不是裸 Button：它的焦点态会反白，遥控器选中时看得见。
        // 之前用裸 Button 自绘背景，焦点落在按钮上却没有任何视觉变化，看着像「选不中」。
        final boolean[] sending = new boolean[1];
        final Button[] sendRef = new Button[1];
        final Button send =
                action(
                        a,
                        "发送验证码",
                        "thunder-send-sms",
                        0x33ffffff,
                        () -> {
                            if (sending[0]) return;
                            final Button btn = sendRef[0];
                            sending[0] = true;
                            btn.setText("正在发送…");
                            status.setTextColor(MainActivity.MUTED);
                            status.setText("正在向迅雷请求短信验证码…");
                            ThunderCloud.sendSms(
                                    a,
                                    phone.getText().toString(),
                                    (ok, message, extra) -> {
                                        sending[0] = false;
                                        btn.setText(ok ? "重新发送" : "发送验证码");
                                        status.setTextColor(ok ? 0xFF12B76A : 0xFFD92D20);
                                        status.setText(message);
                                        if (ok) code.requestFocus();
                                    });
                        });
        sendRef[0] = send;

        final boolean[] verifying = new boolean[1];
        final Button[] loginRef = new Button[1];
        final Button login =
                action(
                        a,
                        "登录",
                        "thunder-login",
                        0xFF175CD3,
                        () -> {
                            if (verifying[0]) return;
                            final Button btn = loginRef[0];
                            verifying[0] = true;
                            btn.setText("正在登录…");
                            status.setTextColor(MainActivity.MUTED);
                            status.setText("正在校验验证码…");
                            ThunderCloud.verifySms(
                                    a,
                                    code.getText().toString(),
                                    (ok, message, extra) -> {
                                        verifying[0] = false;
                                        btn.setText("登录");
                                        status.setTextColor(ok ? 0xFF12B76A : 0xFFD92D20);
                                        status.setText(
                                                ok
                                                        ? "登录成功"
                                                                + (extra.isEmpty()
                                                                        ? ""
                                                                        : "（" + extra + "）")
                                                        : message);
                                        if (ok) {
                                            a.notice("迅雷云盘已登录");
                                            if (onLoggedIn != null)
                                                a.ui.postDelayed(onLoggedIn, 600L);
                                        }
                                    });
                        });
        loginRef[0] = login;

        box.addView(phone);
        box.addView(send);
        box.addView(code);
        box.addView(login);
        box.addView(status);

        // 焦点顺序写死：手机号 → 发送验证码 → 验证码 → 登录。
        // EditText 默认会把上下键吃掉用来挪光标，遥控器就再也走不出去。
        link(phone, null, send);
        link(code, send, login);
        phone.setNextFocusDownId(send.getId());
        send.setNextFocusUpId(phone.getId());
        send.setNextFocusDownId(code.getId());
        code.setNextFocusUpId(send.getId());
        code.setNextFocusDownId(login.getId());
        login.setNextFocusUpId(code.getId());

        new AppDialog.Builder(a)
                .setTitle("迅雷云盘登录")
                .setView(box)
                .setWide(true)
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 上下键把焦点交给相邻控件，而不是在输入框里挪光标。 */
    private static void link(final EditText input, final View up, final View down) {
        input.setOnKeyListener(
                (v, keyCode, event) -> {
                    if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && down != null) {
                        return down.requestFocus();
                    }
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP && up != null) {
                        return up.requestFocus();
                    }
                    return false;
                });
    }

    /** 带焦点反白的按钮：选中时整块变白、文字转深色。 */
    private static Button action(
            MainActivity a, String label, String key, final int normal, Runnable action) {
        Button button = a.button(label, key, action);
        button.setId(View.generateViewId());
        button.setFocusableInTouchMode(true);
        button.setOnFocusChangeListener(
                (v, focused) ->
                        FocusMotion.style(
                                a,
                                button,
                                focused,
                                normal,
                                MainActivity.WHITE,
                                12,
                                MainActivity.WHITE,
                                MainActivity.DARK,
                                false,
                                1.02f));
        // 先按未选中态画一遍，否则首个焦点事件到来前还是 a.button 的默认底色。
        FocusMotion.style(
                a,
                button,
                false,
                normal,
                MainActivity.WHITE,
                12,
                MainActivity.WHITE,
                MainActivity.DARK,
                false,
                1.02f);
        return button;
    }

    /** 输入变化时清空状态行，避免旧提示压着新输入误导用户。 */
    private static android.text.TextWatcher clearStatusOnEdit(final TextView status) {
        return new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            public void afterTextChanged(android.text.Editable s) {
                if (status.getText().length() > 0) {
                    status.setTextColor(MainActivity.MUTED);
                    status.setText("");
                }
            }
        };
    }

    private static EditText field(MainActivity a, String hint, int type) {
        EditText input = new EditText(a);
        input.setId(View.generateViewId());
        input.setSingleLine(true);
        // 触摸模式下也必须可聚焦：否则遥控器方向键的焦点搜索会把输入框整块跳过
        input.setFocusableInTouchMode(true);
        input.setTextSize(16);
        input.setTextColor(MainActivity.WHITE);
        input.setHintTextColor(MainActivity.MUTED);
        input.setHint(hint);
        input.setInputType(type);
        input.setPadding(dp(a, 16), dp(a, 10), dp(a, 16), dp(a, 10));
        input.setBackground(a.bg(0x33000000, 12));
        UiCompat.setDefaultFocusHighlightEnabled(input, false);
        input.setOnFocusChangeListener(
                (v, focused) ->
                        FocusMotion.style(
                                a,
                                input,
                                focused,
                                0x33000000,
                                0x40FFFFFF,
                                12,
                                MainActivity.WHITE,
                                MainActivity.WHITE,
                                true,
                                1.0f));
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 50));
        lp.topMargin = dp(a, 10);
        input.setLayoutParams(lp);
        return input;
    }

    private static int dp(MainActivity a, int value) {
        return Math.round(value * a.getResources().getDisplayMetrics().density);
    }
}
