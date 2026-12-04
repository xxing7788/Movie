package com.pilipala.marcomovie;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/** Capability checks, not a source-name allowlist. No DNS, requests or preference changes. */
final class HlsPrefetchPolicy {
    private HlsPrefetchPolicy() {}

    static boolean eligible(boolean actualExo, boolean live, boolean managedLibrary,
            String address, Map<String, String> headers) {
        if (!actualExo || live || managedLibrary || !ordinaryRemote(address)) return false;
        if (headers != null) for (String key : headers.keySet()) {
            if (key != null && ("Range".equalsIgnoreCase(key) || "If-Range".equalsIgnoreCase(key)))
                return false;
        }
        return true;
    }

    static boolean ordinaryRemote(String address) {
        try {
            URI uri = new URI(address);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getUserInfo() != null || uri.getHost() == null) return false;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
            if (uri.getPort() != -1 && (uri.getPort() <= 0 || uri.getPort() > 65535)) return false;
            // Includes all numeric endpoints: LAN/NAS and plugin bridges must retain their own
            // transport, and this policy must not perform DNS just to classify them.
            if (!host.contains(".") || host.contains(":") || host.matches("[0-9.]+")
                    || host.endsWith(".localhost") || host.endsWith(".local")
                    || host.endsWith(".lan") || host.equals("localhost")) return false;
            String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
            for (String part : path.split("/"))
                if (part.equals("proxy") || part.equals("kcache") || part.equals("transcode")
                        || part.equals("transcoding")) return false;
            String query = uri.getQuery() == null ? "" : uri.getQuery().toLowerCase(Locale.ROOT);
            for (String item : query.split("&")) {
                String[] pair = item.split("=", 2);
                if (pair.length == 2 && (pair[0].equals("do") || pair[0].equals("action")
                        || pair[0].equals("ac")) && pair[1].contains("proxy")) return false;
                if (pair[0].equals("single_use") || pair[0].equals("one_time")) return false;
            }
            return true;
        } catch (Exception invalid) { return false; }
    }
}
