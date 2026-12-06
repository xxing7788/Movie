package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawHost;
import java.util.Locale;

/**
 * Cloud-drive (Quark / UC / Baidu / 115 / Aliyun) source gate for the TV detail page.
 *
 * <p>CatPaw bundles expose netdisk lines that deliberately refuse to resolve until the user
 * signs in from the bundle's own configuration centre. Instead of showing a misleading
 * "source unavailable" message, the detail page offers a real "需要登录网盘" button. Only
 * CatPaw netdisk sources qualify; ordinary CMS / CatPaw lines keep their original behaviour.
 */
final class NetdiskGate {

    /** Button label shown while a netdisk credential is missing. */
    static final String LOGIN_LABEL = "需要登录网盘";

    private NetdiskGate() {}

    /** True when the throwable chain carries the bundle's "login required" signal. */
    static boolean isLoginRequired(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof CatPawHost.NetdiskLoginRequiredException) return true;
            String message = cursor.getMessage();
            if (message != null && CatPawHost.isNetdiskLoginMessage(message)) return true;
            cursor = cursor.getCause();
        }
        return false;
    }

    /**
     * A CatPaw source is treated as a netdisk source when its name / key / API path or the
     * resolved line names mention a cloud drive. This is intentionally conservative: drama,
     * short-video and live sources never match, so only genuine netdisk lines show the button.
     */
    static boolean isNetdiskSource(Cms.Site site, Cms.Video video) {
        if (site == null) return false;
        String api = site.api == null ? "" : site.api;
        if (!api.startsWith("catpaw://")) return false;
        StringBuilder text = new StringBuilder();
        text.append(site.key == null ? "" : site.key).append(' ')
                .append(site.name == null ? "" : site.name).append(' ')
                .append(api);
        if (video != null && video.lines != null) {
            for (Cms.Line line : video.lines) {
                if (line != null && line.name != null) text.append(' ').append(line.name);
                if (line != null && line.episodes != null) {
                    for (int i = 0; i < Math.min(3, line.episodes.size()); i++) {
                        Cms.Episode ep = line.episodes.get(i);
                        if (ep != null && ep.url != null) text.append(' ').append(ep.url);
                    }
                }
            }
        }
        return mentionsDrive(text.toString());
    }

    private static boolean mentionsDrive(String raw) {
        String value = raw.toLowerCase(Locale.ROOT);
        String[] hints = {
            "quark", "夸克", "夸父", "ucpan", "uc网盘", "优汐", "baidu", "百度", "嘟嘟",
            "aliyun", "阿里", "阿狸", "115", "天翼", "189", "123pan", "panta", "网盘",
            "thunder", "xunlei", "迅雷", "雷鲸",
            "云盘", "原画", "原盤", "pan/", "/pan", "netdisk", "clouddrive"
        };
        for (String hint : hints) if (value.contains(hint)) return true;
        return false;
    }

    /** True when the bundle currently has no usable cloud-drive credential. */
    static boolean needsLogin(MainActivity a, Cms.Site site) {
        if (site == null || site.api == null || !site.api.startsWith("catpaw://")) return false;
        try {
            return !new CatPawHost(a).netdiskConfigured(site.api);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Whether the detail page should present the login button for this failure. */
    static boolean shouldOfferLogin(MainActivity a, Cms.Site site, Cms.Video video, Throwable error) {
        // A definitive "login required" signal from the bundle is enough on its own: the
        // message/url may not repeat a drive keyword even though the source is a netdisk source.
        if (isLoginRequired(error)) return true;
        // Otherwise only conservative name-based detection + a missing credential qualifies.
        return isNetdiskSource(site, video) && needsLogin(a, site);
    }

    /** Extract the bundle's human-readable login hint, or a sensible default. */
    static String hint(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof CatPawHost.NetdiskLoginRequiredException) {
                String message = cursor.getMessage();
                if (message != null && !message.trim().isEmpty()) {
                    String clean = message.trim().replaceAll("\\s+", " ");
                    return clean.length() > 90 ? clean.substring(0, 90) : clean;
                }
            }
            cursor = cursor.getCause();
        }
        return "该片源需要登录对应网盘后才能播放";
    }

    /**
     * Opens the native login wizard (which forwards to the app-chrome web page for the QR scan)
     * and re-resolves the video once it closes, so a successful sign-in immediately produces
     * playable lines instead of a stale error.
     */
    static void login(MainActivity a, Cms.Site site, Runnable onFinished) {
        if (site == null || site.api == null || !site.api.startsWith("catpaw://")) {
            if (onFinished != null) onFinished.run();
            return;
        }
        NetdiskLoginScreen.open(a, site, null, onFinished);
    }
}
