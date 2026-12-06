package com.pilipala.marcomovie;

import android.app.Dialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.pilipala.catpaw.CatPawHost;

/**
 * Native TV front door for cloud-drive sign-in.
 *
 * <p>Jumping straight into the plugin's web console is what made netdisk login feel
 * incomprehensible: the page is a desktop settings screen with no "what do I do next". This
 * screen keeps the same visual language as {@link AccountPanel} and answers the three questions
 * up front — which drive, what the phone has to do, and where playback resumes — before handing
 * over to the (app-chrome) web page for the actual QR scan.
 */
final class NetdiskLoginScreen {

    /** key, display name, matching line names shown under the name. */
    private static final String[][] DRIVES = {
        {"quark", "夸克网盘", "夸父智1 · 夸克4K"},
        {"uc", "UC网盘", "优汐智1 · UC4K"},
        {"baidu", "百度网盘", "嘟嘟无限2 · 百度原画"},
        {"ali", "阿里云盘", "阿狸原画 · 阿里4K"},
        {"thunder", "迅雷云盘", "手机号 + 短信验证码"},
    };

    private static final int GOLD_TEXT = 0xffffd479;
    private static final int OK_BG = 0x2630d158, OK_TEXT = 0xff4ade80;

    private NetdiskLoginScreen() {}

    static void open(MainActivity a, String focusDriveKey) {
        open(a, null, focusDriveKey, null);
    }

    static void open(MainActivity a, String focusDriveKey, Runnable onDone) {
        open(a, null, focusDriveKey, onDone);
    }

