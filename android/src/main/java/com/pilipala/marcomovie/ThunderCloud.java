package com.pilipala.marcomovie;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 迅雷云盘：短信登录 + 磁力云添加 + 取播放直链。
 *
 * <p>协议参数与签名算法取自官方 Android 客户端（下载器 25.0.6.30）： captcha_sign = "1." + 10 轮 md5(clientId+版本+包名+deviceId+ts+盐)；
 * devicesign = "div101." + deviceId + md5(sha1(deviceId+包名+appId+appKey))。
 *
 * <p>云添加走 POST /drive/v1/files (upload_type=UPLOAD_TYPE_URL)；POST /drive/v1/tasks 在服务端返回 501，不可用。
 */
final class ThunderCloud {
    private static final String TAG = "ThunderCloud";
    private static final String PREF = "thunder_cloud";

    static final String PLAY_UA =
            "AndroidDownloadManager/10 (Linux; U; Android 10; Android Build/unknown)";

    /** 直链握手时依次尝试的 UA；实际可用的那个会写进 {@link #playUa} 交给播放器。 */
    private static final String[] PROBE_UAS = {
        PLAY_UA,
        "ANDROID-com.xunlei.downloadprovider/25.0.6.30 (Linux; U; Android 10; Android/10)",
        Cms.SAFARI_USER_AGENT,
        "",
    };

    private static volatile String playUa = PLAY_UA;

    /** 本次云解析握手成功的 UA，播放器必须带上它，否则 CDN 会回 403。 */
    static String playUserAgent() {
        return playUa;
    }

    private static final String CLIENT_ID = "Xp6vsxz_7IYVw2BB";
    private static final String CLIENT_SECRET = "Xp6vsy4tN9toTVdMSpomVdXpRmES";
    private static final String PKG = "com.xunlei.downloadprovider";
    private static final String APP_ID = "40";
    private static final String APP_NAME = "ANDROID-com.xunlei.downloadprovider";
    private static final String CLIENT_VERSION = "25.0.6.30";
    private static final String SDK_VERSION = "513006";
    private static final String PROTOCOL_VERSION = "301";
    private static final String PLATFORM_VERSION = "10";
    private static final String DEVICE_SIGN_KEY = "34a062aaa22f906fca4fefe9fb3a3021";
    private static final String[] CAPTCHA_SALT = {
        "XhvXbDCsIpHOv",
        "+8",
        "S7s6eqNZaaFAfmWw79yKhnctfmtMb3M875rUy4OT",
        "7Hp2AiQpMHhGDO9v89zFCGmf7WMUC7yhZgqVfH6+t0X",
        "zgPPNt1SkGhjYzjKTUsS5QI",
        "b4dYDYcuIU3Q8ve",
        "bA74zKOF",
        "R9vJzmmY3L3CPNxHSErgwlRWyQwIhkCi/CxaFmzPb2MPN9y0IrljJQB",
        "k70w",
        "OFurbEp2lN54uNXMUp1xj4DFTtqYNj0Fgnn5xT2ckco/eLvy",
    };

    private static final String API = "https://api-pan.xunlei.com";
    private static final String USER = "https://xluser-ssl.xunlei.com";
    private static final String PAN_UA =
            APP_NAME
                    + "/"
                    + CLIENT_VERSION
                    + " netWorkType/WIFI appid/"
                    + APP_ID
                    + " deviceName/Android_Android deviceModel/Android OSVersion/10 protocolVersion/"
                    + PROTOCOL_VERSION
                    + " platformVersion/"
                    + PLATFORM_VERSION
                    + " sdkVersion/"
                    + SDK_VERSION
                    + " Oauth2Client/0.9 (Linux 4_14_186-g844fd19c60e0) (JAVA 0)";
    private static final String LOGIN_UA = "android-ok-http-client/xl-acc-sdk/version-5.1.3." + SDK_VERSION;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 原盘种子的云端缓存可能要几分钟，太短会在缓存完成前就报超时。 */
    private static final long ADD_TIMEOUT_MS = 300000L;
    private static final long POLL_INTERVAL_MS = 2000L;

    interface Reply {
        void onResult(boolean ok, String message, String extra);
    }

    interface Progress {
        void onProgress(String text);
    }

    interface Callback {
        void onReady(String url, String name, String mime);

        void onError(String message);
    }

