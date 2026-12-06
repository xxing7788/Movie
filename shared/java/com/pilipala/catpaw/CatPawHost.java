package com.pilipala.catpaw;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.Locale;
import org.json.*;

/** On-device CatPaw transport. Persist logical URLs, never the local capability or port. */
public final class CatPawHost {
    public static final class UnsupportedGuardArtifactException extends IOException {
        UnsupportedGuardArtifactException() {
            super("此插件版本尚未提供本机移植适配");
        }
    }

    public static final class DrpySourceException extends IOException {
        public final String code;

        public DrpySourceException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /**
     * Raised when a CatPaw bundle refuses to resolve a line because its cloud-drive
     * credential (Quark / UC / Baidu / 115 / Aliyun) has not been configured yet.
     * The UI can offer a real login entry instead of a generic "source unavailable".
     */
    public static final class NetdiskLoginRequiredException extends IOException {
        public final String message;

        public NetdiskLoginRequiredException(String message) {
            super(message);
            this.message = message == null ? "" : message;
        }
    }

    /** Recognises the bundle's own "login required" wording, independent of HTTP status. */
    public static boolean isNetdiskLoginMessage(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        boolean credential =
                lower.contains("cookie")
                        || lower.contains("token")
                        || lower.contains("凭证")
                        || lower.contains("凭据")
                        || lower.contains("credential")
                        || lower.contains("登录")
                        || lower.contains("登陆")
                        || lower.contains("配置中心")
                        || lower.contains("授权");
        // "uc"/"pan" as bare substrings match ordinary words ("success", "panel",
        // "expand"), so gate them on a word boundary. Chinese drive names and the
        // longer latin forms are unambiguous and keep plain substring matching.
        boolean drive =
                lower.contains("夸克")
                        || lower.contains("quark")
                        || containsWord(lower, "uc")
                        || lower.contains("优汐")
                        || lower.contains("百度")
                        || lower.contains("baidu")
                        || lower.contains("阿里")
                        || lower.contains("aliyun")
                        || lower.contains("115")
                        || lower.contains("网盘")
                        || lower.contains("云盘")
                        || containsWord(lower, "pan")
                        || containsWord(lower, "123pan");
        return credential && drive;
    }

    /** True when {@code word} appears as a standalone token (letter/digit boundaries). */
    private static boolean containsWord(String lower, String word) {
        int from = 0;
        while (true) {
            int at = lower.indexOf(word, from);
            if (at < 0) return false;
            boolean leftOk = at == 0 || !Character.isLetterOrDigit(lower.charAt(at - 1));
            int end = at + word.length();
            boolean rightOk = end == lower.length() || !Character.isLetterOrDigit(lower.charAt(end));
            if (leftOk && rightOk) return true;
            from = at + 1;
        }
    }

