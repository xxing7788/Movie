package com.pilipala.marcomovie;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Disk identity must survive process restarts without mixing subscriptions or accounts. */
final class DetailCacheIdentity {
    static String key(Cms.Config config, Cms.Site site, String id) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        add(digest, config == null ? "" : config.origin);
        add(digest, config == null ? "" : config.raw);
        add(digest, config == null ? "" : config.spider);
        add(digest, site.key);
        add(digest, site.api);
        add(digest, site.jar);
        add(digest, String.valueOf(site.type));
        add(digest, site.ext == null ? "" : site.ext.toString());
        TreeMap<String, String> headers = new TreeMap<>();
        for (Map.Entry<String, String> entry : site.headers.entrySet())
            if (entry.getKey() != null)
                headers.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            add(digest, entry.getKey());
            add(digest, entry.getValue());
        }
        add(digest, id);
        StringBuilder result = new StringBuilder(64);
        for (byte b : digest.digest()) result.append(String.format(Locale.ROOT, "%02x", b & 255));
        return result.toString();
    }

    private static void add(MessageDigest digest, String value) {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        int length = bytes.length;
        digest.update(new byte[] {(byte) (length >>> 24), (byte) (length >>> 16),
                (byte) (length >>> 8), (byte) length});
        digest.update(bytes);
    }
}