    private static final ExecutorService WORKER =
            Executors.newSingleThreadExecutor(
                    r -> {
                        Thread t = new Thread(r, "thunder-cloud");
                        t.setDaemon(true);
                        return t;
                    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean BUSY = new AtomicBoolean();

    // ---- 播放后清理：只清理「本应用云添加」出来的条目，退出播放时延时删除 ----
    /** 退出播放后留一点缓冲，期间重新播同一部会撤销删除。 */
    private static final long CLEANUP_DELAY_MS = 10000L;

    /** 起播后这段时间内的 release 视为「解析页被播放器替换」，不算退出播放。 */
    private static final long ARM_GRACE_MS = 8000L;
    /** 起播登记超过这个时间还没结束播放，就不再当作本次会话处理。 */
    private static final long ARMED_TTL_MS = 6 * 60 * 60 * 1000L;
    /** 失败待重试的条目保留 3 天，避免无限堆积。 */
    private static final long PENDING_TTL_MS = 3 * 24 * 60 * 60 * 1000L;
    private static final String PENDING_KEY = "cleanup_pending";
    private static final Object CLEANUP_LOCK = new Object();

    /** 云解析完成、还没起播的条目。 */
    private static String boundLink;
    private static String boundId;
    private static String boundName;
    private static String boundOwner;

    /** 已经开始播放的条目，退出播放时按它清理。 */
    private static String armedId;
    private static String armedName;
    private static String armedOwner;
    private static long armedAt;

    private static Runnable cleanupTask;
    private static String cleanupTaskId;

    private ThunderCloud() {}

    // ---------------------------------------------------------------- 凭据

    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    static boolean isLoggedIn(Context c) {
        SharedPreferences p = prefs(c);
        return !TextUtils.isEmpty(p.getString("access", ""))
                && !TextUtils.isEmpty(p.getString("refresh", ""));
    }

    static String accountLabel(Context c) {
        String uid = prefs(c).getString("uid", "");
        return TextUtils.isEmpty(uid) ? "迅雷云盘" : "迅雷云盘 · " + uid;
    }

    static void logout(Context c) {
        prefs(c).edit().remove("access").remove("refresh").remove("uid").remove("expire").apply();
    }

    /** 用户明确选择过「本地 P2P」后不再每次弹选择框。 */
    static boolean choseLocal(Context c) {
        return prefs(c).getBoolean("localOnly", false);
    }

    static void markLocal(Context c) {
        prefs(c).edit().putBoolean("localOnly", true).apply();
    }

    static void clearLocal(Context c) {
        prefs(c).edit().remove("localOnly").apply();
    }

    private static String deviceId(SharedPreferences p) {
        String id = p.getString("device", "");
        if (TextUtils.isEmpty(id)) {
            id = randomHex(32);
            p.edit().putString("device", id).apply();
        }
        return id;
    }

    private static String deviceSign(String id) {
        return "div101." + id + md5(sha1(id + PKG + APP_ID + DEVICE_SIGN_KEY));
    }

    private static String peerId(SharedPreferences p) {
        String id = p.getString("peer", "");
        if (TextUtils.isEmpty(id)) {
            id = randomHex(32);
            p.edit().putString("peer", id).apply();
        }
        return id;
    }

    private static String captchaSign(String device, String ts) {
        String seed = CLIENT_ID + CLIENT_VERSION + PKG + device + ts;
        for (String salt : CAPTCHA_SALT) seed = md5(seed + salt);
        return "1." + seed;
    }

    // ---------------------------------------------------------------- 登录

    static void sendSms(Context c, String phone, Reply reply) {
        final String mobile = normalizePhone(phone);
        if (!mobile.matches("1\\d{10}")) {
            reply.onResult(false, "请输入正确的 11 位手机号", "");
            return;
        }
        final Context app = c.getApplicationContext();
        WORKER.execute(
                () -> {
                    try {
                        SharedPreferences p = prefs(app);
                        JSONObject body = loginBase(p, "1000003");
                        body.put("mobile", mobile);
                        body.put("register", "0");
                        Http r = post(USER + "/xluser.core.login/v3/sendsms", body, loginHeaders());
                        int code = r.json == null ? -1 : r.json.optInt("errorCode", r.json.optInt("error_code", 0));
                        if (code != 0) {
                            String msg =
                                    r.json == null
                                            ? "发送失败（HTTP " + r.status + "）"
                                            : firstText(
                                                    r.json.optString("errorDesc"),
                                                    r.json.optString("errorMessage"),
                                                    "发送失败：" + code);
                            postResult(reply, false, msg, "");
                            return;
                        }
                        p.edit()
                                .putString("phone", mobile)
                                .putString("creditkey", r.json.optString("creditkey", ""))
                                .putString("smsToken", r.json.optString("token", ""))
                                .putString(
                                        "smsDevice",
                                        firstText(
                                                r.json.optString("deviceid"),
                                                r.json.optString("deviceId"),
                                                ""))
                                .apply();
                        postResult(reply, true, "验证码已发送", "");
                    } catch (Exception e) {
                        AppLog.w(TAG, "sendsms failed", e);
                        postResult(reply, false, "发送失败：" + describe(e), "");
                    }
                });
    }

    static void verifySms(Context c, String code, Reply reply) {
        final String sms = code == null ? "" : code.trim();
        if (!sms.matches("\\d{4,8}")) {
            reply.onResult(false, "请输入收到的验证码", "");
            return;
        }
        final Context app = c.getApplicationContext();
        WORKER.execute(
                () -> {
                    try {
                        SharedPreferences p = prefs(app);
                        String mobile = p.getString("phone", "");
                        if (TextUtils.isEmpty(mobile)) {
                            postResult(reply, false, "请先发送验证码", "");
                            return;
                        }
                        JSONObject body = loginBase(p, "1000004");
                        body.put("mobile", mobile);
                        body.put("creditkey", p.getString("creditkey", ""));
                        body.put("token", p.getString("smsToken", ""));
                        body.put("smsCode", sms);
                        body.put("register", "0");
                        String device = p.getString("smsDevice", "");
                        if (!TextUtils.isEmpty(device)) body.put("devicesign", device);
                        Http r = post(USER + "/xluser.core.login/v3/smslogin", body, loginHeaders());
                        if (r.json == null) {
                            postResult(reply, false, "登录失败（HTTP " + r.status + "）", "");
                            return;
                        }
                        int ec = r.json.optInt("errorCode", r.json.optInt("error_code", 0));
                        String sid = firstText(r.json.optString("sessionID"), r.json.optString("session_id"), "");
                        if (ec != 0 || TextUtils.isEmpty(sid)) {
                            postResult(
                                    reply,
                                    false,
                                    firstText(r.json.optString("errorDesc"), "验证码校验失败", ""),
                                    "");
                            return;
                        }
                        JSONObject ex = new JSONObject();
                        ex.put("client_id", CLIENT_ID);
                        ex.put("client_secret", CLIENT_SECRET);
                        ex.put("provider", "access_end_point_token");
                        ex.put("signin_token", sid);
                        Http t = post(USER + "/v1/auth/signin/token", ex, loginHeaders());
                        if (t.json == null || !t.json.has("access_token")) {
                            postResult(reply, false, "换取登录凭据失败（HTTP " + t.status + "）", "");
                            return;
                        }
                        saveToken(p, t.json);
                        p.edit().remove("creditkey").remove("smsToken").remove("smsDevice").apply();
                        postResult(reply, true, "登录成功", p.getString("uid", ""));
                    } catch (Exception e) {
                        AppLog.w(TAG, "smslogin failed", e);
                        postResult(reply, false, "登录失败：" + describe(e), "");
                    }
                });
    }

    private static void saveToken(SharedPreferences p, JSONObject t) {
        long ttl = t.optLong("expires_in", 7200L);
        p.edit()
                .putString("access", t.optString("access_token", ""))
                .putString("refresh", firstText(t.optString("refresh_token"), p.getString("refresh", ""), ""))
                .putString("uid", firstText(t.optString("user_id"), t.optString("sub"), ""))
                .putLong("expire", System.currentTimeMillis() + ttl * 1000L)
                .apply();
    }

    private static boolean refresh(SharedPreferences p) {
        String refreshToken = p.getString("refresh", "");
        if (TextUtils.isEmpty(refreshToken)) return false;
        long expire = p.getLong("expire", 0L);
        if (expire - 300000L > System.currentTimeMillis() && !TextUtils.isEmpty(p.getString("access", "")))
            return true;
        try {
            JSONObject body = new JSONObject();
            body.put("client_id", CLIENT_ID);
            body.put("client_secret", CLIENT_SECRET);
            body.put("grant_type", "refresh_token");
            body.put("refresh_token", refreshToken);
            Http r = post(USER + "/v1/auth/token", body, loginHeaders());
            if (r.json == null || !r.json.has("access_token")) return false;
            saveToken(p, r.json);
            return true;
        } catch (Exception e) {
            AppLog.w(TAG, "token refresh failed", e);
            return false;
        }
    }

    private static JSONObject loginBase(SharedPreferences p, String seq) throws Exception {
        String device = deviceId(p);
        JSONObject o = new JSONObject();
        o.put("protocolVersion", PROTOCOL_VERSION);
        o.put("sequenceNo", seq);
        o.put("platformVersion", PLATFORM_VERSION);
        o.put("isCompressed", "0");
        o.put("appid", APP_ID);
        o.put("clientVersion", CLIENT_VERSION);
        o.put("peerID", peerId(p));
        o.put("appName", APP_NAME);
        o.put("sdkVersion", SDK_VERSION);
        o.put("devicesign", deviceSign(device));
        o.put("netWorkType", "WIFI");
        o.put("providerName", "NONE");
        o.put("deviceModel", "Android");
        o.put("deviceName", "Android_Android");
        o.put("OSVersion", "10");
        o.put("hl", "zh-CN");
        o.put("creditkey", "");
        return o;
    }

    private static JSONObject loginHeaders() throws Exception {
        JSONObject h = new JSONObject();
        h.put("content-type", "application/json;charset=utf-8");
        h.put("user-agent", LOGIN_UA);
        return h;
    }

    private static String normalizePhone(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("\\s+", "").replaceAll("^\\+?86", "");
        return s;
    }

    // ---------------------------------------------------------------- 云解析

    /** 磁力 → 迅雷云离线 → 播放直链。阻塞调用，务必在后台线程。 */
    static void resolve(Context c, String magnet, ThunderCleanupPolicy.Permission cleanupPermission,
            Progress progress, Callback callback) {
        if (!BUSY.compareAndSet(false, true)) {
            postError(callback, "已有迅雷云解析任务在进行中");
            return;
        }
        final Context app = c.getApplicationContext();
        // 上次退出播放没删成功的条目，趁这次云解析顺手补删（列表空时是空转）。
        flushPending(app, cleanupPermission);
        WORKER.execute(
                () -> {
                    try {
                        runResolve(app, magnet, progress, callback);
                    } catch (Exception e) {
                        AppLog.w(TAG, "resolve failed", e);
                        postError(callback, describe(e));
                    } finally {
                        BUSY.set(false);
                    }
                });
    }

    static void cancel() {
        BUSY.set(false);
    }

    private static void runResolve(
            Context c, String magnet, Progress progress, Callback callback) throws Exception {
        if (TextUtils.isEmpty(magnet)) {
            postError(callback, "磁力地址为空");
            return;
        }
        SharedPreferences p = prefs(c);
        if (!refresh(p)) {
            postError(callback, "迅雷登录已失效，请重新登录");
            return;
        }
        final String taskOwner = p.getString("uid", "");

        progress(c, progress, "正在提交迅雷云解析…");
        JSONObject add = new JSONObject();
        add.put("kind", "drive#file");
        add.put("name", "");
        add.put("upload_type", "UPLOAD_TYPE_URL");
        JSONObject url = new JSONObject();
        url.put("url", magnet);
        add.put("url", url);
        add.put("folder_type", "DOWNLOAD");
        Http r = api(p, "POST", "/drive/v1/files", add, "POST:/drive/v1/files", null);
        if (r.json == null || r.status >= 300) {
            postError(callback, apiError(r, "提交迅雷云解析失败"));
            return;
        }
        JSONObject task = r.json.optJSONObject("task");
        String taskId = task == null ? "" : task.optString("id", "");
        if (TextUtils.isEmpty(taskId)) {
            postError(callback, apiError(r, "迅雷没有返回任务号"));
            return;
        }
        AppLog.i(TAG, "offline task " + taskId + " created");

        long deadline = System.currentTimeMillis() + ADD_TIMEOUT_MS;
        String folderId = "";
        int lastProgress = -1;
        while (System.currentTimeMillis() < deadline) {
            if (!BUSY.get()) {
                postError(callback, "已取消");
                return;
            }
            sleep(POLL_INTERVAL_MS);
            JSONObject t = findTask(p, taskId);
            if (t == null) continue;
            String phase = t.optString("phase", "");
            int pct = t.optInt("progress", 0);
            if (pct != lastProgress) {
                lastProgress = pct;
                AppLog.i(TAG, "task " + taskId + " " + phase + " " + pct + "%");
                progress(c, progress, "迅雷云解析中… " + pct + "%");
            }
            if ("PHASE_TYPE_COMPLETE".equals(phase)) {
                folderId = firstText(t.optString("file_id"), "");
                JSONObject file = t.optJSONObject("file");
                if (TextUtils.isEmpty(folderId) && file != null) folderId = file.optString("id", "");
                if (!TextUtils.isEmpty(folderId)) break;
            } else if ("PHASE_TYPE_ERROR".equals(phase)) {
                postError(callback, firstText(t.optString("message"), "迅雷云解析失败（该种子可能无人做种）", ""));
                return;
            }
        }
        if (TextUtils.isEmpty(folderId)) {
            postError(callback, "迅雷云解析超时（云端还在缓存）。可稍后重试，或改用本地 P2P");
            return;
        }
        AppLog.i(TAG, "task complete, entry " + folderId);

        progress(c, progress, "正在读取云盘文件…");
        // 单文件种子时 file_id 直接就是那个文件，原盘种子则是目录（里面还有 BDMV/STREAM 多层）。
        JSONObject entry = fileInfo(p, folderId);
        JSONObject picked = null;
        if (entry != null && isVideo(entry.optString("name", ""))) picked = entry;
        else picked = pickVideo(p, folderId, 0);
        if (picked == null) {
            postError(callback, "云盘里没有找到可播放的视频文件（原盘种子可能需要云端缓存完成后才出现）");
            return;
        }
        AppLog.i(TAG, "picked " + picked.optString("name", "") + " size=" + picked.optString("size", ""));
        String fileId = picked.optString("id", "");
        String name = picked.optString("name", "");
        progress(c, progress, "正在获取播放地址…");
        Http d = api(p, "GET", "/drive/v1/files/" + enc(fileId), null,
                "GET:/drive/v1/privilege/USER_SECURITY_TOKEN", "space=&usage=PLAY");
        if (d.json == null || d.status >= 300) {
            postError(callback, apiError(d, "获取播放地址失败"));
            return;
        }
        String link = d.json.optString("web_content_link", "");
        if (TextUtils.isEmpty(link)) {
            JSONArray medias = d.json.optJSONArray("medias");
            if (medias != null && medias.length() > 0) {
                JSONObject m = medias.optJSONObject(0);
                JSONObject l = m == null ? null : m.optJSONObject("link");
                if (l != null) link = l.optString("url", "");
            }
        }
        if (TextUtils.isEmpty(link)) {
            postError(callback, "迅雷没有返回可用的播放地址");
            return;
        }
        String mime = guessMime(name);
        // 直链握手：CDN 对 UA 很挑，先用几个候选 UA 各发一个 2 字节 Range 探一下，
        // 挑第一个能通的交给播放器；全部被拒就报清楚原因，而不是让播放器弹一个裸 403。
        String probeError = probePlayUa(link);
        if (probeError != null) {
            postError(callback, probeError);
            return;
        }
        // 记下这次云添加的顶层条目：删它等于删掉本次新增的整个项目（原盘是目录）。
        bindPlayback(link, folderId, name, taskOwner);
        postReady(callback, link, name, mime);
    }

    /**
     * 用候选 UA 探测直链是否可读，成功时把可用 UA 写进 {@link #playUa}。
     *
     * @return null 表示可用；否则是给用户看的失败原因
     */
    private static String probePlayUa(String link) {
        int last = -1;
        for (String ua : PROBE_UAS) {
            int status = probeLink(link, ua);
            AppLog.w(TAG, "link probe ua=\"" + ua + "\" status=" + status);
            if (status == 200 || status == 206 || status == 301 || status == 302) {
                playUa = ua;
                return null;
            }
            last = status;
        }
        playUa = PLAY_UA;
        if (last == 401 || last == 403) {
            return "迅雷直链被拒绝（403）。多为账号没有 4K / 原画播放权限，或该文件云端仍在处理；"
                    + "可改用本地 P2P，或换非 4K 的片源";
        }
        return "迅雷直链不可用（HTTP " + last + "），可稍后重试或改用本地 P2P";
    }

    /** 只发一个 2 字节 Range 请求拿状态码，不读响应体（原盘动辄几 GB）。 */
    private static int probeLink(String link, String ua) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(link).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(12000);
            conn.setInstanceFollowRedirects(false);
            if (!TextUtils.isEmpty(ua)) conn.setRequestProperty("user-agent", ua);
            conn.setRequestProperty("range", "bytes=0-1");
            return conn.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---------------------------------------------------------------- 播放后清理

    /**
     * 云解析成功：登记这次云添加出来的条目，等真正起播后转成「播放中」。
     *
     * <p>只登记我们自己在 {@code POST /drive/v1/files} 里新建的 entry，用户自己上传的文件永远不会进这条链路。
     */
    static void bindPlayback(String link, String entryId, String entryName, String owner) {
        synchronized (CLEANUP_LOCK) {
            boundLink = link;
            boundId = entryId;
            boundName = entryName;
            boundOwner = owner;
        }
    }

    /** 这条云直链真的要起播了：从「待播」转为「播放中」，退出播放时才触发清理。 */
    static void armPlayback(String link) {
        synchronized (CLEANUP_LOCK) {
            if (TextUtils.isEmpty(boundId)) return;
            if (!TextUtils.isEmpty(link) && !link.equals(boundLink)) return;
            armedId = boundId;
            armedName = boundName;
            armedOwner = boundOwner;
            armedAt = System.currentTimeMillis();
            boundLink = null;
            boundId = null;
            boundName = null;
            boundOwner = null;
            // 之前排着的清理如果就是这一条，说明用户又点回来了，撤销。
            if (cleanupTask != null && armedId.equals(cleanupTaskId)) {
                MAIN.removeCallbacks(cleanupTask);
                cleanupTask = null;
                cleanupTaskId = null;
            }
        }
        AppLog.w(TAG, "cleanup armed");
    }

    /**
     * 播放结束（退出播放、切集、播完都算）：开关打开时延时删除本次云添加的条目。
     *
     * @param permission 运行时重新检查清理开关及原设置空间
     */
    static void releasePlayback(Context c, ThunderCleanupPolicy.Permission permission) {
        final Context app = c.getApplicationContext();
        final String id;
        final String name;
        final String owner;
        synchronized (CLEANUP_LOCK) {
            if (TextUtils.isEmpty(armedId)) return;
            long age = System.currentTimeMillis() - armedAt;
            if (age > ARMED_TTL_MS) {
                armedId = null;
                armedName = null;
                armedOwner = null;
                return;
            }
            // 解析页被播放器替换时也会走一次 releasePlayer：那次不是真的退出播放，
            // 几百毫秒内就把条目删掉会把还在缓冲的片子掐死。保留登记，等真正退出再清。
            if (age < ARM_GRACE_MS) {
                AppLog.w(TAG, "cleanup release ignored (" + age + "ms after arm)");
                return;
            }
            id = armedId;
            name = armedName;
            owner = armedOwner;
            armedId = null;
            armedName = null;
            armedOwner = null;
        }
        if (!canClean(app, permission, owner)) return;
        final Runnable task = () -> deleteEntry(app, id, name, owner, permission);
        synchronized (CLEANUP_LOCK) {
            if (cleanupTask != null) MAIN.removeCallbacks(cleanupTask);
            cleanupTask = task;
            cleanupTaskId = id;
        }
        MAIN.postDelayed(task, CLEANUP_DELAY_MS);
        AppLog.w(TAG, "cleanup scheduled in " + (CLEANUP_DELAY_MS / 1000) + "s: " + name);
    }

    private static boolean canClean(Context c, ThunderCleanupPolicy.Permission permission, String owner) {
        return ThunderCleanupPolicy.allowed(permission, owner, prefs(c).getString("uid", ""));
    }

    private static void deleteEntry(Context c, String id, String name, String owner,
            ThunderCleanupPolicy.Permission permission) {
        synchronized (CLEANUP_LOCK) {
            cleanupTask = null;
            cleanupTaskId = null;
        }
        WORKER.execute(
                () -> {
                    if (!canClean(c, permission, owner)) return;
                    String error = trash(c, id, () -> canClean(c, permission, owner));
                    if (error == null) {
                        AppLog.w(TAG, "cleanup removed " + name + " (" + id + ")");
                        dropPending(c, id, owner);
                    } else {
                        AppLog.w(TAG, "cleanup failed " + name + " (" + id + "): " + error);
                        if (canClean(c, permission, owner)) addPending(c, id, name, owner);
                    }
                });
    }

    /**
     * 删除云盘条目：{@code DELETE /drive/v1/files/{id}}。
     *
     * <p>该接口要求 x-device-id 与 captcha，captcha action 用 {@code DELETE:/drive/v1/files/{id}}； 万一服务端不认这个
     * action，再补一次不带 captcha token 的请求。
     */
    private static String trash(Context c, String id, ThunderCleanupPolicy.Permission permission) {
        SharedPreferences p = prefs(c);
        if (!permission.allowed()) return "清理已取消";
        if (!isLoggedIn(c)) return "迅雷未登录";
        if (!refresh(p)) return "迅雷登录已失效";
        try {
            Http r =
                    api(
                            p,
                            "DELETE",
                            "/drive/v1/files/" + enc(id),
                            null,
                            "DELETE:/drive/v1/files/" + id,
                            null, permission);
            if (r.status < 300) return null;
            AppLog.w(TAG, "cleanup delete status=" + r.status + " retry without captcha");
            Http again =
                    api(p, "DELETE", "/drive/v1/files/" + enc(id), null, null, null, permission);
            if (again.status < 300) return null;
            return apiError(again, "删除云盘文件失败");
        } catch (Exception e) {
            return describe(e);
        }
    }

    private static JSONArray readPending(SharedPreferences p) {
        try {
            JSONArray list = new JSONArray(p.getString(PENDING_KEY, "[]"));
            return list;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void addPending(Context c, String id, String name, String owner) {
        SharedPreferences p = prefs(c);
        JSONArray list = readPending(p);
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", "")) && owner.equals(o.optString("owner"))) return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("owner", owner);
            o.put("name", name == null ? "" : name);
            o.put("ts", System.currentTimeMillis());
            list.put(o);
        } catch (Exception ignored) {
            return;
        }
        while (list.length() > 20) list.remove(0);
        p.edit().putString(PENDING_KEY, list.toString()).apply();
    }

    private static void dropPending(Context c, String id, String owner) {
        SharedPreferences p = prefs(c);
        JSONArray list = readPending(p);
        if (list.length() == 0) return;
        JSONArray kept = new JSONArray();
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            if (id.equals(o.optString("id", "")) && owner.equals(o.optString("owner"))) continue;
            kept.put(o);
        }
        p.edit().putString(PENDING_KEY, kept.toString()).apply();
    }

    /** 上次没删成功的条目，下次云解析时顺手补删。 */
    static void flushPending(Context c, ThunderCleanupPolicy.Permission permission) {
        final Context app = c.getApplicationContext();
        WORKER.execute(
                () -> {
                    SharedPreferences p = prefs(app);
                    JSONArray list = readPending(p);
                    if (list.length() == 0) return;
                    long now = System.currentTimeMillis();
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject o = list.optJSONObject(i);
                        if (o == null) continue;
                        String id = o.optString("id", "");
                        String owner = o.optString("owner", "");
                        // Existing unowned retry records are not safe to use for deletion.
                        if (TextUtils.isEmpty(id) || !canClean(app, permission, owner)) continue;
                        if (now - o.optLong("ts", 0) > PENDING_TTL_MS) {
                            dropPending(app, id, owner);
                            continue;
                        }
                        String error = trash(app, id, () -> canClean(app, permission, owner));
                        if (error == null) {
                            AppLog.w(TAG, "cleanup retry removed " + id);
                            dropPending(app, id, owner);
                        } else {
                            AppLog.w(TAG, "cleanup retry failed " + id + ": " + error);
                        }
                    }
                });
    }

    private static JSONObject findTask(SharedPreferences p, String taskId) {
        try {
            String filter =
                    "{\"phase\":{\"in\":\"PHASE_TYPE_PENDING,PHASE_TYPE_RUNNING,PHASE_TYPE_COMPLETE,PHASE_TYPE_ERROR\"}}";
            Http r =
                    api(
                            p,
                            "GET",
                            "/drive/v1/tasks",
                            null,
                            "GET:/drive/v1/tasks",
                            "type=offline&limit=50&filters=" + enc(filter));
            if (r.json == null) return null;
            JSONArray list = r.json.optJSONArray("tasks");
            if (list == null) {
                JSONObject data = r.json.optJSONObject("data");
                if (data != null) list = data.optJSONArray("tasks");
            }
            if (list == null) return null;
            for (int i = 0; i < list.length(); i++) {
                JSONObject t = list.optJSONObject(i);
                if (t != null && taskId.equals(t.optString("id", ""))) return t;
            }
        } catch (Exception e) {
            AppLog.w(TAG, "list tasks failed", e);
        }
        return null;
    }

    private static final String[] VIDEO_EXT = {
        ".mp4", ".mkv", ".m4v", ".ts", ".m2ts", ".avi", ".mov", ".webm", ".flv", ".rmvb", ".wmv", ".mpg", ".mpeg", ".iso"
    };

    /** 原盘是 根/BDMV/STREAM/xxx.m2ts 三层，留够余量再封顶。 */
    private static final int MAX_SCAN_DEPTH = 6;

    /** 单层文件信息；目录或文件都能取到 kind / name / size。 */
    private static JSONObject fileInfo(SharedPreferences p, String fileId) {
        try {
            Http r =
                    api(
                            p,
                            "GET",
                            "/drive/v1/files/" + enc(fileId),
                            null,
                            "GET:/drive/v1/files",
                            "space=");
            if (r.json == null || r.status >= 300) {
                AppLog.w(TAG, "file info " + fileId + " -> " + r.status);
                return null;
            }
            return r.json;
        } catch (Exception e) {
            AppLog.w(TAG, "file info failed", e);
            return null;
        }
    }

    private static JSONObject listFolder(SharedPreferences p, String parentId) {
        try {
            Http r =
                    api(
                            p,
                            "GET",
                            "/drive/v1/files",
                            null,
                            "GET:/drive/v1/files",
                            "parent_id="
                                    + enc(parentId)
                                    + "&limit=200&filters="
                                    + enc("{\"trashed\":{\"eq\":false}}"));
            if (r.json == null) {
                AppLog.w(TAG, "list " + parentId + " -> no json");
                return null;
            }
            return r.json.optJSONArray("files") == null ? new JSONObject() : r.json;
        } catch (Exception e) {
            AppLog.w(TAG, "list files failed", e);
            return null;
        }
    }

    /**
     * 深度遍历挑最大的视频。原盘种子是 BDMV/STREAM/*.m2ts 三层结构，只看一层会什么都找不到；
     * 同时按目录访问次数封顶，避免超大种子的云盘目录把请求打爆。
     */
    private static JSONObject pickVideo(SharedPreferences p, String parentId, int depth) {
        int[] budget = {80};
        JSONObject best = largestVideo(p, parentId, depth, budget);
        if (best == null) AppLog.w(TAG, "no video under " + parentId);
        return best;
    }

    private static JSONObject largestVideo(
            SharedPreferences p, String parentId, int depth, int[] budget) {
        if (budget[0] <= 0 || depth > MAX_SCAN_DEPTH) return null;
        budget[0]--;
        JSONObject r = listFolder(p, parentId);
        if (r == null) return null;
        JSONArray list = r.optJSONArray("files");
        if (list == null) return null;
        JSONObject best = null;
        long bestSize = -1;
        List<String> folders = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject f = list.optJSONObject(i);
            if (f == null) continue;
            if ("drive#folder".equals(f.optString("kind", ""))) {
                folders.add(f.optString("id", ""));
                continue;
            }
            String name = f.optString("name", "");
            if (!isVideo(name)) continue;
            long size = parseLong(f.optString("size", "0"));
            if (size > bestSize) {
                bestSize = size;
                best = f;
            }
        }
        for (String folder : folders) {
            JSONObject nested = largestVideo(p, folder, depth + 1, budget);
            if (nested == null) continue;
            long size = parseLong(nested.optString("size", "0"));
            if (size > bestSize) {
                bestSize = size;
                best = nested;
            }
        }
        return best;
    }

