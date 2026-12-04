package com.pilipala.marcomovie;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.webkit.WebChromeClient;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import com.pilipala.catpaw.CatPawHost;

/**
 * Entry point for the bundle-owned CatPaw configuration page.
 *
 * <p>The page itself belongs to the plugin (it is the only place that can really sign a cloud
 * drive in), but its layout was designed for a desktop browser: dense, tiny and visually alien
 * on a 1080p TV. This class therefore hosts it inside the app's own chrome — a gold-accented
 * header with plain-Chinese instructions, a load progress line, and a footer whose primary
 * action closes the page and retries playback. Two injections run on every page load so the
 * remote stays usable: a focus ring plus D-pad navigation over links/buttons.
 */
final class CatPawSettings {

    static boolean available(MainActivity a) {
        if (a == null || a.config == null) return false;
        for (Cms.Site site : a.config.sites) if (site.api.startsWith("catpaw://")) return true;
        return false;
    }

    static void choose(MainActivity a) {
        java.util.LinkedHashMap<String, Cms.Site> bundles = new java.util.LinkedHashMap<>();
        if (a.config == null) return;
        for (Cms.Site site : a.config.sites)
            if (site.api.startsWith("catpaw://"))
                bundles.put(android.net.Uri.parse(site.api).getHost(), site);
        java.util.ArrayList<Cms.Site> sites = new java.util.ArrayList<>(bundles.values());
        if (sites.isEmpty()) return;
        if (sites.size() == 1) {
            open(a, sites.get(0));
            return;
        }
        String[] names = new String[sites.size()];
        for (int i = 0; i < names.length; i++) names[i] = sites.get(i).name;
        new AppDialog.Builder(a)
                .setTitle("选择 CatPaw 订阅")
                .wrapChoices()
                .setItems(names, (dialog, index) -> open(a, sites.get(index)))
                .show();
    }

    /**
     * The subscription whose page is the shared configuration centre. Bundles usually expose one
     * entry named "…配置…"; fall back to the first CatPaw subscription so a single-source setup
     * still opens something instead of silently doing nothing.
     */
    static Cms.Site configSite(MainActivity a) {
        if (a == null || a.config == null) return null;
        Cms.Site preferred = null;
        boolean preferredIsConfig = false;
        for (Cms.Site site : a.config.sites) {
            if (site == null || site.api == null || !site.api.startsWith("catpaw://")) continue;
            String name = site.name == null ? "" : site.name;
            boolean isConfig = name.contains("配置");
            if (preferred == null || (isConfig && !preferredIsConfig)) {
                preferred = site;
                preferredIsConfig = isConfig;
            }
        }
        return preferred;
    }

    /** Opens the full configuration centre (subscriptions, line order, cookies). */
    static void openConfigCenter(MainActivity a) {
        openConfigCenter(a, null);
    }

    static void openConfigCenter(MainActivity a, Runnable onDismiss) {
        openWeb(a, null, configSite(a), onDismiss, "/website/");
    }

    static void open(MainActivity a, Cms.Site site) {
        open(a, site, null);
    }

    static void open(MainActivity a, Cms.Site site, Runnable onDismiss) {
        openWeb(a, null, site, onDismiss, "/website/");
    }

    /**
     * Opens the QR login of the bundle that actually serves playback.
     *
     * <p>The shared "配置中心" bundle that used to be opened here only offers raw Cookie
     * text fields: it has no QR at all, which is why the wizard ended on a dead page. The
     * content bundle exposes the real flow on {@code /website/playback} — a "掃碼登入" button per
     * drive, backed by {@code /website/playback/login/start|poll} — so that is what we load and
     * what the injected script presses for the user.
     */
    static void openDriveLogin(MainActivity a, String driveKey, Cms.Site site, Runnable onDismiss) {
        // A failed playback line can belong to a different CatPaw bundle (same subscription,
        // different hash) whose plugin has no /website/playback.html route at all. Opening that
        // bundle is exactly what produced the "去登录 → 404" loop, so always use the bundle that
        // actually owns the QR page. The scanned credential is synced to every bundle below.
        Cms.Site target = contentSite(a);
        if (target == null) target = site;
        openWeb(a, driveKey, target, onDismiss, "/website/playback.html");
    }

    /** Distinct bundles a drive credential may need to reach, QR-capable one first. */
    static java.util.List<Cms.Site> loginTargets(MainActivity a, Cms.Site preferred) {
        java.util.LinkedHashMap<String, Cms.Site> byApi = new java.util.LinkedHashMap<>();
        Cms.Site main = contentSite(a);
        if (main != null && main.api != null) byApi.put(main.api, main);
        if (preferred != null && preferred.api != null && preferred.api.startsWith("catpaw://")) {
            byApi.put(preferred.api, preferred);
        }
        for (Cms.Site candidate : contentSites(a)) {
            if (candidate != null && candidate.api != null) byApi.put(candidate.api, candidate);
        }
        return new java.util.ArrayList<>(byApi.values());
    }

    /** APIs of every bundle that must receive a scanned credential. */
    private static java.util.List<String> targetApis(MainActivity a, Cms.Site preferred) {
        java.util.List<String> apis = new java.util.ArrayList<>();
        for (Cms.Site candidate : loginTargets(a, preferred)) {
            if (candidate != null && candidate.api != null) apis.add(candidate.api);
        }
        return apis;
    }

