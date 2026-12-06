package com.pilipala.marcomovie;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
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
        box.addView(phone);

        final TextView status = a.text("", 13, MainActivity.MUTED);
        status.setPadding(0, dp(a, 6), 0, 0);
        // 改一个字就把上一次的结果清掉：否则「请输入正确的 11 位手机号」会一直挂在
        // 屏幕上，号码已经补全了看着还像没生效。
        phone.addTextChangedListener(clearStatusOnEdit(status));

        Button send = pill(a, "发送验证码", false);
        send.setOnClickListener(
                v -> {
                    send.setEnabled(false);
                    status.setTextColor(MainActivity.MUTED);
                    status.setText("正在发送…");
                    ThunderCloud.sendSms(
                            a,
                            phone.getText().toString(),
                            (ok, message, extra) -> {
                                send.setEnabled(true);
                                status.setTextColor(ok ? 0xFF12B76A : 0xFFD92D20);
                                status.setText(message);
                            });
                });
        box.addView(send);

        final EditText code = field(a, "短信验证码", InputType.TYPE_CLASS_NUMBER);
        code.addTextChangedListener(clearStatusOnEdit(status));
        box.addView(code);

        Button login = pill(a, "登录", true);
        login.setOnClickListener(
                v -> {
                    login.setEnabled(false);
                    status.setTextColor(MainActivity.MUTED);
                    status.setText("正在登录…");
                    ThunderCloud.verifySms(
                            a,
                            code.getText().toString(),
                            (ok, message, extra) -> {
                                login.setEnabled(true);
                                status.setTextColor(ok ? 0xFF12B76A : 0xFFD92D20);
                                status.setText(ok ? "登录成功" + (extra.isEmpty() ? "" : "（" + extra + "）") : message);
                                if (ok) {
                                    a.notice("迅雷云盘已登录");
                                    if (onLoggedIn != null) a.ui.postDelayed(onLoggedIn, 600L);
                                }
                            });
                });
        box.addView(login);
        box.addView(status);

        new AppDialog.Builder(a)
                .setTitle("迅雷云盘登录")
                .setView(box)
                .setWide(true)
                .setNegativeButton("关闭", null)
                .show();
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
        input.setSingleLine(true);
        input.setTextSize(16);
        input.setTextColor(MainActivity.WHITE);
        input.setHintTextColor(MainActivity.MUTED);
        input.setHint(hint);
        input.setInputType(type);
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 48));
        lp.topMargin = dp(a, 10);
        input.setLayoutParams(lp);
        return input;
    }

    private static Button pill(MainActivity a, String label, boolean primary) {
        Button button = new Button(a);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(primary ? Color.WHITE : MainActivity.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(a, 10));
        bg.setColor(primary ? 0xFF175CD3 : 0x22FFFFFF);
        button.setBackground(bg);
        button.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 44));
        lp.topMargin = dp(a, 10);
        button.setLayoutParams(lp);
        button.setPadding(0, 0, 0, 0);
        return button;
    }

    private static int dp(MainActivity a, int value) {
        return Math.round(value * a.getResources().getDisplayMetrics().density);
    }
}