    private static boolean isVideo(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        for (String ext : VIDEO_EXT) if (lower.endsWith(ext)) return true;
        return false;
    }

    private static String guessMime(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".ts") || lower.endsWith(".m2ts")) return "video/mp2t";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        if (lower.endsWith(".flv")) return "video/x-flv";
        return "video/mp4";
    }

    // ---------------------------------------------------------------- HTTP

    private static Http api(
            SharedPreferences p, String method, String path, JSONObject body, String captchaAction, String query)
            throws Exception {
        return api(p, method, path, body, captchaAction, query, null);
    }

    private static Http api(SharedPreferences p, String method, String path, JSONObject body,
            String captchaAction, String query, ThunderCleanupPolicy.Permission permission) throws Exception {
        if (permission != null && !permission.allowed()) throw new java.io.InterruptedIOException("清理已取消");
        String url = API + path;
        if (!TextUtils.isEmpty(query)) url += "?" + query;
        JSONObject headers = new JSONObject();
        headers.put("content-type", "application/json;charset=utf-8");
        headers.put("user-agent", PAN_UA);
        headers.put("x-client-id", CLIENT_ID);
        headers.put("x-device-id", deviceId(p));
        String access = p.getString("access", "");
        if (!TextUtils.isEmpty(access)) headers.put("authorization", "Bearer " + access);
        if (!TextUtils.isEmpty(captchaAction)) {
            String token = captcha(p, captchaAction);
            if (!TextUtils.isEmpty(token)) headers.put("x-captcha-token", token);
        }
        // Authentication/captcha lookup can take time; check again before dispatching DELETE.
        if (permission != null && !permission.allowed()) throw new java.io.InterruptedIOException("清理已取消");
        // DELETE 也要能带空 body 直发，不能被 post() 强制塞成 {}。
        if ("GET".equals(method)) return get(url, headers);
        if ("POST".equals(method)) return post(url, body == null ? new JSONObject() : body, headers);
        return request(method, url, body, headers);
    }

    private static String captcha(SharedPreferences p, String action) {
        try {
            String device = deviceId(p);
            String ts = String.valueOf(System.currentTimeMillis());
            JSONObject meta = new JSONObject();
            meta.put("package_name", PKG);
            meta.put("client_version", CLIENT_VERSION);
            meta.put("captcha_sign", captchaSign(device, ts));
            meta.put("timestamp", ts);
            meta.put("user_id", p.getString("uid", ""));
            JSONObject body = new JSONObject();
            body.put("client_id", CLIENT_ID);
            body.put("action", action);
            body.put("device_id", device);
            body.put("captcha_token", "");
            body.put("meta", meta);
            body.put("redirect_uri", "xlaccsdk01://xunlei.com/callback?state=harbor");
            JSONObject headers = new JSONObject();
            headers.put("content-type", "application/json;charset=utf-8");
            headers.put("user-agent", PAN_UA);
            headers.put("x-client-id", CLIENT_ID);
            headers.put("x-device-id", device);
            String access = p.getString("access", "");
            if (!TextUtils.isEmpty(access)) headers.put("authorization", "Bearer " + access);
            Http r = post(USER + "/v1/shield/captcha/init", body, headers);
            if (r.json == null) return "";
            return r.json.optString("captcha_token", "");
        } catch (Exception e) {
            AppLog.w(TAG, "captcha init failed", e);
            return "";
        }
    }

    private static final class Http {
        final int status;
        final JSONObject json;

        Http(int status, JSONObject json) {
            this.status = status;
            this.json = json;
        }
    }

    private static Http get(String url, JSONObject headers) throws Exception {
        return request("GET", url, null, headers);
    }

    private static Http post(String url, JSONObject body, JSONObject headers) throws Exception {
        return request("POST", url, body == null ? new JSONObject() : body, headers);
    }

    private static Http request(String method, String url, JSONObject body, JSONObject headers)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(false);
            if (headers != null) {
                for (java.util.Iterator<String> it = headers.keys(); it.hasNext(); ) {
                    String k = it.next();
                    conn.setRequestProperty(k, headers.optString(k, ""));
                }
            }
            if (body != null) {
                byte[] data = body.toString().getBytes(UTF8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(data.length);
                OutputStream out = conn.getOutputStream();
                out.write(data);
                out.close();
            }
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = readAll(in);
            JSONObject json = null;
            try {
                if (!TextUtils.isEmpty(text)) json = new JSONObject(text);
            } catch (Exception ignored) {
            }
            return new Http(status, json);
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
        in.close();
        return buf.toString("UTF-8");
    }

    private static String apiError(Http r, String fallback) {
        AppLog.w(TAG, "api error: " + fallback + " status=" + (r == null ? "?" : r.status)
                + " body=" + (r == null || r.json == null ? "-" : r.json.toString()));
        if (r != null && r.json != null) {
            String msg =
                    firstText(
                            r.json.optString("error_description"),
                            r.json.optString("error"),
                            "");
            if (!TextUtils.isEmpty(msg)) {
                if ("captcha_invalid".equals(msg)) return "迅雷校验失败，请重试";
                if ("unauthenticated".equals(msg)) return "迅雷登录已失效，请重新登录";
                return fallback + "：" + msg;
            }
        }
        return fallback + "（HTTP " + (r == null ? "?" : r.status) + "）";
    }

    // ---------------------------------------------------------------- 工具

    private static void progress(Context c, Progress p, String text) {
        if (p == null) return;
        MAIN.post(() -> p.onProgress(text));
    }

    private static void postReady(Callback cb, String url, String name, String mime) {
        if (cb == null) return;
        MAIN.post(() -> cb.onReady(url, name, mime));
    }

    private static void postError(Callback cb, String message) {
        if (cb == null) return;
        MAIN.post(() -> cb.onError(message));
    }

    private static void postResult(Reply reply, boolean ok, String message, String extra) {
        if (reply == null) return;
        MAIN.post(() -> reply.onResult(ok, message, extra));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    static String md5(String value) {
        return digest("MD5", value);
    }

    static String sha1(String value) {
        return digest("SHA-1", value);
    }

    private static String digest(String algo, String value) {
        try {
            MessageDigest md = MessageDigest.getInstance(algo);
            byte[] out = md.digest(value.getBytes(UTF8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String randomHex(int length) {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < length) sb.append(UUID.randomUUID().toString().replace("-", ""));
        return sb.substring(0, length).toLowerCase(Locale.ROOT);
    }

    private static String enc(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String firstText(String... values) {
        for (String v : values) if (!TextUtils.isEmpty(v)) return v;
        return "";
    }

    private static String describe(Exception e) {
        String msg = e.getMessage();
        if (!TextUtils.isEmpty(msg)) return msg;
        return e.getClass().getSimpleName();
    }
}