    /**
     * Reads the bundle-owned credential file (root/hash/state/wexfnwconfig.json) to
     * report whether at least one cloud drive has a usable cookie/token configured.
     */
    public boolean netdiskConfigured(String catpawAddress) {
        // Playback reads the bundle's /pan_unified store, not just the legacy migration file.
        // Ask the live settings API first; only fall back to the file when that is inconclusive.
        try {
            JSONObject live = panConfig(catpawAddress);
            if (live != null) {
                java.util.Iterator<String> keys = live.keys();
                while (keys.hasNext()) {
                    JSONObject drive = live.optJSONObject(keys.next());
                    if (drive == null) continue;
                    java.util.Iterator<String> fields = drive.keys();
                    while (fields.hasNext()) {
                        if (drive.optString(fields.next(), "").trim().length() > 8) return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            /* HTTP unavailable: use the legacy file below. */
        }
        try {
            File config = credentialFile(catpawAddress);
            if (config == null || !config.isFile()) return false;
            JSONObject body = new JSONObject(new String(readFile(config), "UTF-8"));
            JSONObject pan = body.optJSONObject("pan");
            if (pan == null) return false;
            java.util.Iterator<String> keys = pan.keys();
            while (keys.hasNext()) {
                Object entry = pan.opt(keys.next());
                if (!(entry instanceof JSONObject)) continue;
                JSONObject drive = (JSONObject) entry;
                for (String field : new String[] {"cookie", "token", "refreshtoken"}) {
                    String value = drive.optString(field, "").trim();
                    if (value.length() > 8) return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static byte[] readFile(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            return bytes(input, 1024 * 1024);
        }
    }

    /**
     * Per-drive credential report used by the TV login wizard, so a card can tell "already
     * signed in" from "still needs the phone QR scan" without opening the bundle's web panel.
     *
     * <p>Keys are normalised to the four drives the app exposes ({@code quark}, {@code uc},
     * {@code baidu}, {@code ali}, plus {@code 115} when the bundle carries it), independent of
     * the bundle's internal naming ({@code y115}, {@code pan115}, {@code aliyun}, ...).
     */
    public java.util.Set<String> netdiskDrives(String catpawAddress) {
        java.util.LinkedHashSet<String> found = new java.util.LinkedHashSet<>();
        try {
            File config = credentialFile(catpawAddress);
            if (config == null || !config.isFile()) return found;
            JSONObject body = new JSONObject(new String(readFile(config), "UTF-8"));
            JSONObject pan = body.optJSONObject("pan");
            if (pan == null) return found;
            java.util.Iterator<String> keys = pan.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object entry = pan.opt(key);
                if (!(entry instanceof JSONObject)) continue;
                JSONObject drive = (JSONObject) entry;
                for (String field : new String[] {"cookie", "token", "refreshtoken"}) {
                    if (drive.optString(field, "").trim().length() > 8) {
                        String normalised = normaliseDrive(key);
                        if (normalised != null) found.add(normalised);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            /* Missing or half-written state file: treat every drive as signed out. */
        }
        return found;
    }

    /**
     * Live per-drive report straight from the bundle's own settings API
     * ({@code GET /website/playback/pan} behind an authorised web session). This is the store
     * playback actually reads, so it is the authority; the file scan below is only a fallback.
     */
    public java.util.Set<String> netdiskDrivesLive(String catpawAddress) {
        java.util.Set<String> result = netdiskDrivesLiveOrNull(catpawAddress);
        return result == null ? new java.util.LinkedHashSet<>() : result;
    }

    /** Null means the live store could not be read; an empty set is a confirmed empty store. */
    public java.util.Set<String> netdiskDrivesLiveOrNull(String catpawAddress) {
        java.util.LinkedHashSet<String> found = new java.util.LinkedHashSet<>();
        try {
            JSONObject config = panConfig(catpawAddress);
            if (config == null) return null;
            java.util.Iterator<String> keys = config.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject drive = config.optJSONObject(key);
                if (drive == null) continue;
                java.util.Iterator<String> fields = drive.keys();
                while (fields.hasNext()) {
                    if (drive.optString(fields.next(), "").trim().length() > 8) {
                        String normalised = normaliseDrive(key);
                        if (normalised != null) found.add(normalised);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        return found;
    }

    /**
     * Reads the bundle's unified pan configuration ({@code pan_unified}) through the settings
     * page's own GET route, or null when the bundle cannot be reached.
     */
    public JSONObject panConfig(String catpawAddress) throws Exception {
        java.util.Map<String, String> cookies = new java.util.LinkedHashMap<>();
        String origin = authorizeSession(catpawAddress, cookies);
        String body = webCall(origin + "/website/playback/pan", "GET", null, cookies);
        JSONObject response = new JSONObject(body);
        if (response.optInt("code", -1) != 0) return null;
        JSONObject data = response.optJSONObject("data");
        return data == null ? null : data.optJSONObject("config");
    }

    /**
     * Writes the unified pan configuration the way the settings page does
     * ({@code POST /website/playback/pan} with {@code apply:true}) — the only writer the
     * runtime trusts, unlike editing state files which the node process can clobber.
     */
    public boolean savePanConfig(String catpawAddress, JSONObject config) {
        if (config == null) return false;
        try {
            java.util.Map<String, String> cookies = new java.util.LinkedHashMap<>();
            String origin = authorizeSession(catpawAddress, cookies);
            byte[] payload =
                    new JSONObject()
                            .put("config", config)
                            .put("apply", true)
                            .toString()
                            .getBytes("UTF-8");
            String body = webCall(origin + "/website/playback/pan", "POST", payload, cookies);
            return new JSONObject(body).optInt("code", -1) == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Copies credentials that already exist in one bundle to every sibling bundle.
     *
     * <p>This repairs installs that signed in before the fan-out fix: the UI could show 已登录
     * from the one bundle that held the cookie while the line the user plays belongs to another
     * bundle hash and still sees no cookie. Only the bundle's own settings API is used.
     */
    public boolean propagateDriveCredentials(java.util.List<String> addresses) {
        if (addresses == null || addresses.size() < 2) return false;
        java.util.LinkedHashMap<String, JSONObject> configs = new java.util.LinkedHashMap<>();
        for (String api : addresses) {
            if (api == null || api.trim().isEmpty() || configs.containsKey(api)) continue;
            JSONObject config = null;
            try {
                config = panConfig(api);
            } catch (Throwable ignored) {
                /* This bundle is offline; it still needs the union below. */
            }
            configs.put(api, config == null ? new JSONObject() : config);
        }
        if (configs.size() < 2) return false;
        JSONObject union = new JSONObject();
        for (JSONObject config : configs.values()) mergeNonEmpty(union, config);
        if (!hasCredential(union)) return false;
        boolean changed = false;
        for (java.util.Map.Entry<String, JSONObject> entry : configs.entrySet()) {
            JSONObject next = new JSONObject();
            mergeNonEmpty(next, entry.getValue());
            mergeNonEmpty(next, union);
            if (!next.toString().equals(entry.getValue().toString())
                    && savePanConfig(entry.getKey(), next)) changed = true;
        }
        return changed;
    }

    private static void mergeNonEmpty(JSONObject into, JSONObject from) {
        java.util.Iterator<String> sections = from.keys();
        while (sections.hasNext()) {
            String section = sections.next();
            Object value = from.opt(section);
            if (!(value instanceof JSONObject)) continue;
            JSONObject source = (JSONObject) value;
            JSONObject target = into.optJSONObject(section);
            if (target == null) {
                target = new JSONObject();
                try {
                    into.put(section, target);
                } catch (org.json.JSONException ignored) {
                    continue;
                }
            }
            java.util.Iterator<String> fields = source.keys();
            while (fields.hasNext()) {
                String field = fields.next();
                String text = source.optString(field, "").trim();
                if (text.length() > 8 && target.optString(field, "").trim().length() <= 8) {
                    try {
                        target.put(field, text);
                    } catch (org.json.JSONException ignored) {
                        /* Skip malformed fields rather than aborting the whole migration. */
                    }
                }
            }
        }
    }

    private static boolean hasCredential(JSONObject config) {
        java.util.Iterator<String> sections = config.keys();
        while (sections.hasNext()) {
            JSONObject drive = config.optJSONObject(sections.next());
            if (drive == null) continue;
            java.util.Iterator<String> fields = drive.keys();
            while (fields.hasNext()) {
                if (drive.optString(fields.next(), "").trim().length() > 8) return true;
            }
        }
        return false;
    }

    /**
     * Opens the one-shot {@code /authorize/<token>} page purely to collect the session cookie
     * the JSON routes require, and returns the origin ({@code scheme://host:port}) they live on.
     */
    private String authorizeSession(
            String catpawAddress, java.util.Map<String, String> cookies) throws Exception {
        String start = settings(catpawAddress);
        URI uri = new URI(start);
        String origin = uri.getScheme() + "://" + uri.getAuthority();
        // Follow up to three redirects by hand so Set-Cookie survives a moved session.
        String target = start;
        for (int hop = 0; hop < 4; hop++) {
            HttpURLConnection connection =
                    (HttpURLConnection) new URL(target).openConnection(Proxy.NO_PROXY);
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(15000);
            int status;
            try {
                status = connection.getResponseCode();
            } finally {
                collectCookies(connection, cookies);
            }
            if (status / 100 == 3) {
                String next = connection.getHeaderField("Location");
                connection.disconnect();
                if (next == null || next.isEmpty()) break;
                target = next.startsWith("http") ? next : origin + next;
                continue;
            }
            // Drain a little of the body so the connection can be reused/closed cleanly.
            try (InputStream in =
                    status == 200 ? connection.getInputStream() : connection.getErrorStream()) {
                if (in != null) bytes(in, 64 * 1024);
            } finally {
                connection.disconnect();
            }
            break;
        }
        if (cookies.isEmpty()) throw new IOException("CatPaw 配置会话建立失败");
        return origin;
    }

    private String webCall(
            String url,
            String method,
            byte[] body,
            java.util.Map<String, String> cookies) throws Exception {
        HttpURLConnection connection =
                (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
        try {
            StringBuilder jar = new StringBuilder();
            for (java.util.Map.Entry<String, String> cookie : cookies.entrySet()) {
                if (jar.length() > 0) jar.append("; ");
                jar.append(cookie.getKey()).append('=').append(cookie.getValue());
            }
            if (jar.length() > 0) connection.setRequestProperty("Cookie", jar.toString());
            connection.setRequestMethod(method);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(35000);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            }
            int status = connection.getResponseCode();
            collectCookies(connection, cookies);
            InputStream response =
                    status == 200 ? connection.getInputStream() : connection.getErrorStream();
            return response == null
                    ? "{}"
                    : new String(bytes(response, 1024 * 1024), "UTF-8");
        } finally {
            connection.disconnect();
        }
    }

    private static void collectCookies(
            HttpURLConnection connection, java.util.Map<String, String> cookies) {
        java.util.List<String> headers = connection.getHeaderFields().get("Set-Cookie");
        if (headers == null) return;
        for (String header : headers) {
            if (header == null) continue;
            String pair = header.split(";", 2)[0];
            int split = pair.indexOf('=');
            if (split <= 0) continue;
            cookies.put(pair.substring(0, split).trim(), pair.substring(split + 1).trim());
        }
    }

    /**
     * Writes a drive credential straight into the bundle's own state file.
     *
     * <p>The bundle normally persists it itself when its page presses "保存并生效", but that POST
     * lives in the page: if the TV closes the page a moment too early the cookie is silently lost
     * and the drive still shows as signed out. This is the durable fallback — same file, same
     * shape ({@code pan.<slot>.cookie|token}), written atomically with a .bak copy.
     */
    public boolean saveDriveCredential(
            String catpawAddress, String driveKey, String cookie, JSONObject values) {
        try {
            File config = credentialFile(catpawAddress);
            if (config == null) return false;
            File dir = config.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
            JSONObject body =
                    config.isFile()
                            ? new JSONObject(new String(readFile(config), "UTF-8"))
                            : new JSONObject();
            JSONObject pan = body.optJSONObject("pan");
            if (pan == null) {
                pan = new JSONObject();
                body.put("pan", pan);
            }
            java.util.LinkedHashMap<String, String> writes = new java.util.LinkedHashMap<>();
            if (cookie != null && cookie.trim().length() > 8) writes.put("cookie", cookie.trim());
            if (values != null) {
                java.util.Iterator<String> keys = values.keys();
                while (keys.hasNext()) {
                    String raw = keys.next();
                    String field = raw.contains(".") ? raw.substring(raw.indexOf('.') + 1) : raw;
                    String value = values.optString(raw, "").trim();
                    if (!value.isEmpty()) writes.put(field, value);
                }
            }
            if (writes.isEmpty()) return false;
            String slot = driveSlot(driveKey);
            if (slot == null) return false;
            JSONObject drive = pan.optJSONObject(slot);
            if (drive == null) {
                drive = new JSONObject();
                pan.put(slot, drive);
            }
            for (java.util.Map.Entry<String, String> write : writes.entrySet())
                drive.put(write.getKey(), write.getValue());

            if (config.isFile()) {
                try (InputStream in = new FileInputStream(config);
                        java.io.OutputStream out =
                                new java.io.FileOutputStream(new File(config.getPath() + ".bak"))) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
                }
            }
            try (java.io.OutputStream out = new java.io.FileOutputStream(config)) {
                out.write(body.toString().getBytes("UTF-8"));
                out.flush();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** The bundle's own slot name for one of the four drives the app exposes. */
    private static String driveSlot(String driveKey) {
        if (driveKey == null) return null;
        switch (driveKey.trim().toLowerCase(Locale.ROOT)) {
            case "quark":
                return "quark";
            case "uc":
                return "uc";
            case "baidu":
                return "baidu";
            case "ali":
                return "ali";
            case "115":
                return "y115";
            default:
                return null;
        }
    }

    /** Bundle state file that owns the cloud-drive credentials, or null for a bad address. */
    /**
     * Writes a credential directly into every bundle's own state files.
     *
     * <p>The bundle refuses to copy {@code /pan_unified} into a bundle that already carries its
     * own config ("bundle自帶優先"), so the HTTP apply route can silently leave the line the user
     * plays without a cookie. Writing the exact files the runtime reads bypasses that guard and
     * repairs already-signed-in installs without asking for another QR scan.
     */
    public int writeCredentialToBundleStates(String driveKey, String cookie, JSONObject values) {
        String slot = driveSlot(driveKey);
        if (slot == null) return 0;
        java.util.LinkedHashMap<String, String> fields = new java.util.LinkedHashMap<>();
        if (cookie != null && cookie.trim().length() > 8) {
            fields.put("ali".equals(slot) ? "token" : "cookie", cookie.trim());
        }
        if (values != null) {
            java.util.Iterator<String> keys = values.keys();
            while (keys.hasNext()) {
                String raw = keys.next();
                String field = raw.contains(".") ? raw.substring(raw.indexOf('.') + 1) : raw;
                String value = values.optString(raw, "").trim();
                if (value.length() > 8) fields.put(field, value);
            }
        }
        if (fields.isEmpty()) return 0;
        File[] bundles = root.listFiles();
        if (bundles == null) return 0;
        int touched = 0;
        for (File bundle : bundles) {
            if (bundle == null || !bundle.isDirectory()) continue;
            if (!new File(bundle, "index.cjs").isFile() && !new File(bundle, "drpy.json").isFile())
                continue;
            File state = new File(bundle, "state");
            if (!state.isDirectory() && !state.mkdirs()) continue;
            try {
                File config = new File(state, "wexfnwconfig.json");
                JSONObject body =
                        config.isFile()
                                ? new JSONObject(new String(readFile(config), "UTF-8"))
                                : new JSONObject();
                JSONObject pan = body.optJSONObject("pan");
                if (pan == null) {
                    pan = new JSONObject();
                    body.put("pan", pan);
                }
                JSONObject drive = pan.optJSONObject(slot);
                if (drive == null) {
                    drive = new JSONObject();
                    pan.put(slot, drive);
                }
                for (java.util.Map.Entry<String, String> field : fields.entrySet()) {
                    drive.put(field.getKey(), field.getValue());
                }
                writeAtomic(config, body.toString().getBytes("UTF-8"));
                touched++;
            } catch (Throwable ignored) {
                /* One unreadable bundle must not stop the others. */
            }
            String mapValue = fields.get("cookie");
            if ("ali".equals(slot)) mapValue = fields.get("token");
            if (mapValue == null || mapValue.trim().isEmpty()) continue;
            String mapPath = "/" + slot;
            File[] states = state.listFiles();
            if (states == null) continue;
            for (File db : states) {
                String name = db.getName();
                if (!("ABC.db.json".equals(name)
                        || "test0.db.json".equals(name)
                        || (name.startsWith("db_") && name.endsWith(".db.json")))) continue;
                try {
                    JSONObject body =
                            db.isFile()
                                    ? new JSONObject(new String(readFile(db), "UTF-8"))
                                    : new JSONObject();
                    JSONObject map = body.optJSONObject(mapPath);
                    if (map == null) {
                        map = new JSONObject();
                        body.put(mapPath, map);
                    }
                    map.put(hash(mapValue.trim().getBytes("UTF-8")), mapValue.trim());
                    writeAtomic(db, body.toString().getBytes("UTF-8"));
                } catch (Throwable ignored) {
                    /* Treat a malformed bundle state file as absent. */
                }
            }
        }
        return touched;
    }

    /** Copies every credential found in the unified store into all bundle state files. */
    public int writeUnifiedCredentialFiles(java.util.List<String> addresses) {
        if (addresses == null || addresses.isEmpty()) return 0;
        JSONObject union = new JSONObject();
        for (String api : addresses) {
            if (api == null) continue;
            try {
                JSONObject config = panConfig(api);
                if (config != null) mergeNonEmpty(union, config);
            } catch (Throwable ignored) {
            }
        }
        int touched = 0;
        String[][] candidates = {
            {"quark", "cookie"}, {"uc", "cookie"}, {"baidu", "cookie"},
            {"ali", "token"}, {"y115", "cookie"}
        };
        for (String[] candidate : candidates) {
            JSONObject section = union.optJSONObject(candidate[0]);
            String value = section == null ? "" : section.optString(candidate[1], "").trim();
            if (value.length() > 8) {
                touched += writeCredentialToBundleStates(candidate[0], value, null);
            }
        }
        return touched;
    }

    private static void writeAtomic(File file, byte[] content) throws IOException {
        File temporary = new File(file.getParentFile(), file.getName() + ".marco-tmp");
        write(temporary, content);
        if (!temporary.renameTo(file)) {
            write(file, content);
            temporary.delete();
        }
    }

    private File credentialFile(String catpawAddress) {
        try {
            URI uri = new URI(catpawAddress);
            String hash = uri.getHost();
            if (!"catpaw".equals(uri.getScheme()) || hash == null || !hash.matches("[a-f0-9]{64}"))
                return null;
            return new File(new File(new File(root, hash), "state"), "wexfnwconfig.json");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Maps the bundle's own drive slot names onto the app's four visible drives. */
    private static String normaliseDrive(String rawKey) {
        String key = rawKey == null ? "" : rawKey.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty()) return null;
        if (key.contains("quark") || key.contains("夸克")) return "quark";
        if (key.contains("uc")) return "uc";
        if (key.contains("baidu") || key.contains("百度")) return "baidu";
        if (key.contains("ali")) return "ali";
        if (key.contains("115")) return "115";
        return null;
    }

    /** Extracts a user-facing "login required" hint, or null when this is not such an error. */
    private static String netdiskHint(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String candidate = raw.trim();
        try {
            JSONObject body = new JSONObject(candidate);
            // Only treat a 200-style JSON payload as login-required when it has no usable url.
            String url = body.optString("url", "").trim();
            if (!url.isEmpty() && !"null".equalsIgnoreCase(url)) return null;
            String[] fields = {"message", "msg", "tip", "error"};
            for (String field : fields) {
                String text = body.optString(field, "").trim();
                if (isNetdiskLoginMessage(text)) return tidyHint(text);
            }
        } catch (JSONException ignored) {
            /* Plain text error body. */
        }
        return isNetdiskLoginMessage(candidate) ? tidyHint(candidate) : null;
    }

    private static String tidyHint(String text) {
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }

    /**
     * Pull a short, human-readable reason out of a non-200 bundle response. Bundles return
     * {"statusCode":500,"error":"...","message":"夸克空间不足或接口限额"}; that message is far more
     * useful than an HTTP code. Never expose raw JSON/HTML to the UI.
     */
    private static String bundleReason(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String text = raw.trim();
        try {
            JSONObject body = new JSONObject(text);
            String mapped = hostErrorText(body.optString("error", ""), body.optString("phase", ""));
            if (mapped != null) return mapped;
            for (String field : new String[] {"message", "msg", "tip", "error"}) {
                String value = body.optString(field, "").trim();
                if (value.isEmpty() || value.length() > 80 || value.indexOf('{') >= 0) continue;
                if ("Internal Server Error".equalsIgnoreCase(value)) continue;
                return value;
            }
        } catch (JSONException ignored) {
            /* Plain text body: only keep short, single-line messages. */
            if (text.length() <= 80 && text.indexOf('\n') < 0 && text.indexOf('<') < 0)
                return text;
        }
        return null;
    }

    /**
     * host.cjs answers with terse machine codes such as {@code source_request_failed}. Those
     * codes used to reach the UI verbatim, which reads like "服务器无法访问" and tells the user
     * nothing. Translate the ones we know into an actionable sentence.
     */
    private static String hostErrorText(String code, String phase) {
        if (code == null || code.isEmpty()) return null;
        if ("source_request_timeout".equals(code))
            return "片源解析超时（磁力/网盘线路需要更长时间），请重试或换一条线路";
        if ("source_request_failed".equals(code))
            return "片源解析失败，请重试或换一条线路";
        if ("source_runtime_unavailable".equals(code)) return "片源插件尚未就绪，请稍后重试";
        if ("source_init_failed".equals(code)) return "片源初始化失败，请重试";
        if ("source_response_failed".equals(code)) return "片源没有返回可用数据，请重试";
        if ("route_not_exposed".equals(code)) return "片源没有开放这条播放接口，无法播放该线路";
        if ("settings_unavailable".equals(code)) return "片源配置中心暂不可用，请重试";
        if ("forbidden".equals(code)) return "片源拒绝了本次请求，请重试";
        return null;
    }

    private static final java.util.Set<String> NO_EXT_GUARD_ADAPTERS =
            new java.util.HashSet<>(
                    java.util.Arrays.asList(
                            "dm84-v1", "auete-v1", "bttwoo-v1", "appgz-v1", "fy-v1"));

    private static final java.util.Set<String> REQUIRED_EXT_GUARD_ADAPTERS =
            new java.util.HashSet<>(java.util.Arrays.asList("t4-v1", "apptt-v1"));

    private static final java.util.Set<String> OPTIONAL_EXT_GUARD_ADAPTERS =
            new java.util.HashSet<>(
                    java.util.Arrays.asList(
                            "jpys-v1",
                            "jpj-v1",
                            "nmyswv-v1",
                            "hmys-v1",
                            "app99-v1",
                            "appsx-v1",
                            "newcz-v1",
                            "libvio-v1",
                            "ygp-v1",
                            "kanqiu-v1",
                            "doubao-v1",
                            "livegz-v1",
                            "alllive-v1",
                            "tingshu275-v1",
                            "yueting-v1",
                            "seedhub-v1",
                            "szps-v1",
                            "ypanso-v1",
                            "bpanso-v1",
                            "kkss-v1",
                            "uuss-v1",
                            "jumitv-v1",
                            "wexappv7-v1",
                            "wexguazi-v1",
                            "wexduboku-v1",
                            "wexwencai-v1",
                            "wexfengye-v1",
                            "wexjianpian-v1",
                            "wexjuxiafan-v1",
                            "wexrebo-v1",
                            "wexbobo-v1",
                            "wexikanbot-v1",
                            "wexyiys-v1",
                            "wexhanxiaoquan-v1",
                            "wexduoduo-v1",
                            "wexhuban-v1",
                            "wexkuaiying-v1",
                            "wexlabi-v1",
                            "wexmuou-v1",
                            "wexshandian-v1",
                            "wexxiaopan-v1",
                            "wexzhizhen-v1",
                            "wexwogg-v1",
                            "wexhuajuan-v1",
                            "wexjutou-v1",
                            "wexzhinan-v1",
                            "wexwoniu-v1",
                            "wexpianku-v1",
                            "wexqiwei-v1",
                            "wexyidong-v1",
                            "wexaipanso-v1",
                            "wexhaiyin-v1",
                            "wexquanpan-v1",
                            "wexkaka-v1",
                            "wexmodu-v1",
                            "wexhaokan-v1",
                            "wexqimiao-v1",
                            "wexkuwoa-v1",
                            "wexqingting-v1",
                            "wexsportguazi-v1",
                            "wexkafei-v1",
                            "wexkanqiutong-v1",
                            "wexkanqiu-v1",
                            "wexwwe-v1"));

    private static String drpyErrorMessage(String code) {
        if ("drpy_verification_required".equals(code)) return "此片源需要完成网站验证码，暂时无法加载";
        if ("drpy_action_invalid".equals(code)) return "验证码已失效或格式不正确，请刷新后重试";
        if ("drpy_verification_unavailable".equals(code)) return "暂时无法获取验证码图片，请稍后重试";
        if ("drpy_unsupported_filter".equals(code)) return "此片源不支持当前筛选条件";
        if ("drpy_invalid_id".equals(code)) return "此片源的影片标识无效，请重新打开影片";
        if ("drpy_local_proxy_not_supported".equals(code)) return "此片源需要的本地代理暂不支持";
        if ("drpy_media_protocol".equals(code)) return "此片源返回的播放地址协议暂不支持";
        if ("drpy_media_unresolved".equals(code)) return "此片源暂未解析出可播放地址";
        if ("drpy_source_origin".equals(code)) return "此片源返回了不支持的跨站目录";
        if ("drpy_source_unavailable".equals(code)) return "此片源暂时无法访问";
        if ("drpy_source_response".equals(code)) return "此片源返回了无法识别的数据";
        if ("drpy_crypto_invalid".equals(code)) return "此片源的加密响应暂不兼容";
        if ("drpy_authentication_required".equals(code)) return "此片源的访问认证尚未通过";
        if ("drpy_filter_not_supported".equals(code)) return "此片源不支持当前筛选条件";
        if ("drpy_local_module_missing".equals(code)) return "本地规则包缺少依赖文件，请导入完整的规则包";
        if ("drpy_http_timeout".equals(code)) return "连接片源服务器超时，请稍后重试或切换其他片源";
        if ("drpy_http_connection_failed".equals(code)) return "无法连接片源服务器，该站点可能暂时离线或受当前网络限制";
        if ("drpy_http_response_failed".equals(code)) return "读取片源服务器响应失败，请稍后重试";
        if ("drpy_http_response_too_large".equals(code)) return "片源返回的数据超过大小上限";
        if ("drpy_http_encoding".equals(code)) return "片源响应编码异常，暂时无法解析";
        if ("drpy_http_headers".equals(code)) return "片源请求头格式不受支持";
        if ("drpy_http_method".equals(code)) return "片源请求方式不受支持";
        if ("drpy_http_body_too_large".equals(code)) return "片源请求体超过大小上限";
        if ("drpy_http_protocol".equals(code)) return "片源请求地址协议不受支持";
        if ("drpy_redirect_credentials".equals(code)) return "片源重定向包含不安全的认证信息";
        if ("drpy_http_redirect_limit".equals(code)) return "片源服务器重定向次数过多";
        if ("drpy_http_redirect".equals(code)) return "片源服务器返回了无效的重定向地址";
        if ("drpy_http_request".equals(code)) return "片源网络请求参数无效";
        if ("drpy_http_response".equals(code)) return "片源服务器返回了异常响应";
        if ("drpy_execution_timeout".equals(code)) return "片源脚本加载超时，请重试或切换其他片源";
        if ("drpy_source_failed".equals(code)) return "片源线路暂时无法返回有效数据，请稍后重试或切换其他片源";
        if ("drpy_host_error".equals(code)) return "片源本地运行环境处理失败，请重试";
        if ("drpy_storage_key".equals(code)) return "片源本地缓存键无效";
        if ("drpy_storage_action".equals(code)) return "片源本地缓存操作不受支持";
        if ("drpy_storage_limit".equals(code)) return "片源本地缓存超出容量限制";
        if ("drpy_random_size".equals(code)) return "片源随机参数长度无效";
        if ("drpy_rule_missing".equals(code)) return "片源规则尚未初始化完成，请重试";
        if ("drpy_async_result".equals(code)) return "片源异步响应格式异常";
        if ("drpy_result".equals(code)) return "片源返回结果超过大小上限或格式无效";
        if ("drpy_proxy_result".equals(code)) return "片源代理响应格式不受支持";
        return null;
    }

    private static final class BootstrapBusyException extends IOException {
        BootstrapBusyException() {
            super("插件解析繁忙（bootstrap_busy）");
        }
    }

    private static void checkBootstrapInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("插件解析已取消");
    }

    public interface ConnectionObserver {
        void opened(HttpURLConnection connection) throws IOException;

        void closed(HttpURLConnection connection);
    }

    public static final String DRPY_RUNTIME = "drpy2-ca23ffdb-1";
    private static volatile String endpoint;
    private final Context context;
    private final File root;

    public CatPawHost(Context context) {
        this.context = context.getApplicationContext();
        root = new File(this.context.getFilesDir(), "catpaw");
    }

    /**
     * Origin is browser provenance on our loopback router, not upstream media metadata.
     * Strip it (and a misleading Host) ONLY for this process's exact capability URL.
     * The router's browser-Origin rejection stays enabled; remote CDN headers stay intact.
     */
    public static java.util.Map<String, String> playbackHeaders(
            String address, java.util.Map<String, String> original) {
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        if (original != null) headers.putAll(original);
        if (ownsPlaybackAddress(address)) {
            java.util.Iterator<String> names = headers.keySet().iterator();
            while (names.hasNext()) {
                String name = names.next();
                if ("Origin".equalsIgnoreCase(name) || "Host".equalsIgnoreCase(name)) names.remove();
            }
        }
        return headers;
    }

    /** Positive identity check; never treat an arbitrary localhost service as our media router. */
    public static boolean ownsPlaybackAddress(String address) {
        String current = endpoint;
        if (current == null || address == null) return false;
        try {
            URI base = new URI(current), target = new URI(address);
            if (!"http".equals(target.getScheme()) || !"127.0.0.1".equals(target.getHost())
                    || target.getUserInfo() != null || target.getPort() != base.getPort()) return false;
            String prefix = base.getRawPath() + "/";
            String path = target.getRawPath();
            if (path == null || !path.startsWith(prefix)
                    || !path.substring(prefix.length()).matches("[a-f0-9]{64}/.+")) return false;
            for (String part : target.getPath().split("/"))
                if (".".equals(part) || "..".equals(part)) return false;
            return true;
        } catch (Exception ignored) { return false; }
    }

    public static boolean isBundle(String code) {
        return code.contains("catServerFactory") && code.contains("catDartServerPort");
    }

    private static byte[] bytes(InputStream input, int maximum) throws IOException {
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > maximum) throw new IOException("CatPaw 响应过大");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        } finally {
            input.close();
        }
    }

    private static void write(File file, byte[] content) throws IOException {
        FileOutputStream stream = new FileOutputStream(file);
        try {
            stream.write(content);
            stream.getFD().sync();
        } finally {
            stream.close();
        }
    }

    private static String hash(byte[] content) throws Exception {
        StringBuilder digest = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(content))
            digest.append(String.format(Locale.US, "%02x", b & 255));
        return digest.toString();
    }

    private void stageDrpyAssets() throws Exception {
        JSONObject manifest =
                new JSONObject(
                        new String(
                                bytes(context.getAssets().open("catpaw/drpy-assets.json"), 65536),
                                "UTF-8"));
        if (manifest.optInt("version") != 1 || !DRPY_RUNTIME.equals(manifest.optString("runtime")))
            throw new IOException("DRPY 运行资源版本不匹配");
        JSONArray files = manifest.getJSONArray("files");
        if (files.length() < 5 || files.length() > 32) throw new IOException("DRPY 运行资源清单无效");
        java.util.Map<String, byte[]> verified = new java.util.LinkedHashMap<>();
        int total = 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject entry = files.getJSONObject(i);
            String name = entry.getString("name");
            long size = entry.optLong("bytes", -1);
            if (!name.matches("drpy[-A-Za-z0-9._]+")
                    || name.equals("drpy-assets.json")
                    || verified.containsKey(name)
                    || size <= 0
                    || size > 4 * 1024 * 1024) throw new IOException("DRPY 运行资源路径或大小无效");
            byte[] data = bytes(context.getAssets().open("catpaw/" + name), 4 * 1024 * 1024);
            if (data.length != size || !hash(data).equals(entry.optString("sha256")))
                throw new IOException("DRPY 运行资源校验失败");
            total += data.length;
            if (total > 16 * 1024 * 1024) throw new IOException("DRPY 运行资源超过大小限制");
            verified.put(name, data);
        }
        for (String required :
                new String[] {
                    "drpy-worker.cjs",
                    "drpy-http.cjs",
                    "drpy-schema.cjs",
                    "drpy-core.js",
                    "drpy-dependencies.js"
                }) if (!verified.containsKey(required)) throw new IOException("DRPY 运行资源不完整");
        for (java.util.Map.Entry<String, byte[]> entry : verified.entrySet())
            write(new File(root, entry.getKey()), entry.getValue());
    }

    private String start() throws Exception {
        synchronized (CatPawHost.class) {
            if (endpoint != null) return endpoint;
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法创建 CatPaw 本机目录");
            CatPawBridge.start(root);
            for (String name : new String[] {"host.cjs", "fetch.cjs"}) {
                write(
                        new File(root, name),
                        bytes(context.getAssets().open("catpaw/" + name), 1024 * 1024));
            }
            stageDrpyAssets();
            File ready = new File(root, "ready.json");
            NodeRuntime.start(
                    context,
                    new File(root, "host.cjs").getAbsolutePath(),
                    root.getAbsolutePath(),
                    ready.getAbsolutePath());
            long deadline = System.nanoTime() + 12000000000L;
            while (System.nanoTime() < deadline) {
                if (ready.isFile()) {
                    JSONObject state =
                            new JSONObject(
                                    new String(bytes(new FileInputStream(ready), 1024), "UTF-8"));
                    int port = state.optInt("port");
                    String secret = state.optString("secret");
                    if (port > 0 && port < 65536 && secret.matches("[a-f0-9]{64}")) {
                        endpoint = "http://127.0.0.1:" + port + "/" + secret;
                        return endpoint;
                    }
                }
                Thread.sleep(40);
            }
            throw new IOException("CatPaw 本机服务启动失败");
        }
    }

    public String resolve(String address) throws Exception {
        URI uri = new URI(address);
        String hash = uri.getHost();
        if (!"catpaw".equals(uri.getScheme())
                || hash == null
                || !hash.matches("[a-f0-9]{64}")
                || uri.getUserInfo() != null
                || uri.getPort() != -1) throw new IOException("CatPaw 本机地址无效");
        for (String part : uri.getPath().split("/"))
            if (part.equals("..") || part.equals(".")) throw new IOException("CatPaw 路径无效");
        File folder = new File(root, hash);
        boolean drpy = new File(folder, "drpy.json").isFile();
        if (!new File(folder, "index.cjs").isFile() && !drpy)
            throw new IOException("此设备没有对应的 CatPaw 服务包，请重新导入原订阅");
        if (drpy
                && !uri.getPath().equals("/api/drpy")
                && !uri.getPath().equals("/_release")
                && !uri.getPath().equals("/proxy")) throw new IOException("DRPY 本机请求路径无效");
        return start()
                + "/"
                + hash
                + uri.getRawPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    public String read(String address) throws Exception {
        return read(address, "GET");
    }

    /** Let the Android caller cancel its local socket when a page/request is abandoned. */
    public String read(String address, ConnectionObserver observer) throws Exception {
        return read(address, "GET", null, observer);
    }

    public String settings(String address) throws Exception {
        URI logical = new URI(address);
        String raw = read("catpaw://" + logical.getHost() + "/_manage", "POST");
        URI url = new URI(new JSONObject(raw).getString("url"));
        if (!"http".equals(url.getScheme())
                || !"127.0.0.1".equals(url.getHost())
                || !url.getPath().startsWith("/authorize/"))
            throw new IOException("CatPaw 配置页面启动失败");
        return url.toString();
    }

    private String read(String address, String method) throws Exception {
        return read(address, method, null);
    }

    public String post(String address, JSONObject body) throws Exception {
        return read(address, "POST", body.toString().getBytes("UTF-8"));
    }

    public String post(String address, JSONObject body, ConnectionObserver observer)
            throws Exception {
        return read(address, "POST", body.toString().getBytes("UTF-8"), observer);
    }

    /** Decode only a reviewed imported artifact; never execute its Android bytecode. */
    public JSONObject bootstrapGuard(byte[] artifact, ConnectionObserver observer)
            throws Exception {
        return bootstrapGuard(artifact, "dm84-v1", observer);
    }

    public JSONObject bootstrapGuard(byte[] artifact, String adapter, ConnectionObserver observer)
            throws Exception {
        return bootstrapGuard(artifact, adapter, null, observer);
    }

    public JSONObject bootstrapGuard(
            byte[] artifact, String adapter, String extension, ConnectionObserver observer)
            throws Exception {
        checkBootstrapInterrupted();
        boolean requiresExt = REQUIRED_EXT_GUARD_ADAPTERS.contains(adapter);
        boolean optionalExt = OPTIONAL_EXT_GUARD_ADAPTERS.contains(adapter);
        if (!requiresExt && !optionalExt && !NO_EXT_GUARD_ADAPTERS.contains(adapter))
            throw new IOException("未知插件移植适配器");
        if (requiresExt) {
            if (extension == null
                    || extension.trim().isEmpty()
                    || extension.getBytes("UTF-8").length > 16 * 1024)
                throw new IOException("插件扩展配置无效");
        } else if (optionalExt) {
            if (extension != null && extension.getBytes("UTF-8").length > 16 * 1024)
                throw new IOException("插件扩展配置无效");
        } else if (extension != null) {
            throw new IOException("插件扩展配置无效");
        }
        if (artifact.length == 0 || artifact.length > 16 * 1024 * 1024)
            throw new IOException("移植插件包超过大小限制");
        String artifactHash = hash(artifact);
        File imports = new File(root, "imports");
        synchronized (CatPawHost.class) {
            if (!imports.isDirectory() && !imports.mkdirs()) throw new IOException("插件导入目录不可用");
            File stored = new File(imports, artifactHash + ".jar");
            if (stored.isFile()) {
                if (!hash(bytes(new FileInputStream(stored), 16 * 1024 * 1024))
                        .equals(artifactHash)) throw new IOException("已导入插件内容校验失败");
            } else {
                File temporary = File.createTempFile("import-", ".tmp", imports);
                try {
                    write(temporary, artifact);
                    if (!temporary.renameTo(stored)) throw new IOException("无法保存导入插件");
                    stored.setReadOnly();
                } finally {
                    temporary.delete();
                }
            }
        }
        byte[] body =
                new JSONObject()
                        .put("version", 1)
                        .put("adapter", adapter)
                        .put("artifactHash", artifactHash)
                        .put("extension", extension)
                        .toString()
                        .getBytes("UTF-8");
        String target = start() + "/_port-bootstrap";
        long deadline = System.nanoTime() + 2000000000L;
        int backoffMs = 80;
        while (true) {
            checkBootstrapInterrupted();
            try {
                return requestBootstrap(target, body, observer);
            } catch (BootstrapBusyException busy) {
                checkBootstrapInterrupted();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw busy;
                try {
                    Thread.sleep(Math.min(backoffMs, Math.max(1, remaining / 1000000L)));
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("插件解析已取消");
                }
                backoffMs = Math.min(250, backoffMs * 2);
            }
        }
    }

    private JSONObject requestBootstrap(String target, byte[] body, ConnectionObserver observer)
            throws Exception {
        checkBootstrapInterrupted();
        HttpURLConnection connection =
                (HttpURLConnection) new URL(target).openConnection(Proxy.NO_PROXY);
        try {
            if (observer != null) observer.opened(connection);
            connection.setRequestMethod("POST");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(10000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            InputStream response =
                    status == 200 ? connection.getInputStream() : connection.getErrorStream();
            String raw =
                    response == null
                            ? "{}"
                            : new String(
                                    bytes(response, status == 200 ? 8 * 1024 * 1024 : 65536),
                                    "UTF-8");
            checkBootstrapInterrupted();
            JSONObject result;
            try {
                result = new JSONObject(raw);
            } catch (JSONException malformed) {
                throw new IOException("插件移植服务响应格式无效", malformed);
            }
            if (status == 422
                    && result.length() == 1
                    && "guard_artifact_unsupported".equals(result.optString("error")))
                throw new UnsupportedGuardArtifactException();
            if (status == 429
                    && result.length() == 1
                    && "bootstrap_busy".equals(result.optString("error")))
                throw new BootstrapBusyException();
            if (status != 200) throw new IOException("插件移植服务拒绝处理（HTTP " + status + "）");
            if (result.length() != 3
                    || !(result.opt("version") instanceof Number)
                    || result.getDouble("version") != 1
                    || !(result.opt("rule") instanceof String)
                    || !(result.opt("origin") instanceof String)
                    || result.getString("rule").trim().isEmpty()
                    || result.getString("rule").getBytes("UTF-8").length > 6 * 1024 * 1024)
                throw new IOException("插件移植服务响应字段无效");
            URI origin = new URI(result.getString("origin"));
            if (!("http".equals(origin.getScheme()) || "https".equals(origin.getScheme()))
                    || origin.getHost() == null
                    || origin.getUserInfo() != null
                    || origin.getFragment() != null
                    || origin.toString().length() > 8192) throw new IOException("插件移植服务返回无效来源");
            return result;
        } finally {
            if (observer != null) observer.closed(connection);
            connection.disconnect();
        }
    }

    public void release(String address) throws Exception {
        URI logical = new URI(address);
        read("catpaw://" + logical.getHost() + "/_release", "POST");
    }

    private String read(String address, String method, byte[] body) throws Exception {
        return read(address, method, body, null);
    }

    private String read(String address, String method, byte[] body, ConnectionObserver observer)
            throws Exception {
        URI logical = new URI(address);
        HttpURLConnection connection =
                (HttpURLConnection) new URL(resolve(address)).openConnection(Proxy.NO_PROXY);
        try {
            if (observer != null) observer.opened(connection);
            connection.setRequestMethod(method);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8000);
            // Play requests must outlive the host's own play budget. Magnet sources spend
            // tens of seconds resolving torrent metadata before they can answer, so a 35s
            // read timeout cut the connection before the bundle could ever reply.
            String logicalQuery = logical.getRawQuery();
            boolean playRequest =
                    logicalQuery != null
                            && (logicalQuery.contains("play=") || logicalQuery.contains("_mm_live="));
            // 详情（ac=detail&ids=...）对磁力片源同样要等种子元数据，读超时跟着放宽，
            // 否则宿主放行了、连接却被客户端先掐断。
            boolean detailRequest =
                    logicalQuery != null && logicalQuery.contains("ids=");
            connection.setReadTimeout(
                    "/api/drpy".equals(logical.getPath())
                            ? 45000
                            : (playRequest || detailRequest ? 155000 : 35000));
            if (body != null) {
                if (body.length > 4 * 1024 * 1024) throw new IOException("DRPY 请求超过大小限制");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            }
            int status = connection.getResponseCode();
            if ("/api/drpy".equals(logical.getPath()) && status == 422) {
                InputStream input = connection.getErrorStream();
                String rawError =
                        input == null ? "{}" : new String(bytes(input, 16 * 1024), "UTF-8");
                String code = null;
                try {
                    Object value = new JSONObject(rawError).opt("error");
                    if (value instanceof String) code = (String) value;
                } catch (JSONException ignored) {
                    /* Do not expose untrusted response content. */
                }
                String message = drpyErrorMessage(code);
                if (message != null) throw new DrpySourceException(code, message);
            }
            if (status != 200) {
                InputStream errorInput = connection.getErrorStream();
                String detail =
                        errorInput == null
                                ? ""
                                : new String(bytes(errorInput, 64 * 1024), "UTF-8");
                if (status == 504) {
                    try {
                        JSONObject error = new JSONObject(detail);
                        if ("source_request_timeout".equals(error.optString("error"))) {
                            String phase = error.optString("phase");
                            if (playRequest && "source".equals(phase))
                                throw new IOException(
                                        "磁力线路解析超时：这类片源要先连上做种节点才能播放，"
                                                + "请重试，或在「选集与线路」里换一条线路");
                            throw new IOException("片源" + ("init".equals(phase) ? "初始化"
                                    : "home_vod".equals(phase) ? "推荐列表" : "数据请求")
                                    + "超时，请稍后重试或切换片源");
                        }
                    } catch (JSONException ignored) { /* Keep generic HTTP diagnostics. */ }
                }
                String hint = netdiskHint(detail);
                if (hint != null) throw new NetdiskLoginRequiredException(hint);
                // Surface the bundle's own, actionable reason (e.g. "夸克空间不足或接口限额")
                // instead of collapsing every failure into a generic timeout the user cannot act on.
                String reason = bundleReason(detail);
                android.util.Log.w("CatPawHost", "play HTTP " + status + " reason=" + reason);
                throw new IOException(
                        reason != null
                                ? "片源返回：" + reason
                                : "CatPaw 线路请求失败（HTTP " + status + "）");
            }
            String raw = new String(bytes(connection.getInputStream(), 16 * 1024 * 1024), "UTF-8");
            String translated = raw.replace(endpoint + "/" + logical.getHost(), "catpaw://" + logical.getHost());
            // A play result can be HTTP 200 yet carry an empty url plus a login-required message.
            String query = logical.getRawQuery();
            if (query != null && query.contains("play=")) {
                String hint = netdiskHint(translated);
                if (hint != null) throw new NetdiskLoginRequiredException(hint);
            }
            return translated;
        } finally {
            if (observer != null) observer.closed(connection);
            connection.disconnect();
        }
    }

    public String installDrpy(JSONObject manifest) throws Exception {
        String rule = manifest.optString("rule");
        JSONObject headers = manifest.optJSONObject("headers");
        String origin = manifest.optString("origin");
        int timeout = manifest.optInt("requestTimeoutMs", 10000);
        if (!"drpy".equals(manifest.optString("kind"))
                || manifest.optInt("version") != 1
                || !DRPY_RUNTIME.equals(manifest.optString("runtime"))
                || !manifest.optString("sourceId").matches("[a-f0-9]{64}")
                || !(manifest.opt("rule") instanceof String)
                || rule.trim().isEmpty()
                || rule.getBytes("UTF-8").length > 6 * 1024 * 1024
                || !(manifest.opt("origin") instanceof String)
                || origin.length() > 8192
                || headers == null
                || timeout < 100
                || timeout > 15000) throw new IOException("DRPY 规则清单无效");
        URI location = new URI(origin);
        if (!("http".equals(location.getScheme())
                        || "https".equals(location.getScheme())
                        || "pkg".equals(location.getScheme()))
                || location.getHost() == null
                || location.getHost().isEmpty()
                || location.getUserInfo() != null
                || location.getFragment() != null) throw new IOException("DRPY 规则来源地址无效");
        if (headers.length() > 64) throw new IOException("DRPY 请求头过多");
        java.util.Iterator<String> keys = headers.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = headers.opt(key);
            if (!(value instanceof String)
                    || !key.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
                    || key.matches("(?i:host|content-length|connection|transfer-encoding)")
                    || ((String) value).length() > 8192
                    || ((String) value).contains("\r")
                    || ((String) value).contains("\n")
                    || ((String) value).contains("\0")) throw new IOException("DRPY 请求头无效");
        }
        byte[] content = manifest.toString().getBytes("UTF-8");
        if (content.length > 16 * 1024 * 1024) throw new IOException("DRPY 规则清单超过大小限制");
        String id = hash(content);
        File folder = new File(root, id);
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("无法保存 DRPY 规则");
        File target = new File(folder, "drpy.json");
        synchronized (CatPawHost.class) {
            if (target.isFile()) {
                if (!hash(bytes(new FileInputStream(target), 16 * 1024 * 1024)).equals(id))
                    throw new IOException("已保存的 DRPY 规则校验失败");
            } else {
                File staging = new File(folder, "drpy.tmp");
                write(staging, content);
                if (!staging.renameTo(target)) throw new IOException("DRPY 规则保存失败");
            }
        }
        return "catpaw://" + id + "/api/drpy";
    }

    public String install(String source) throws Exception {
        return installUpdated(source, null);
    }

    /** Old imports may have no URL metadata. Re-enumerate their own installed service instead. */
    public String refreshInstalled(String bundleHash) throws Exception {
        return installUpdated(installedBundle(root, bundleHash), bundleHash);
    }

    private static String installedBundle(File root, String bundleHash) throws Exception {
        if (bundleHash == null || !bundleHash.matches("[a-f0-9]{64}"))
            throw new IOException("猫源标识无效");
        File script = new File(new File(root, bundleHash), "index.cjs");
        byte[] code = bytes(new FileInputStream(script), 16 * 1024 * 1024);
        if (!hash(code).equals(bundleHash)) throw new IOException("现有猫源服务包校验失败，原配置已保留");
        return new String(code, "UTF-8");
    }

    /** User-requested same-subscription update. Keep the old hash/state as rollback. */
    public String installUpdated(String source, String previousHash) throws Exception {
        if (!isBundle(source)) throw new IOException("没有 CatPaw 服务入口");
        byte[] code = source.getBytes("UTF-8");
        if (code.length > 16 * 1024 * 1024) throw new IOException("CatPaw 服务包超过大小限制");
        StringBuilder digest = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(code))
            digest.append(String.format(Locale.US, "%02x", b & 255));
        String hash = digest.toString();
        File folder = new File(root, hash);
        if(previousHash!=null&&previousHash.equals(hash)) {
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("猫源更新已取消");
            release("catpaw://"+previousHash+"/api/update");
        }
        if(previousHash!=null&&!previousHash.equals(hash)) {
            if(!previousHash.matches("[a-f0-9]{64}"))throw new IOException("原猫源标识无效");
            File old=new File(root,previousHash), oldState=new File(old,"state"), state=new File(folder,"state");
            if(new File(old,"index.cjs").isFile()&&!state.exists()) {
                // Stop its writer before making a consistent private state copy.
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("猫源更新已取消");
                release("catpaw://"+previousHash+"/api/update");
                if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("无法创建更新目录");
                File staging=new File(folder,"state-update.tmp");
                if(staging.exists())throw new IOException("上次更新目录未清理，请重新导入订阅");
                try {
                    if(oldState.isDirectory())copyUpdateState(oldState,staging,oldState.getCanonicalFile(),new long[]{0,0},0);
                    else if(!staging.mkdirs())throw new IOException("无法创建更新状态目录");
                    if(!staging.renameTo(state))throw new IOException("无法提交更新状态");
                    File profile=new File(old,"host-profile.json");
                    if(profile.isFile()&&profile.length()<=65536)write(new File(folder,"host-profile.json"),readFile(profile));
                }catch(Exception failure){deleteUpdateStaging(staging,folder.getCanonicalFile());throw failure;}
            }
        }
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("无法保存 CatPaw 服务包");
        File script = new File(folder, "index.cjs");
        if (!script.exists()) {
            File staging = new File(folder, "index.tmp");
            write(staging, code);
            if (!staging.renameTo(script)) throw new IOException("CatPaw 服务包保存失败");
        }
        JSONObject raw = new JSONObject(read("catpaw://" + hash + "/t4"));
        JSONArray sites = raw.getJSONArray("sites"), valid = new JSONArray();
        for (int i = 0; i < sites.length(); i++) {
            JSONObject site = sites.optJSONObject(i);
            if (site == null || !site.optString("api").startsWith("catpaw://" + hash + "/api/"))
                continue;
            site.put(
                    "key",
                    "paw_" + site.optString("key", new URI(site.getString("api")).getPath()));
            site.put("type", 4);
            valid.put(site);
        }
        if (valid.length() == 0) throw new IOException("CatPaw 没有可用的本机线路");
        JSONObject config = new JSONObject().put("sites", valid);
        // Keep explicitly declared live sources; do not invent a live endpoint
        // for every VOD site. The host has already rewritten local URLs.
        if (raw.has("lives")) config.put("lives", raw.get("lives"));
        return config.toString();
    }

    private static void copyUpdateState(File source,File target,File allowed,long[] budget,int depth)throws Exception {
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("猫源更新已取消");
        String path=source.getCanonicalPath();
        if(!(path.equals(allowed.getPath())||path.startsWith(allowed.getPath()+File.separator))||depth>8)
            throw new IOException("猫源状态路径无效");
        if(source.isDirectory()) {
            if(!target.mkdirs()&&!target.isDirectory())throw new IOException("无法复制猫源状态");
            File[] files=source.listFiles();if(files==null)throw new IOException("无法读取猫源状态");
            for(File child:files)copyUpdateState(child,new File(target,child.getName()),allowed,budget,depth+1);
        } else if(source.isFile()) {
            if(++budget[0]>512||source.length()>64L*1024*1024-budget[1])throw new IOException("猫源状态超过更新大小限制");
            try(InputStream in=new FileInputStream(source);FileOutputStream out=new FileOutputStream(target)) {
                byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1){budget[1]+=n;if(budget[1]>64L*1024*1024)throw new IOException("猫源状态超过更新大小限制");out.write(b,0,n);}out.getFD().sync();
            }
        }else throw new IOException("猫源状态包含不支持的文件");
    }
    private static void deleteUpdateStaging(File target,File parent)throws IOException {
        if(!target.getCanonicalPath().startsWith(parent.getPath()+File.separator))throw new IOException("更新清理路径无效");
        if(target.isDirectory()){File[] files=target.listFiles();if(files!=null)for(File file:files)deleteUpdateStaging(file,parent);}
        if(target.exists()&&!target.delete())throw new IOException("无法清理未完成的更新");
    }

    public void rememberSubscription(String config,String address)throws Exception {
        JSONArray sites=new JSONObject(config).optJSONArray("sites");if(sites==null)return;
        java.util.Set<String> done=new java.util.HashSet<>();
        for(int i=0;i<sites.length();i++) {
            JSONObject site=sites.optJSONObject(i);if(site==null)continue;
            URI api=new URI(site.optString("api",""));String h=api.getHost();
            if(!"catpaw".equals(api.getScheme())||h==null||!h.matches("[a-f0-9]{64}")||!done.add(h))continue;
            File folder=new File(root,h);if(!new File(folder,"index.cjs").isFile())continue;
            writeAtomic(new File(folder,"subscription.json"),new JSONObject().put("address",address).toString().getBytes("UTF-8"));
        }
    }
    public String subscriptionAddress(String hash) {
        if(hash==null||!hash.matches("[a-f0-9]{64}"))return "";
        try{return new JSONObject(new String(readFile(new File(new File(root,hash),"subscription.json")),"UTF-8")).optString("address","");}
        catch(Exception absent){return "";}
    }
}