    /**
     * One-time repair for installs signed in before credential fan-out existed. Runs off the UI
     * thread at startup so playback sees the same credential in every bundle from the first tap.
     */
    static void syncCredentialsOnStartup(final MainActivity a) {
        if (a == null || !available(a)) return;
        final long loginRevision = AccountPanel.loginRevision();
        final TvSearchContext context = new TvSearchContext(a.config, a.privateMode, a.engineEpoch);
        final java.util.List<String> apis = targetApis(a, null);
        if (apis.isEmpty()) return;
        try {
            CatPawHost host = new CatPawHost(a);
            if (apis.size() >= 2) host.propagateDriveCredentials(apis);
            // A bundle with its own config makes dP skip the unified value; repair the state
            // files it actually reads at playback time as well.
            host.writeUnifiedCredentialFiles(apis);
            final java.util.Set<String> live = new java.util.LinkedHashSet<>();
            for (String api : apis) {
                try {
                    org.json.JSONObject cfg = new CatPawHost(a).panConfig(api);
                    if (cfg == null) {
                        AppLog.w("CatPawSettings", "live config null for " + api);
                    } else {
                        org.json.JSONObject quark = cfg.optJSONObject("quark");
                        int len = quark == null ? 0 : quark.optString("cookie", "").trim().length();
                        AppLog.w(
                                "CatPawSettings",
                                "live config " + api + " keys=" + cfg.keys() + " quarkCookieLen=" + len);
                    }
                    live.addAll(new CatPawHost(a).netdiskDrivesLive(api));
                } catch (Throwable ignored) {
                }
            }
            a.ui.post(
                    () -> {
                        if (loginRevision != AccountPanel.loginRevision()
                                || !context.matches(a.config, a.privateMode, a.engineEpoch)) return;
                        for (String key : new String[] {"quark", "uc", "baidu", "ali", "y115"}) {
                            if (live.contains(key)) AccountPanel.setDriveLoginState(a, key, true);
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    /**
     * CatPaw bundles that serve content, i.e. everything except the shared config app.
     *
     * <p>One subscription exposes dozens of sites that all share a single bundle (and a single
     * credential store), so they are grouped by bundle hash rather than by site name. The main
     * content bundle is the one carrying the most sites — that is the bundle whose lines the user
     * actually plays, and therefore the one whose cookie has to be filled in.
     */
    static java.util.List<Cms.Site> contentSites(MainActivity a) {
        if (a == null || a.config == null) return new java.util.ArrayList<>();
        java.util.LinkedHashMap<String, Cms.Site> rep = new java.util.LinkedHashMap<>();
        for (Cms.Site site : a.config.sites) {
            if (site == null || site.api == null || !site.api.startsWith("catpaw://")) continue;
            if (isConfigApp(site)) continue;
            String hash = android.net.Uri.parse(site.api).getHost();
            if (hash != null && !rep.containsKey(hash)) rep.put(hash, site);
        }
        // Config order, not "biggest bundle": the subscription the user actually plays from is
        // the one listed first, and only that bundle carries the playback/QR routes we need.
        return new java.util.ArrayList<>(rep.values());
    }

    static Cms.Site contentSite(MainActivity a) {
        java.util.List<Cms.Site> sites = contentSites(a);
        return sites.isEmpty() ? configSite(a) : sites.get(0);
    }

    private static boolean isConfigApp(Cms.Site site) {
        String api = site.api == null ? "" : site.api.toLowerCase(java.util.Locale.ROOT);
        String key = site.key == null ? "" : site.key.toLowerCase(java.util.Locale.ROOT);
        String name = site.name == null ? "" : site.name;
        return api.contains("mydrive")
                || api.contains("configcenter")
                || api.contains("localconfig")
                || api.contains("panconfig")
                || api.contains("wexconfig")
                || api.contains("wexokconfig")
                || key.contains("configcenter")
                || key.contains("panconfig")
                || key.contains("wexconfig")
                || name.contains("我的云盘")
                || name.contains("配置中心");
    }

    /** Human label for a drive key, used in the header and instruction line. */
    static String driveLabel(String driveKey) {
        if (driveKey == null) return "";
        switch (driveKey) {
            case "quark":
                return "夸克网盘";
            case "uc":
                return "UC网盘";
            case "baidu":
                return "百度网盘";
            case "ali":
                return "阿里云盘";
            default:
                return "";
        }
    }

    /**
     * Opens the bundle page in the app-styled shell. {@code driveKey} only tunes the wording and
     * the auto-scroll target; {@code onDismiss} runs once the page closes so callers can re-resolve
     * the failed playback line.
     */
    static void openWeb(
            final MainActivity a,
            final String driveKey,
            final Cms.Site site,
            final Runnable onDismiss,
            final String path) {
        if (a == null || site == null || site.api == null) {
            if (a != null) a.notice("未找到 CatPaw 订阅，请先在「片源」里导入订阅");
            return;
        }
        String label = driveLabel(driveKey);
        // A toast, never the blocking notice dialog: that dialog sits *behind* this page and
        // pops back up after the user closes it.
        a.toast(label.isEmpty() ? "正在打开 CatPaw 配置中心" : "正在打开" + label + "登录页");
        a.worker.execute(
                () -> {
                    try {
                        String address = new CatPawHost(a).settings(site.api);
                        a.ui.post(
                                () -> {
                                    if (a.isFinishing() || a.isDestroyed()) return;
                                    showWeb(a, address, driveKey, site, onDismiss, path);
                                });
                    } catch (Exception failure) {
                        AppLog.w("CatPawSettings", "settings() failed", failure);
                        a.ui.post(() -> a.notice("无法打开本机配置，请确认 CatPaw 订阅已成功导入"));
                    }
                });
    }

    private static void showWeb(
            final MainActivity a,
            final String address,
            final String driveKey,
            final Cms.Site site,
            final Runnable onDismiss,
            final String path) {
        final String label = driveLabel(driveKey);
        final android.net.Uri entry = android.net.Uri.parse(address);
        final String origin = entry.getScheme() + "://" + entry.getAuthority();
        final Dialog dialog = new Dialog(a);
        if (dialog.getWindow() != null) {
            dialog.getWindow().getDecorView().setTag("app-dialog");
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(MainActivity.DARK));
        }

        LinearLayout page = a.vertical();
        page.setBackgroundColor(MainActivity.DARK);
        page.setPadding(a.dp(20), a.dp(14), a.dp(20), a.dp(12));

        // ---- header: back pill + title/instruction column + step badge ----
        LinearLayout head = a.row();
        Button back = a.navButton("‹ 返回", "catpaw-settings-back", dialog::dismiss);
        head.addView(back);

        LinearLayout titleCol = a.vertical();
        LinearLayout.LayoutParams titleLp =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.leftMargin = a.dp(14);
        String title = label.isEmpty() ? "网盘登录 · CatPaw" : "登录" + label;
        TextView heading = a.text(title, 18, MainActivity.WHITE);
        heading.setTypeface(null, Typeface.BOLD);
        heading.setSingleLine(true);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleCol.addView(heading);
        String subtitle =
                label.isEmpty()
                        ? "在页面里找到对应网盘，用手机扫码完成授权"
                        : label + "的二维码会自动出现，用手机扫一下即可";
        TextView note = a.text(subtitle, 12f, MainActivity.MUTED);
        note.setSingleLine(true);
        note.setEllipsize(android.text.TextUtils.TruncateAt.END);
        note.setPadding(0, a.dp(2), 0, 0);
        titleCol.addView(note);
        head.addView(titleCol, titleLp);

        TextView badge = a.text("① 扫码   ② 完成", 11.5f, 0xffffd479);
        badge.setBackground(a.bg(0x26ffc24b, 999));
        badge.setPadding(a.dp(12), a.dp(5), a.dp(12), a.dp(5));
        LinearLayout.LayoutParams badgeLp =
                new LinearLayout.LayoutParams(-2, LinearLayout.LayoutParams.WRAP_CONTENT);
        badgeLp.leftMargin = a.dp(12);
        head.addView(badge, badgeLp);
        page.addView(head, new LinearLayout.LayoutParams(-1, -2));

        // ---- thin gold load line ----
        final ProgressBar progress = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgress(0);
        progress.setIndeterminate(false);
        progress.setProgressTintList(ColorStateList.valueOf(0xffffc24b));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(0x1fffffff));
        LinearLayout.LayoutParams barLp =
                new LinearLayout.LayoutParams(-1, Math.max(a.dp(2), 2));
        barLp.topMargin = a.dp(10);
        page.addView(progress, barLp);

        // ---- the plugin page itself, framed like an in-app panel ----
        FrameLayout stage = new FrameLayout(a);
        stage.setBackground(a.bg(0xff14161b, 16));
        stage.setClipToOutline(true);
        stage.setOutlineProvider(
                new android.view.ViewOutlineProvider() {
                    @Override
                    public void getOutline(android.view.View v, android.graphics.Outline outline) {
                        outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), a.dp(16));
                    }
                });

        final TextView[] tipRef = new TextView[1];
        // The /authorize/<token> URL handed out by settings() is single-use: reloading it returns
        // 404. Every "reload" therefore has to ask for a fresh one instead of replaying history.
        final boolean[] routed = {false};
        final int[] reopens = {0};
        final Runnable[] reopen = new Runnable[1];
        final WebView web;
        try {
            web = new WebView(a);
            WebSettings settings = web.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(false);
            // Desktop-designed page on a 10-foot screen: nudge text up without reflowing layout.
            settings.setTextZoom(132);
            web.setBackgroundColor(0xff14161b);
            web.setFocusable(true);
            web.setFocusableInTouchMode(true);
            web.setWebChromeClient(
                    new WebChromeClient() {
                        @Override
                        public void onProgressChanged(WebView view, int newProgress) {
                            progress.setProgress(newProgress);
                            progress.setVisibility(newProgress >= 100 ? android.view.View.GONE
                                    : android.view.View.VISIBLE);
                        }
                    });
            web.setWebViewClient(
                    new WebViewClient() {
                        @Override
                        public boolean shouldOverrideUrlLoading(WebView view, String url) {
                            String scheme = android.net.Uri.parse(url).getScheme();
                            return !"https".equals(scheme) && !"http".equals(scheme);
                        }

                        @Override
                        public void onPageFinished(WebView view, String url) {
                            // settings() returns a one-shot /authorize/<token> URL whose only job
                            // is to plant the session cookie. As soon as it has loaded we jump to
                            // the page that matters, instead of dumping the user on the plugin's
                            // desktop home screen (which is what made this feel unreadable).
                            if (!routed[0]) {
                                routed[0] = true;
                                String want = origin + path;
                                if (!url.startsWith(want)) {
                                    view.loadUrl(want);
                                    return;
                                }
                            }
                            progress.setVisibility(android.view.View.GONE);
                            injectTvSkin(view, driveKey, path);
                        }

                        @Override
                        public void onReceivedError(
                                WebView view, int errorCode, String description, String failingUrl) {
                            // A transport failure while the local node server warms up must not
                            // strand the user on a grey webview: ask for a fresh session instead.
                            if (failingUrl != null && failingUrl.startsWith(origin)) {
                                AppLog.w(
                                        "CatPawSettings",
                                        "web error " + errorCode + " on " + failingUrl);
                                if (reopen[0] != null) reopen[0].run();
                            }
                        }
                    });
            web.addJavascriptInterface(
                    new JsBridge(
                            a,
                            dialog,
                            tipRef,
                            site.api,
                            targetApis(a, site),
                            driveKey,
                            reopen,
                            onDismiss != null),
                    "MarcoLogin");
            reopen[0] =
                    () -> {
                        if (reopens[0] >= 6) {
                            a.toast("本机配置服务没有响应，请退出重试");
                            return;
                        }
                        reopens[0]++;
                        a.worker.execute(
                                () -> {
                                    try {
                                        String fresh = new CatPawHost(a).settings(site.api);
                                        a.ui.post(
                                                () -> {
                                                    if (a.isFinishing() || a.isDestroyed()) return;
                                                    routed[0] = false;
                                                    web.loadUrl(fresh);
                                                });
                                    } catch (Throwable failure) {
                                        AppLog.w("CatPawSettings", "reopen failed", failure);
                                    }
                                });
                    };
        } catch (Throwable unavailable) {
            AppLog.w("CatPawSettings", "System WebView unavailable", unavailable);
            a.notice("当前系统缺少 WebView 组件，无法打开本机网页配置");
            return;
        }
        stage.addView(web, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams stageLp =
                new LinearLayout.LayoutParams(-1, 0, 1f);
        stageLp.topMargin = a.dp(10);
        page.addView(stage, stageLp);

        // ---- footer: instruction + reload + primary "done" action ----
        LinearLayout foot = a.row();
        TextView tip =
                a.text(
                        driveKey == null
                                ? "遥控器：方向键移动 · 确定键点击 · 返回键关闭"
                                : "正在打开扫码页…",
                        11.5f,
                        driveKey == null ? MainActivity.MUTED : 0xffffd479);
        tipRef[0] = tip;
        tip.setSingleLine(true);
        tip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        foot.addView(tip, new LinearLayout.LayoutParams(0, -2, 1f));

        Button reload =
                a.navButton(
                        "重新加载",
                        "catpaw-settings-reload",
                        () -> {
                            // Never web.reload(): that replays the single-use /authorize URL.
                            if (reopen[0] != null) reopen[0].run();
                        });
        LinearLayout.LayoutParams reloadLp = new LinearLayout.LayoutParams(-2, -2);
        reloadLp.leftMargin = a.dp(10);
        foot.addView(reload, reloadLp);

        Button done =
                a.button(
                        "已完成 · 重新加载线路",
                        "catpaw-settings-done",
                        dialog::dismiss);
        done.setTextColor(0xff231a05);
        done.setTextSize(13.5f);
        done.setSingleLine(true);
        done.setPadding(a.dp(16), a.dp(6), a.dp(16), a.dp(6));
        done.setMinHeight(a.dp(38));
        done.setMinimumHeight(a.dp(38));
        done.setBackground(a.bg(0xffffc24b, 19));
        done.setOnFocusChangeListener(
                (v, f) ->
                        FocusMotion.style(
                                a,
                                done,
                                f,
                                0xffffc24b,
                                MainActivity.WHITE,
                                19,
                                0xff231a05,
                                MainActivity.DARK,
                                false,
                                1.02f));
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(-2, -2);
        doneLp.leftMargin = a.dp(10);
        foot.addView(done, doneLp);
        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(-1, -2);
        footLp.topMargin = a.dp(12);
        page.addView(foot, footLp);

        dialog.setContentView(page);
        dialog.setOnDismissListener(
                d -> {
                    web.stopLoading();
                    web.loadUrl("about:blank");
                    web.destroy();
                    if (onDismiss != null && !a.isFinishing() && !a.isDestroyed()) onDismiss.run();
                });
        // BACK closes the page outright: the login panel is a single view, and "go back one
        // history step" would silently strand the user inside the plugin's own navigation.
        dialog.setOnKeyListener(
                (d, keyCode, event) -> {
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_DOWN) {
                        d.dismiss();
                        return true;
                    }
                    return false;
                });
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().setLayout(-1, -1);
        web.loadUrl(address);
        // Arrows/OK belong to the page (D-pad shim), BACK and the gold button leave it.
        web.requestFocus();
    }

    /**
     * Injects the TV layer into a bundle page.
     *
     * <p>Four things happen here, all of them on every load:
     * <ul>
     *   <li>the bundle's own dark theme, a gold focus ring and geometric D-pad navigation, because
     *       the page was built for a desktop browser;
     *   <li>Traditional Chinese is folded to Simplified as the page paints, since a TV viewer has
     *       no way to change the bundle's locale and "掃碼確認" reads as a foreign language;
     *   <li>for a drive, the page's own "掃碼登入" button is pressed for the user, the QR is
     *       enlarged, and the scan result is mirrored to native code so the cookie survives even
     *       if the page's own save POST never completes;
     *   <li>the single-use {@code /authorize/…} URL is rewritten out of the address bar so a page
     *       reload cannot turn into a 404.
     * </ul>
     */
    private static void injectTvSkin(WebView web, String driveKey, String path) {
        String[] lines = {
            "(function(){",
            "try{",
            "var D=DRIVEKEY,PATH=WANTPATH,ID='marco-tv-skin';",
            "function say(m){try{if(window.MarcoLogin)MarcoLogin.status(m);}catch(e){}}",
            "var body=document.body?document.body.innerText||'':'';",
            "if(body.indexOf('not found')>0&&body.indexOf('statusCode')>0){try{MarcoLogin.broken();}catch(e){}return;}",
            "try{if(location.pathname!==PATH){history.replaceState({},'',PATH);}}catch(e){}",
            "if(!document.getElementById(ID)){",
            "var st=document.createElement('style');st.id=ID;",
            "st.textContent='*:focus{outline:3px solid #ffc24b !important;outline-offset:2px;border-radius:8px}'+'#qrBox svg,#qrBox img,#qrBox canvas,.yt-qr-box svg,.yt-qr-box img,.yt-qr-box canvas{width:300px !important;height:auto !important;background:#fff;border-radius:12px;padding:8px}'+'#qrLoginDialog{width:470px !important;max-width:92vw !important;max-height:92vh !important;border-radius:20px !important;padding:12px !important}'+'#qrLoginDialog .dialog-title{display:none !important}'+'#qrLoginDialog .dialog-actions{margin-top:8px !important}'+'#qrLoginDialog::backdrop{background:rgba(3,5,9,.78)}'+'.pb-login-row .btn{min-height:44px}';",
            "document.documentElement.appendChild(st);}",
            "if(!window.__marcoSimp){",
            "window.__marcoSimp=1;",
            "var T={\"掃\":\"扫\",\"碼\":\"码\",\"確\":\"确\",\"認\":\"认\",\"載\":\"载\",\"網\":\"网\",\"盤\":\"盘\",\"設\":\"设\",\"統\":\"统\",\"憑\":\"凭\",\"據\":\"据\",\"儲\":\"储\",\"應\":\"应\",\"啟\":\"启\",\"讀\":\"读\",\"連\":\"连\",\"線\":\"线\",\"選\":\"选\",\"擇\":\"择\",\"開\":\"开\",\"關\":\"关\",\"閉\":\"闭\",\"戶\":\"户\",\"帳\":\"账\",\"號\":\"号\",\"驗\":\"验\",\"證\":\"证\",\"過\":\"过\",\"請\":\"请\",\"電\":\"电\",\"視\":\"视\",\"瀏\":\"浏\",\"覽\":\"览\",\"圖\":\"图\",\"檔\":\"档\",\"資\":\"资\",\"夾\":\"夹\",\"備\":\"备\",\"頁\":\"页\",\"張\":\"张\",\"貼\":\"贴\",\"複\":\"复\",\"製\":\"制\",\"燒\":\"烧\",\"錄\":\"录\",\"頻\":\"频\",\"劇\":\"剧\",\"綜\":\"综\",\"藝\":\"艺\",\"動\":\"动\",\"簡\":\"简\",\"體\":\"体\",\"轉\":\"转\",\"換\":\"换\",\"顯\":\"显\",\"隱\":\"隐\",\"風\":\"风\",\"聲\":\"声\",\"語\":\"语\",\"時\":\"时\",\"間\":\"间\",\"區\":\"区\",\"國\":\"国\",\"際\":\"际\",\"測\":\"测\",\"試\":\"试\",\"偵\":\"侦\",\"錯\":\"错\",\"誤\":\"误\",\"異\":\"异\",\"敗\":\"败\",\"鐘\":\"钟\",\"個\":\"个\",\"這\":\"这\",\"們\":\"们\",\"謝\":\"谢\",\"對\":\"对\",\"馬\":\"马\",\"務\":\"务\",\"員\":\"员\",\"傳\":\"传\",\"輸\":\"输\",\"級\":\"级\",\"給\":\"给\",\"還\":\"还\",\"樣\":\"样\",\"與\":\"与\",\"專\":\"专\",\"業\":\"业\",\"塊\":\"块\",\"價\":\"价\",\"錢\":\"钱\",\"買\":\"买\",\"賣\":\"卖\",\"費\":\"费\",\"單\":\"单\",\"雙\":\"双\",\"種\":\"种\",\"總\":\"总\",\"數\":\"数\",\"類\":\"类\",\"點\":\"点\",\"擊\":\"击\",\"鍵\":\"键\",\"劃\":\"划\",\"刪\":\"删\",\"執\":\"执\",\"運\":\"运\",\"離\":\"离\",\"寬\":\"宽\",\"緩\":\"缓\",\"衝\":\"冲\",\"預\":\"预\",\"撥\":\"拨\",\"螢\":\"萤\",\"顏\":\"颜\",\"畫\":\"画\",\"質\":\"质\",\"響\":\"响\",\"說\":\"说\",\"讓\":\"让\",\"準\":\"准\",\"為\":\"为\",\"從\":\"从\",\"會\":\"会\",\"後\":\"后\",\"來\":\"来\",\"裡\":\"里\",\"兒\":\"儿\",\"嗎\":\"吗\",\"麼\":\"么\",\"適\":\"适\",\"於\":\"于\",\"並\":\"并\",\"萬\":\"万\",\"佈\":\"布\",\"週\":\"周\",\"遊\":\"游\",\"佔\":\"占\",\"掛\":\"挂\",\"採\":\"采\",\"檢\":\"检\",\"權\":\"权\",\"歡\":\"欢\",\"歷\":\"历\",\"沒\":\"没\",\"況\":\"况\",\"淨\":\"净\",\"溫\":\"温\",\"滿\":\"满\",\"漸\":\"渐\",\"熱\":\"热\",\"燈\":\"灯\",\"營\":\"营\",\"爭\":\"争\",\"牆\":\"墙\",\"獨\":\"独\",\"獲\":\"获\",\"現\":\"现\",\"環\":\"环\",\"產\":\"产\",\"發\":\"发\",\"盡\":\"尽\",\"監\":\"监\",\"蓋\":\"盖\",\"眾\":\"众\",\"稅\":\"税\",\"穩\":\"稳\",\"競\":\"竞\",\"筆\":\"笔\",\"節\":\"节\",\"範\":\"范\",\"築\":\"筑\",\"簽\":\"签\",\"籃\":\"篮\",\"糧\":\"粮\",\"糾\":\"纠\",\"紀\":\"纪\",\"約\":\"约\",\"紅\":\"红\",\"純\":\"纯\",\"紙\":\"纸\",\"緊\":\"紧\",\"練\":\"练\",\"組\":\"组\",\"細\":\"细\",\"終\":\"终\",\"結\":\"结\",\"絕\":\"绝\",\"絲\":\"丝\",\"經\":\"经\",\"綠\":\"绿\",\"編\":\"编\",\"績\":\"绩\",\"織\":\"织\",\"續\":\"续\",\"罰\":\"罚\",\"義\":\"义\",\"習\":\"习\",\"聯\":\"联\",\"聽\":\"听\",\"腦\":\"脑\",\"腳\":\"脚\",\"臉\":\"脸\",\"舊\":\"旧\",\"華\":\"华\",\"葉\":\"叶\",\"藥\":\"药\",\"處\":\"处\",\"蟲\":\"虫\",\"術\":\"术\",\"衛\":\"卫\",\"補\":\"补\",\"裝\":\"装\",\"規\":\"规\",\"親\":\"亲\",\"覺\":\"觉\",\"觀\":\"观\",\"計\":\"计\",\"訂\":\"订\",\"討\":\"讨\",\"記\":\"记\",\"訓\":\"训\",\"許\":\"许\",\"訪\":\"访\",\"評\":\"评\",\"詞\":\"词\",\"話\":\"话\",\"詳\":\"详\",\"誠\":\"诚\",\"誰\":\"谁\",\"課\":\"课\",\"調\":\"调\",\"談\":\"谈\",\"論\":\"论\",\"諾\":\"诺\",\"講\":\"讲\",\"識\":\"识\",\"議\":\"议\",\"護\":\"护\",\"變\":\"变\",\"讚\":\"赞\",\"豐\":\"丰\",\"貝\":\"贝\",\"負\":\"负\",\"財\":\"财\",\"貢\":\"贡\",\"貧\":\"贫\",\"貨\":\"货\",\"貴\":\"贵\",\"貸\":\"贷\",\"賓\":\"宾\",\"賞\":\"赏\",\"賠\":\"赔\",\"購\":\"购\",\"賽\":\"赛\",\"贏\":\"赢\",\"趕\":\"赶\",\"車\":\"车\",\"軟\":\"软\",\"較\":\"较\",\"輔\":\"辅\",\"輕\":\"轻\",\"輛\":\"辆\",\"輪\":\"轮\",\"辦\":\"办\",\"農\":\"农\",\"遷\":\"迁\",\"遺\":\"遗\",\"邁\":\"迈\",\"邊\":\"边\",\"郵\":\"邮\",\"鄉\":\"乡\",\"醫\":\"医\",\"釋\":\"释\",\"針\":\"针\",\"銀\":\"银\",\"鋼\":\"钢\",\"鎖\":\"锁\",\"鏡\":\"镜\",\"鐵\":\"铁\",\"長\":\"长\",\"門\":\"门\",\"閒\":\"闲\",\"陣\":\"阵\",\"階\":\"阶\",\"隨\":\"随\",\"險\":\"险\",\"難\":\"难\",\"霧\":\"雾\",\"靈\":\"灵\",\"靜\":\"静\",\"頂\":\"顶\",\"項\":\"项\",\"順\":\"顺\",\"須\":\"须\",\"頓\":\"顿\",\"領\":\"领\",\"頭\":\"头\",\"顆\":\"颗\",\"題\":\"题\",\"額\":\"额\",\"願\":\"愿\",\"顧\":\"顾\",\"飛\":\"飞\",\"飯\":\"饭\",\"飲\":\"饮\",\"飾\":\"饰\",\"養\":\"养\",\"餘\":\"余\",\"館\":\"馆\",\"駕\":\"驾\",\"驚\":\"惊\",\"髮\":\"发\",\"鬥\":\"斗\",\"魚\":\"鱼\",\"鳥\":\"鸟\",\"麗\":\"丽\",\"麥\":\"麦\",\"黃\":\"黄\",\"黨\":\"党\",\"龍\":\"龙\",\"歲\":\"岁\",\"樂\":\"乐\",\"標\":\"标\",\"殺\":\"杀\",\"氣\":\"气\",\"決\":\"决\",\"淚\":\"泪\",\"湯\":\"汤\",\"澤\":\"泽\",\"濃\":\"浓\",\"煙\":\"烟\",\"礎\":\"础\",\"禮\":\"礼\",\"禍\":\"祸\",\"窮\":\"穷\",\"籤\":\"签\",\"籠\":\"笼\",\"緒\":\"绪\",\"繞\":\"绕\",\"纏\":\"缠\",\"罷\":\"罢\",\"脅\":\"胁\",\"艙\":\"舱\",\"蓮\":\"莲\",\"薑\":\"姜\",\"蘭\":\"兰\",\"褲\":\"裤\",\"諮\":\"咨\",\"諸\":\"诸\",\"謀\":\"谋\",\"謠\":\"谣\",\"譜\":\"谱\",\"豬\":\"猪\",\"貓\":\"猫\",\"販\":\"贩\",\"貪\":\"贪\",\"責\":\"责\",\"賜\":\"赐\",\"賭\":\"赌\",\"贈\":\"赠\",\"贊\":\"赞\",\"趨\":\"趋\",\"軌\":\"轨\",\"軍\":\"军\",\"輝\":\"辉\",\"輩\":\"辈\",\"轟\":\"轰\",\"辭\":\"辞\",\"遙\":\"遥\",\"邏\":\"逻\",\"醜\":\"丑\",\"鈴\":\"铃\",\"鉛\":\"铅\",\"銅\":\"铜\",\"鋪\":\"铺\",\"錶\":\"表\",\"錦\":\"锦\",\"鍾\":\"钟\",\"鑑\":\"鉴\",\"鳳\":\"凤\",\"鴻\":\"鸿\",\"鶴\":\"鹤\",\"麵\":\"面\",\"導\":\"导\",\"優\":\"优\",\"雲\":\"云\",\"闔\":\"阖\",\"籤\":\"签\",\"闆\":\"板\",\"週\":\"周\",\"瞭\":\"了\",\"裡\":\"里\",\"鬆\":\"松\",\"鬱\":\"郁\",\"乾\":\"干\",\"儘\":\"尽\",\"嚮\":\"向\",\"纔\":\"才\",\"昇\":\"升\",\"佈\":\"布\",\"採\":\"采\",\"慾\":\"欲\",\"讚\":\"赞\",\"囉\":\"啰\",\"檯\":\"台\",\"颱\":\"台\",\"颳\":\"刮\",\"瀰\":\"弥\",\"鹼\":\"碱\",\"鹹\":\"咸\",\"繭\":\"茧\",\"癢\":\"痒\",\"癡\":\"痴\",\"蹺\":\"跷\",\"躥\":\"窜\",\"釐\":\"厘\"};",
            "function simp(x){var o='',i,c;for(i=0;i<x.length;i++){c=x.charAt(i);o+=T[c]||c;}",
            "// Taiwan/HK wording differs by vocabulary, not by glyph: fold those too so the TV",
            "// never shows 登入/雲盘/網盤 even though every character is shared with Simplified.",
            "var W=[['登入','登录'],['登錄','登录'],['掃碼','扫码'],['二維碼','二维码'],",
            "['網盤','网盘'],['雲盘','云盘'],['雲盤','云盘'],['阿里雲','阿里云'],",
            "['儲存','储存'],['優先','优先'],['快捷導航','快捷导航'],",
            "['切換','切换'],['展開','展开'],['帳號','账号'],",
            "['憑證','凭证'],['憑據','凭据'],['設定','设定'],['網絡','网络']];",
            "for(i=0;i<W.length;i++){if(o.indexOf(W[i][0])>=0)o=o.split(W[i][0]).join(W[i][1]);}",
            "return o;}",
            "function walk(n){",
            "if(n.nodeType===3){var v=simp(n.nodeValue||'');if(v!==n.nodeValue)n.nodeValue=v;return;}",
            "if(n.nodeType===1){var tag=n.tagName;if(tag==='SCRIPT'||tag==='STYLE'||tag==='TEXTAREA')return;",
            "for(var i=0;i<n.childNodes.length;i++)walk(n.childNodes[i]);}",
            "}",
            "function pass(){try{walk(document.body);}catch(e){}}",
            "pass();",
            "try{if(document.title)document.title=simp(document.title);}catch(e){}",
            "// Write-time interception: fold Traditional to Simplified BEFORE the text reaches",
            "// the DOM. Timed rewrites by the page can therefore never paint Traditional, which",
            "// is what made the status line visibly flip between the two scripts.",
            "try{",
            "function hook(obj,prop){var d=Object.getOwnPropertyDescriptor(obj,prop);",
            "if(!d||!d.set)return;var os=d.set;",
            "try{Object.defineProperty(obj,prop,{configurable:true,enumerable:d.enumerable,get:d.get,",
            "set:function(v){try{if(typeof v==='string'&&v)v=simp(v);}catch(e){}return os.call(this,v);}});}catch(e){}}",
            "hook(Node.prototype,'nodeValue');hook(Node.prototype,'textContent');",
            "hook(CharacterData.prototype,'data');hook(Element.prototype,'innerText');",
            "hook(Element.prototype,'innerHTML');hook(Element.prototype,'outerHTML');",
            "hook(Document.prototype,'title');",
            "var oIAH=Element.prototype.insertAdjacentHTML;",
            "if(oIAH){Element.prototype.insertAdjacentHTML=function(p,h){try{if(typeof h==='string'&&h)h=simp(h);}catch(e){}return oIAH.call(this,p,h);};}",
            "var oCTN=document.createTextNode.bind(document);",
            "document.createTextNode=function(t){try{if(typeof t==='string'&&t)t=simp(t);}catch(e){}return oCTN(t);};",
            "}catch(e){}",
            "try{new MutationObserver(function(){if(window.__marcoSimpT)return;window.__marcoSimpT=setTimeout(function(){window.__marcoSimpT=0;pass();},80);}).observe(document.body,{childList:true,subtree:true,characterData:true});}catch(e){}",
            "// Idempotent safety net: some bundle pages render into shadow roots or replace the",
            "// body wholesale, bypassing the prototype hooks above. pass() is a no-op once text",
            "// is already Simplified, so this cannot produce the Traditional/Simplified flip.",
            "try{if(!window.__marcoSimpI)window.__marcoSimpI=setInterval(pass,500);}catch(e){}",
            "}",
            "if(!window.__marcoTvNav){",
            "window.__marcoTvNav=1;",
            "var SEL='a[href],button,[role=button],[tabindex]';",
            "var curEl=null;",
            "function pool(){var root=document.querySelector('dialog[open]')||document;var out=[],all=root.querySelectorAll(SEL);",
            "for(var i=0;i<all.length&&out.length<300;i++){var el=all[i],r=el.getBoundingClientRect();",
            "if(r.width<6||r.height<6)continue;",
            "var cs=getComputedStyle(el);",
            "if(cs.visibility==='hidden'||cs.display==='none'||el.disabled)continue;",
            "out.push(el);}return out;}",
            "function mark(el){",
            "if(window.__marcoPrev&&window.__marcoPrev!==el){try{window.__marcoPrev.style.outline='';window.__marcoPrev.style.outlineOffset='';}catch(e){}}",
            "window.__marcoPrev=el;",
            "var list=pool();",
            "for(var i=0;i<list.length;i++){var on=list[i]===el;list[i].style.outline=on?'3px solid #ffc24b':'';list[i].style.outlineOffset=on?'2px':'';}}",
            "function move(dir){var list=pool();if(!list.length)return;var next=null;",
            "if(!curEl||!document.contains(curEl)||list.indexOf(curEl)<0){next=list[0];}",
            "else{var r0=curEl.getBoundingClientRect(),cx=r0.left+r0.width/2,cy=r0.top+r0.height/2,best=1e9;",
            "for(var i=0;i<list.length;i++){var el=list[i];if(el===curEl)continue;",
            "var r=el.getBoundingClientRect(),dx=(r.left+r.width/2)-cx,dy=(r.top+r.height/2)-cy,p=0,q=0,ok=false;",
            "if(dir==='down'){if(dy>6){ok=true;p=dy;q=Math.abs(dx);}}",
            "else if(dir==='up'){if(dy<-6){ok=true;p=-dy;q=Math.abs(dx);}}",
            "else if(dir==='right'){if(dx>6){ok=true;p=dx;q=Math.abs(dy);}}",
            "else if(dir==='left'){if(dx<-6){ok=true;p=-dx;q=Math.abs(dy);}}",
            "if(!ok)continue;var sc=p+q*2;",
            "if(sc<best){best=sc;next=el;}}",
            "if(!next)next=list[0];}",
            "curEl=next;",
            "try{if(next.tabIndex<0&&!next.hasAttribute('tabindex'))next.tabIndex=0;}catch(e){}",
            "try{next.focus({preventScroll:true});}catch(e){}",
            "try{next.scrollIntoView({block:'center',behavior:'smooth'});}catch(e){}",
            "mark(next);}",
            "document.addEventListener('keydown',function(e){var k=e.key;",
            "if(k==='ArrowDown'||k==='Down'){move('down');e.preventDefault();}",
            "else if(k==='ArrowUp'||k==='Up'){move('up');e.preventDefault();}",
            "else if(k==='ArrowRight'||k==='Right'){move('right');e.preventDefault();}",
            "else if(k==='ArrowLeft'||k==='Left'){move('left');e.preventDefault();}",
            "else if(k==='Enter'){var el=curEl||document.activeElement;if(el&&el.click){try{el.click();}catch(x){}e.preventDefault();}}},true);",
            "window.__marcoNavStart=function(el){if(!el)return;curEl=el;mark(el);};",
            "}",
            "if(!window.__marcoHook){",
            "window.__marcoHook=1;",
            "// Saving no longer depends on the page's own button: when the QR poll reports a",
            "// terminal success we fetch the live config, fold the fresh credential in, and POST",
            "// it with apply:true ourselves. The server route is the only writer playback reads.",
            "function directSave(dd){if(window.__marcoDS)return;window.__marcoDS=1;",
            "say('扫码成功，正在保存登录…');",
            "fetch('/website/playback/pan',{method:'GET',credentials:'same-origin'}).then(function(r){return r.json();}).then(function(d0){",
            "var cfg=(d0&&d0.data&&d0.data.config)||{};",
            "var adds=(dd&&dd.values)||{};",
            "Object.keys(adds).forEach(function(k){var p=String(k).split('.');",
            "if(p.length===2&&adds[k]){cfg[p[0]]=cfg[p[0]]||{};cfg[p[0]][p[1]]=String(adds[k]);}});",
            "if(dd&&dd.cookie&&!(dd.values&&Object.keys(dd.values).length)){",
            "var f=(D==='ali')?'token':'cookie';cfg[D]=cfg[D]||{};if(!cfg[D][f])cfg[D][f]=String(dd.cookie);}",
            "return fetch('/website/playback/pan',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json'},body:JSON.stringify({config:cfg,apply:true})});",
            "}).then(function(r){return r.json();}).then(function(d){",
            "if(d&&d.code===0){try{MarcoLogin.saved(d.message||'');}catch(e){}}",
            "else{window.__marcoDS=0;say('自动保存未确认，请手动点「保存并生效」');}",
            "}).catch(function(e){window.__marcoDS=0;});}",
            "var of=window.fetch;",
            "if(of){window.fetch=function(){var args=arguments,pr=of.apply(this,args);",
            "try{var u=typeof args[0]==='string'?args[0]:(args[0]&&args[0].url)||'';",
            "if(u.indexOf('/website/playback/login/poll')>=0){pr.then(function(res){try{res.clone().json().then(function(d){",
            "var dd=d&&d.data;",
            "if(dd&&dd.terminal){",
            "if(dd.status==='success'&&(dd.cookie||dd.values)){try{MarcoLogin.credential(D,JSON.stringify(dd));}catch(e){}directSave(dd);}",
            "else if(dd.status==='expired'){say('二维码已过期，请点「重新生成」');}",
            "else if(dd.status&&dd.status!=='success'&&dd.status!=='waiting'){say(String(dd.msg||dd.status));}",
            "}",
            "}).catch(function(){});}catch(e){}}).catch(function(){});}",
            "if(u.indexOf('/website/playback/pan')>=0){var mm=(args[1]&&args[1].method)||'GET';",
            "if(String(mm).toUpperCase()==='POST'){pr.then(function(res){try{res.clone().json().then(function(d){",
            "if(d&&d.code===0){try{MarcoLogin.saved(d.message||'');}catch(e){}}",
            "}).catch(function(){});}catch(e){}}).catch(function(){});}}",
            "}catch(e){}",
            "return pr;};}",
            "}",
            "function toDark(){try{var h=document.documentElement;h.classList.add('dark');h.setAttribute('data-theme','dark');h.style.colorScheme='dark';}catch(e){}}",
            "function jump(){var names=['播放設置','播放设置','播放配置','網盤設置','网盘设置','網盤登入','网盘登录'];",
            "var els=document.querySelectorAll('button,a,h1,h2,h3,h4,div,span,p');",
            "for(var i=0;i<els.length&&i<8000;i++){var el=els[i],t=(el.textContent||'').trim();",
            "if(t&&t.length<8&&names.indexOf(t)>=0){var n=el;",
            "for(var d=0;d<4&&n;d++){try{if(getComputedStyle(n).cursor==='pointer'){n.click();return true;}}catch(e){}n=n.parentElement;}",
            "try{el.click();return true;}catch(e){return false;}}}",
            "return false;}",
            "function findLogin(){",
            "try{var b=document.querySelector('button[data-login='+JSON.stringify(D)+']');if(b)return b;}catch(e){}",
            "// Some bundles label the QR button in plain text (\"扫码UC Cookie\") and omit the",
            "// data-login attribute entirely, so fall back to a text match scoped to this drive.",
            "var names={quark:['夸克','誇克'],uc:['UC','uc'],baidu:['百度'],ali:['阿里','阿裡'],y115:['115']};",
            "var want=names[D]||[D];",
            "try{var all=document.querySelectorAll('button,[role=button],a'),i,j,t;",
            "for(i=0;i<all.length;i++){t=(all[i].textContent||'').trim();",
            "if(t.indexOf('扫码')<0&&t.indexOf('掃碼')<0&&t.indexOf('登入')<0)continue;",
            "for(j=0;j<want.length;j++){if(t.indexOf(want[j])>=0)return all[i];}}}catch(e){}",
            "return null;}",
            "function fieldEl(){return document.getElementById('f_'+D+'_cookie')||document.getElementById('f_'+D+'_token')||document.getElementById('f_'+D+'_refreshtoken');}",
            "function qrImg(){var b=document.getElementById('qrBox');return b?b.querySelector('svg,img,canvas'):null;}",
            "function watchSave(){if(window.__marcoWatch)return;window.__marcoWatch=1;",
            "var base=(fieldEl()||{}).value||'',n=0;",
            "var w=setInterval(function(){n++;",
            "if(window.__marcoSaved){clearInterval(w);return;}",
            "var f=fieldEl(),v=f?String(f.value||''):'';",
            "if(v.length>8&&v!==base){window.__marcoSaved=1;",
            "var save=document.getElementById('btnSaveApply')||document.getElementById('btnSave');",
            "if(save){try{save.click();}catch(e){}}",
            "say('登录成功，正在保存…');",
            "var waited=0;var sv=setInterval(function(){waited++;",
            "var b2=document.body?document.body.innerText:'';",
            "var ok=b2.indexOf('已保存')>=0||b2.indexOf('已儲存')>=0||b2.indexOf('保存成功')>=0;",
            "if(ok){clearInterval(sv);say('已登录，正在重新加载线路…');",
            "try{MarcoLogin.finish('网盘已登录，正在重新加载线路…');}catch(e){}return;}",
            "if(waited>=8){clearInterval(sv);say('已填入登录信息，请按确定键点「保存并生效」');}},900);",
            "clearInterval(w);return;}",
            "if(n>240)clearInterval(w);},1000);}",
            "toDark();",
            "if(D&&!window.__marcoFlow){window.__marcoFlow=1;",
            "var tries=0,clicked=0;",
            "var iv=setInterval(function(){tries++;",
            "if(qrImg()){clearInterval(iv);say('用手机扫二维码，确认后会自动完成');watchSave();return;}",
            "var b=findLogin();",
            "if(b){if(!clicked){clicked=1;say('正在生成二维码…');try{b.scrollIntoView({block:'center'});}catch(e){}try{b.click();}catch(e){}watchSave();}",
            "else if(tries%10===0){try{b.click();}catch(e){}}",
            "return;}",
            "if(!window.__marcoJumped&&jump()){window.__marcoJumped=1;return;}",
            "// The unified config centre keeps each drive collapsed behind a header. Open the",
            "// section for this drive so its QR button becomes visible/clickable.",
            "if(tries===4||tries===10){try{",
            "var sect={quark:['夸克','誇克'],uc:['UC 网盘','UC网盘','UC 網盤'],baidu:['百度'],ali:['阿里','阿裡'],y115:['115']}[D]||[D];",
            "var hs=document.querySelectorAll('button,h2,h3,h4,div,span,label,summary'),k,q,ht;",
            "for(k=0;k<hs.length;k++){ht=(hs[k].textContent||'').trim();",
            "if(!ht||ht.length>18)continue;",
            "for(q=0;q<sect.length;q++){if(ht.indexOf(sect[q])>=0){try{hs[k].click();}catch(e){}break;}}}",
            "}catch(e){}}",
            "if(tries>=25){clearInterval(iv);say('没找到扫码入口，可用方向键手动选择');}},700);}",
            "}catch(err){}",
            "})();"
        };
        StringBuilder js = new StringBuilder(16384);
        for (String line : lines) js.append(line).append('\n');
        String script = js.toString();
        script = script.replace("DRIVEKEY", driveKey == null || driveKey.isEmpty() ? "''" : "'" + driveKey + "'");
        script = script.replace("WANTPATH", "'" + path.replace("'", "") + "'");
        try {
            web.evaluateJavascript(script, null);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Bridge used by {@link #injectTvSkin}: the page reports progress in plain Chinese, hands over
     * the credential it just obtained, and asks to be closed once the drive is really signed in.
     */
    private static final class JsBridge {
        private final MainActivity a;
        private final Dialog dialog;
        private final TextView[] tip;
        private final String siteApi;
        private final java.util.List<String> targetApis;
        private final String driveKey;
        private final Runnable[] reopen;
        private final boolean replayAfter;
        private final boolean[] finished = {false};

        JsBridge(
                MainActivity a,
                Dialog dialog,
                TextView[] tip,
                String siteApi,
                java.util.List<String> targetApis,
                String driveKey,
                Runnable[] reopen,
                boolean replayAfter) {
            this.a = a;
            this.dialog = dialog;
            this.tip = tip;
            this.siteApi = siteApi;
            this.targetApis = targetApis;
            this.driveKey = driveKey == null ? "" : driveKey;
            this.reopen = reopen;
            this.replayAfter = replayAfter;
        }

        /** Honest wording: only a call from a failed playback can actually restart playback. */
        private String doneMessage() {
            return replayAfter ? "网盘已登录，正在重新加载线路…" : "网盘已登录";
        }

        @JavascriptInterface
        public void status(final String message) {
            if (message == null || message.isEmpty()) return;
            a.ui.post(
                    () -> {
                        if (tip[0] != null) tip[0].setText(message);
                    });
        }

        /**
         * The QR poll just returned a terminal credential. Rather than trusting the page to
         * press its own save button in time, write it through the bundle's settings route
         * ({@code POST /website/playback/pan}) right here, merging into the live config so no
         * other drive's fields are lost. The legacy state file stays as a last-ditch fallback.
         */
        @JavascriptInterface
        public void credential(final String drive, final String json) {
            if (json == null) return;
            final String driveKey = (drive == null || drive.isEmpty()) ? this.driveKey : drive;
            a.worker.execute(
                    () -> {
                        boolean ok = false;
                        try {
                            org.json.JSONObject data = new org.json.JSONObject(json);
                            org.json.JSONObject updates = new org.json.JSONObject();
                            org.json.JSONObject values = data.optJSONObject("values");
                            if (values != null) {
                                java.util.Iterator<String> keys = values.keys();
                                while (keys.hasNext()) {
                                    String raw = keys.next();
                                    String value = values.optString(raw, "");
                                    if (value == null || value.trim().isEmpty()) continue;
                                    int dot = raw.indexOf('.');
                                    if (dot <= 0) continue;
                                    String section = raw.substring(0, dot);
                                    String field = raw.substring(dot + 1);
                                    org.json.JSONObject sec = updates.optJSONObject(section);
                                    if (sec == null) {
                                        sec = new org.json.JSONObject();
                                        updates.put(section, sec);
                                    }
                                    sec.put(field, value.trim());
                                }
                            }
                            String cookie = data.optString("cookie", "");
                            if (updates.length() == 0
                                    && cookie != null
                                    && cookie.trim().length() > 8
                                    && !driveKey.isEmpty()) {
                                // QR providers hand the raw cookie; ali's provider calls it a
                                // token. The field the runtime expects differs accordingly.
                                String field = "ali".equals(driveKey) ? "token" : "cookie";
                                org.json.JSONObject sec = new org.json.JSONObject();
                                sec.put(field, cookie.trim());
                                updates.put(driveKey, sec);
                            }
                            if (updates.length() > 0) {
                                ok = saveToAll(updates, cookie, values, driveKey);
                            }
                        } catch (Throwable ignored) {
                            ok = false;
                        }
                        final boolean written = ok;
                        a.ui.post(
                                () -> {
                                    if (tip[0] != null)
                                        tip[0].setText(
                                                written
                                                        ? "已获取登录凭证，正在保存…"
                                                        : "已获取登录凭证，正在保存（本机兜底）…");
                                });
                    });
        }

        /**
         * One scan has to satisfy every bundle the app can play from. The detail page may belong
         * to a different hash than this QR page, and CatPaw stores credentials per bundle; without
         * this fan-out the panels say "已登录" while that other line still reports "未登录".
         */
        private boolean saveToAll(
                org.json.JSONObject updates,
                String cookie,
                org.json.JSONObject values,
                String driveKey) {
            java.util.List<String> apis =
                    (targetApis == null || targetApis.isEmpty())
                            ? java.util.Collections.singletonList(siteApi)
                            : targetApis;
            boolean any = false;
            for (String api : apis) {
                if (api == null || api.trim().isEmpty()) continue;
                boolean ok = false;
                try {
                    CatPawHost host = new CatPawHost(a);
                    org.json.JSONObject config = null;
                    try {
                        config = host.panConfig(api);
                    } catch (Throwable ignored) {
                        /* Offline bundle: merge onto an empty base instead. */
                    }
                    if (config == null) config = new org.json.JSONObject();
                    java.util.Iterator<String> sections = updates.keys();
                    while (sections.hasNext()) {
                        String section = sections.next();
                        org.json.JSONObject sec = config.optJSONObject(section);
                        if (sec == null) {
                            sec = new org.json.JSONObject();
                            config.put(section, sec);
                        }
                        org.json.JSONObject add = updates.optJSONObject(section);
                        java.util.Iterator<String> fields = add.keys();
                        while (fields.hasNext()) {
                            String field = fields.next();
                            sec.put(field, add.optString(field));
                        }
                    }
                    ok = host.savePanConfig(api, config);
                    if (!ok) ok = host.saveDriveCredential(api, driveKey, cookie, values);
                } catch (Throwable ignored) {
                    ok = false;
                }
                any |= ok;
            }
            // The HTTP apply route can skip bundles that carry their own config. Write the
            // runtime state files as well so playback cannot be blocked by that override rule.
            try {
                new CatPawHost(a).writeCredentialToBundleStates(driveKey, cookie, values);
            } catch (Throwable ignored) {
            }
            return any;
        }

        /**
         * The credential is in the store playback reads ({@code /pan_unified}) — either our own
         * POST or the page's "保存并生效" came back with code 0. Mirror it into the panel state so
         * every screen agrees the drive is signed in, then close and resume playback.
         */
        @JavascriptInterface
        public void saved(final String message) {
            a.ui.post(
                    () -> {
                        if (!driveKey.isEmpty())
                            AccountPanel.setDriveLoginState(a, driveKey, true);
                        if (tip[0] != null) tip[0].setText(doneMessage());
                        finish(doneMessage());
                    });
        }

        /** The page came back with a 404 (stale single-use URL): ask for a fresh session. */
        @JavascriptInterface
        public void broken() {
            a.ui.post(
                    () -> {
                        if (reopen[0] != null) reopen[0].run();
                    });
        }

        @JavascriptInterface
        public void finish(final String message) {
            a.ui.post(
                    () -> {
                        if (finished[0]) return;
                        finished[0] = true;
                        if (message != null && !message.isEmpty()) a.toast(message);
                        dialog.dismiss();
                    });
        }
    }
}