    /**
     * @param site explicit CatPaw bundle to open; null falls back to the shared config centre
     * @param focusDriveKey drive key to highlight (may be null)
     * @param onDone run after the login page closes, so callers can retry the failed line
     */
    static void open(
            final MainActivity a,
            final Cms.Site site,
            final String focusDriveKey,
            final Runnable onDone) {
        if (a == null) return;
        final Cms.Site target = site != null ? site : CatPawSettings.contentSite(a);
        if (target == null) {
            a.notice("未找到 CatPaw 订阅，请先在「片源」里导入订阅");
            return;
        }
        final java.util.Set<String> logged = loggedDrives(a, target);

        final Dialog dialog = new Dialog(a);
        if (dialog.getWindow() != null) {
            dialog.getWindow().getDecorView().setTag("app-dialog");
        }

        LinearLayout panel = a.vertical();
        panel.setPadding(a.dp(24), a.dp(20), a.dp(24), a.dp(16));
        // Same liquid-glass material as AppDialog, so the wizard reads as part of the app
        // instead of a flat black sheet dropped on top of the TV UI.
        GlassCard.apply(a, panel, 24);

        // ---- header ----
        LinearLayout headRow = a.row();
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleCol = a.vertical();
        TextView heading = a.text("网盘登录", 22, MainActivity.WHITE);
        heading.setTypeface(null, Typeface.BOLD);
        titleCol.addView(heading);
        TextView note =
                a.text(
                        "多数网盘用手机扫码授权；迅雷云盘用手机号 + 短信验证码登录。",
                        12.5f,
                        MainActivity.MUTED);
        note.setPadding(0, a.dp(2), 0, 0);
        titleCol.addView(note);
        headRow.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView countBadge =
                a.text(
                        logged.isEmpty() ? "尚未登录" : logged.size() + " 个已登录",
                        12f,
                        logged.isEmpty() ? GOLD_TEXT : OK_TEXT);
        countBadge.setBackground(a.bg(logged.isEmpty() ? 0x26ffc24b : OK_BG, 999));
        countBadge.setPadding(a.dp(12), a.dp(5), a.dp(12), a.dp(5));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
        badgeLp.leftMargin = a.dp(12);
        headRow.addView(countBadge, badgeLp);
        panel.addView(headRow, new LinearLayout.LayoutParams(-1, -2));
        a.gap(panel, 12);

        // ---- three plain-Chinese steps ----
        LinearLayout steps = a.vertical();
        steps.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10));
        steps.setBackground(a.bg(0x14ffffff, 14));
        String[] lines = {
            "① 选择下面的网盘，按提示登录",
            "② 手机扫码确认；迅雷则填写短信验证码",
            "③ 登录成功会自动保存并重试播放",
        };
        for (int i = 0; i < lines.length; i++) {
            TextView step = a.text(lines[i], 12.5f, i == 0 ? MainActivity.WHITE : MainActivity.MUTED);
            step.setLineSpacing(a.dp(2), 1f);
            if (i > 0) step.setPadding(0, a.dp(3), 0, 0);
            steps.addView(step, new LinearLayout.LayoutParams(-1, -2));
        }
        panel.addView(steps, new LinearLayout.LayoutParams(-1, -2));
        a.gap(panel, 12);

        // ---- 2x2 drive cards, same shape/colour logic as the account panel ----
        Button firstCard = null;
        final java.util.Map<String, Button> cards = new java.util.HashMap<>();
        for (int rowIdx = 0; rowIdx < DRIVES.length; rowIdx += 2) {
            LinearLayout gridRow = a.row();
            gridRow.setClipChildren(false);
            for (int col = 0; col < 2; col++) {
                int idx = rowIdx + col;
                if (idx >= DRIVES.length) break;
                final String key = DRIVES[idx][0];
                final String name = DRIVES[idx][1];
                final String lineNames = DRIVES[idx][2];
                final boolean ok =
                        logged.contains(key)
                                || ("thunder".equals(key) && ThunderCloud.isLoggedIn(a));

                final Button card =
                        a.button(
                                "",
                                "netdisk-login:" + key,
                                () -> {
                                    dialog.dismiss();
                                    if ("thunder".equals(key)) {
                                        // 迅雷的设备码扫码页已下线，改用手机号 + 短信验证码
                                        ThunderLogin.show(a, onDone);
                                    } else {
                                        CatPawSettings.openDriveLogin(a, key, target, onDone);
                                    }
                                });
                applyCardState(a, card, key, name, lineNames, ok, key.equals(focusDriveKey));
                cards.put(key, card);
                card.setTextSize(14f);
                card.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                card.setSingleLine(false);
                card.setMaxLines(2);
                card.setAllCaps(false);
                card.setLineSpacing(a.dp(3), 1f);
                card.setPadding(a.dp(16), a.dp(9), a.dp(16), a.dp(9));
                UiCompat.setDefaultFocusHighlightEnabled(card, false);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, a.dp(70), 1f);
                if (col == 0) lp.rightMargin = a.dp(10);
                lp.bottomMargin = a.dp(10);
                gridRow.addView(card, lp);
                if (firstCard == null) firstCard = card;
            }
            panel.addView(gridRow, new LinearLayout.LayoutParams(-1, -2));
        }

        // ---- footer: advanced entry + close ----
        LinearLayout footer = a.row();
        Button advanced =
                a.navButton(
                        "更多设置 · CatPaw 配置中心",
                        "netdisk-login-advanced",
                        () -> {
                            dialog.dismiss();
                            CatPawSettings.openWeb(a, null, target, onDone, "/website/");
                        });
        advanced.setTextSize(12.5f);
        footer.addView(advanced, new LinearLayout.LayoutParams(-2, a.dp(38)));
        View spacer = new View(a);
        footer.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        Button close = a.navButton("返回", "netdisk-login-close", dialog::dismiss);
        footer.addView(close, new LinearLayout.LayoutParams(a.dp(110), a.dp(38)));
        panel.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        dialog.setContentView(panel);
        dialog.show();
        final Window window = dialog.getWindow();
        int panelW = Math.min(a.dp(660), a.windowWidth() - a.dp(72));
        if (window != null) {
            window.getDecorView().setTag("app-dialog");
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setLayout(panelW, WindowManager.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.dimAmount = .58f;
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setAttributes(lp);
        }
        final Button initialFocus = firstCard;
        panel.post(
                () -> {
                    if (!a.reduced) {
                        panel.setScaleX(.95f);
                        panel.setScaleY(.95f);
                        panel.setAlpha(0);
                        panel.animate()
                                .scaleX(1)
                                .scaleY(1)
                                .alpha(1)
                                .setDuration(160)
                                .setInterpolator(new DecelerateInterpolator())
                                .start();
                    }
                    View focus =
                            focusDriveKey == null
                                    ? null
                                    : panel.findViewWithTag("netdisk-login:" + focusDriveKey);
                    if (focus == null) focus = initialFocus;
                    if (focus != null) focus.requestFocus();
                });

        // The statuses painted above come from cached prefs and the legacy state file; the
        // bundle's own credential store is the authority, so query it off-thread and repaint
        // the cards in place instead of blocking the UI thread on a local HTTP round-trip.
        final long revision = AccountPanel.loginRevision();
        final TvSearchContext context = new TvSearchContext(a.config, a.privateMode, a.engineEpoch);
        final java.util.List<Cms.Site> targets = new java.util.ArrayList<>(CatPawSettings.loginTargets(a, target));
        a.worker.execute(
                () -> {
                    final DriveLoginProbe live = liveDrives(a, targets);
                    a.ui.post(
                            () -> {
                                if (!dialog.isShowing() || revision != AccountPanel.loginRevision()
                                        || !context.matches(a.config, a.privateMode, a.engineEpoch)) return;
                                for (String[] drive : DRIVES) {
                                    if ("thunder".equals(drive[0])) {
                                        Button card = cards.get(drive[0]);
                                        if (card != null)
                                            applyCardState(
                                                    a,
                                                    card,
                                                    drive[0],
                                                    drive[1],
                                                    drive[2],
                                                    ThunderCloud.isLoggedIn(a),
                                                    drive[0].equals(focusDriveKey));
                                        continue;
                                    }
                                    Boolean observed = live.loggedIn(drive[0]);
                                    if (observed == null) {
                                        Button card = cards.get(drive[0]);
                                        if (card != null) card.setText(drive[1] + "\n状态待确认 · 可重新扫码");
                                        continue;
                                    }
                                    boolean ok = observed;
                                    if (ok != logged.contains(drive[0]))
                                        AccountPanel.setDriveLoginState(a, drive[0], ok);
                                    Button card = cards.get(drive[0]);
                                    if (card != null)
                                        applyCardState(
                                                a,
                                                card,
                                                drive[0],
                                                drive[1],
                                                drive[2],
                                                ok,
                                                drive[0].equals(focusDriveKey));
                                }
                                boolean confirmed = live.complete() && live.confirmedCount() > 0;
                                countBadge.setText(!live.complete() ? "部分状态待确认"
                                        : confirmed ? live.confirmedCount() + " 个已登录" : "尚未登录");
                                countBadge.setTextColor(confirmed ? OK_TEXT : GOLD_TEXT);
                                countBadge.setBackground(a.bg(confirmed ? OK_BG : 0x26ffc24b, 999));
                            });
                });
    }

    /** Keep an unavailable store distinct from a successfully queried empty store. */
    private static DriveLoginProbe liveDrives(MainActivity a, java.util.List<Cms.Site> targets) {
        DriveLoginProbe set = new DriveLoginProbe();
        for (Cms.Site target : targets) {
            if (target == null || target.api == null || !target.api.startsWith("catpaw://")) continue;
            try {
                set.add(new CatPawHost(a).netdiskDrivesLiveOrNull(target.api));
            } catch (Throwable ignored) {
                set.add(null);
            }
        }
        return set;
    }

    /** Paints one drive card for a login state, reused for the async refresh. */
    private static void applyCardState(
            MainActivity a,
            Button card,
            String key,
            String name,
            String lineNames,
            boolean ok,
            boolean focused) {
        SpannableStringBuilder label = new SpannableStringBuilder();
        label.append(name);
        int statusStart = label.length();
        label.append("   ").append(ok ? "已登录" : "未登录");
        label.setSpan(
                new ForegroundColorSpan(ok ? OK_TEXT : GOLD_TEXT),
                statusStart,
                label.length(),
                SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.append("\n").append(lineNames);
        card.setText(label);
        final int normal = focused ? 0x26ffc24b : (ok ? OK_BG : 0x18ffffff);
        card.setBackground(a.bg(normal, 16));
        card.setTextColor(MainActivity.WHITE);
        card.setOnFocusChangeListener(
                (v, f) ->
                        FocusMotion.style(
                                a,
                                card,
                                f,
                                normal,
                                MainActivity.WHITE,
                                16,
                                MainActivity.WHITE,
                                MainActivity.DARK,
                                false,
                                1.015f));
    }

    /** Union of the bundle's own credential file and the app's legacy cookie probes. */
    private static java.util.Set<String> loggedDrives(MainActivity a, Cms.Site site) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        if (site != null && site.api != null && site.api.startsWith("catpaw://")) {
            try {
                set.addAll(new CatPawHost(a).netdiskDrives(site.api));
            } catch (Throwable ignored) {
            }
        }
        for (String[] drive : DRIVES)
            if (AccountPanel.isDriveLoggedIn(a, drive[0])) set.add(drive[0]);
        return set;
    }

    /** Convenience for callers that only know the drive's provider name from an error hint. */
    static String driveKeyFromText(String text) {
        if (text == null) return null;
        String value = text.toLowerCase(java.util.Locale.ROOT);
        if (value.contains("夸克") || value.contains("quark") || value.contains("夸父")) return "quark";
        if (value.contains("优汐") || value.contains("uc网盘") || value.contains("ucpan")) return "uc";
        if (value.contains("百度") || value.contains("baidu") || value.contains("嘟嘟"))
            return "baidu";
        if (value.contains("阿里") || value.contains("aliyun") || value.contains("阿狸")) return "ali";
        if (value.contains("迅雷") || value.contains("xunlei") || value.contains("雷鲸"))
            return "thunder";
        return null;
    }
}
