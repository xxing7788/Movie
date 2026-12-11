// Copyright (C) 2026 Pilipala
// SPDX-License-Identifier: GPL-3.0-only
package com.pilipala.marcomovie;

import java.net.URI;

/** Public update metadata policy, also tested without Android. */
final class UpdatePolicy {
    static final long MAX_APK = 128L * 1024 * 1024;
    static final String REPOSITORY = "xxing7788/Movie";
    static final String RELEASES = "https://github.com/" + REPOSITORY + "/releases/download/";
    static final String FEED =
            "https://raw.githubusercontent.com/" + REPOSITORY + "/main/updates/";
    static final String API = "https://api.github.com/repos/" + REPOSITORY + "/";

    static String[] feeds(String channel) {
        return feeds(channel, false);
    }

    static String platform(boolean mobile) {
        return mobile ? "android-mobile" : "android-tv";
    }

    static boolean mobileEdition(String edition) {
        if ("mobile".equals(edition)) return true;
        if ("tv".equals(edition)) return false;
        throw new IllegalArgumentException("Unknown application edition");
    }

    // The public app has no preview opt-in in its UI. Only an explicit saved choice
    // may opt into the preview feed; an absent/old preference must see stable builds.
    static String configuredChannel(Object stored) {
        return "preview".equals(stored) ? "preview" : "stable";
    }

    static String[] feeds(String channel, boolean mobile) {
        if (!"stable".equals(channel) && !"preview".equals(channel))
            throw new IllegalArgumentException("channel");
        String name = platform(mobile) + ("preview".equals(channel) ? "-preview" : "");
        return new String[] {FEED + name + ".json"};
    }

    static boolean feedUrl(String value) {
        for (boolean mobile : new boolean[] {false, true})
            for (String channel : new String[] {"stable", "preview"})
                if (feeds(channel, mobile)[0].equals(value)) return true;
        return false;
    }

    static String contentApi(String feed) {
        if (!feedUrl(feed)) throw new IllegalArgumentException("Feed repository/edition");
        return API + "contents/updates/" + feed.substring(FEED.length()) + "?ref=main";
    }

    static boolean contentApiUrl(String value) {
        for (boolean mobile : new boolean[] {false, true})
            for (String channel : new String[] {"stable", "preview"})
                if (contentApi(feeds(channel, mobile)[0]).equals(value)) return true;
        return false;
    }

    static final class ArtifactRoute {
        final String tag, file;
        final boolean preview;

        ArtifactRoute(String tag, String file, boolean preview) {
            this.tag = tag;
            this.file = file;
            this.preview = preview;
        }
    }

    static ArtifactRoute artifactRoute(String canonical) {
        if (!apkUrl(canonical)) throw new IllegalArgumentException("Artifact repository");
        int slash = canonical.lastIndexOf('/');
        if (slash < RELEASES.length()) throw new IllegalArgumentException("Artifact tag");
        String file = canonical.substring(slash + 1);
        String tag = canonical.substring(RELEASES.length(), slash);
        for (boolean mobile : new boolean[] {false, true}) {
            String suffix = "-" + platform(mobile) + ".apk";
            if (!file.startsWith("Movie-") || !file.endsWith(suffix)
                    || file.length() <= 6 + suffix.length()) continue;
            String version = file.substring(6, file.length() - suffix.length());
            if (version.length() > 48
                    || !version.matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[a-zA-Z0-9.]+)?")
                    || !editionUrl(canonical, version, mobile)) continue;
            return new ArtifactRoute(tag, file, tag.equals(platform(mobile) + "-v" + version + "-preview"));
        }
        throw new IllegalArgumentException("Artifact tag/name/edition");
    }

    static String releaseApi(String canonical) {
        return API + "releases/tags/" + artifactRoute(canonical).tag;
    }

    static String assetApi(long id) {
        if (id <= 0) throw new IllegalArgumentException("Asset ID");
        return API + "releases/assets/" + id;
    }

    static boolean apiUrl(String value) {
        if (contentApiUrl(value)) return true;
        try {
            URI u = new URI(value);
            if (!"https".equals(u.getScheme()) || !"api.github.com".equals(u.getHost())
                    || u.getUserInfo() != null || u.getPort() != -1 || u.getQuery() != null
                    || u.getFragment() != null || !u.getRawPath().equals(u.getPath())
                    || !value.startsWith(API)) return false;
            String path = value.substring(API.length());
            if (path.startsWith("releases/assets/")) {
                String id = path.substring("releases/assets/".length());
                return id.matches("[1-9][0-9]{0,18}") && Long.parseLong(id) > 0;
            }
            return path.matches("releases/tags/(android-tv|android-mobile)-v[0-9]+\\.[0-9]+\\.[0-9]+(?:-[a-zA-Z0-9.]+)?(?:-preview)?")
                    && path.length() <= 100;
        } catch (Exception ignored) {
            return false;
        }
    }

    static boolean editionUrl(String url, String version, boolean mobile) {
        if (!apkUrl(url)) return false;
        String platform = platform(mobile);
        String named = "Movie-" + version + "-" + platform + ".apk";
        return url.equals(RELEASES + platform + "-v" + version + "/" + named)
                || url.equals(RELEASES + platform + "-v" + version + "-preview/" + named);
    }

    /** Keep the release's actual tag; never switch editions when retrying a download. */
    static String[] downloads(String version, boolean mobile, String primary, String github) {
        if (!editionUrl(primary, version, mobile))
            throw new IllegalArgumentException("APK edition");
        if (github != null && !github.isEmpty() && !primary.equals(github))
            throw new IllegalArgumentException("Invalid release download URL");
        // No original-project/mirror fallback: retry only this immutable artifact.
        return new String[] {primary};
    }

    static String[] downloads(String version) {
        return downloads(version, false);
    }

    static String[] downloads(String version, boolean mobile) {
        if (version == null
                || !version.matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[a-zA-Z0-9.]+)?")
                || version.length() > 48) throw new IllegalArgumentException("version");
        String file = "Movie-" + version + "-" + platform(mobile) + ".apk";
        return new String[] {
            RELEASES + platform(mobile) + "-v" + version + "/" + file
        };
    }

    static boolean apkUrl(String value) {
        try {
            URI u = new URI(value);
            return "https".equals(u.getScheme())
                    && u.getUserInfo() == null
                    && u.getPort() == -1
                    && u.getQuery() == null
                    && u.getFragment() == null
                    && ("github.com".equals(u.getHost())
                                    && u.getPath()
                                            .startsWith(
                                                    "/" + REPOSITORY + "/releases/download/")
                                    && u.getPath().endsWith(".apk"))
                    && !u.getPath().contains("..")
                    && u.getRawPath().equals(u.getPath());
        } catch (Exception e) {
            return false;
        }
    }

    static boolean transferUrl(String value) {
        try {
            URI u = new URI(value);
            String h = u.getHost();
            return "https".equals(u.getScheme())
                    && u.getUserInfo() == null
                    && u.getPort() == -1
                    && u.getFragment() == null
                    && !u.getPath().contains("..")
                    && u.getRawPath().equals(u.getPath())
                    && (("raw.githubusercontent.com".equals(h) && feedUrl(value))
                            || ("github.com".equals(h) && apkUrl(value))
                            || apiUrl(value)
                            || "release-assets.githubusercontent.com".equals(h)
                            || "objects.githubusercontent.com".equals(h));
        } catch (Exception e) {
            return false;
        }
    }

    static void validate(
            int code,
            String version,
            int minSdk,
            long size,
            String sha,
            String url,
            boolean preview,
            String channel) {
        validate(code, version, minSdk, size, sha, url, preview, channel, false);
    }

    static void validate(
            int code,
            String version,
            int minSdk,
            long size,
            String sha,
            String url,
            boolean preview,
            String channel,
            boolean mobile) {
        if (code <= 0
                || version == null
                || !version.matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[a-zA-Z0-9.]+)?")
                || version.length() > 48
                || minSdk < 23
                || minSdk > 100
                || size < 1
                || size > MAX_APK
                || sha == null
                || !sha.matches("[a-f0-9]{64}")
                || !apkUrl(url)
                || !editionUrl(url, version, mobile)
                || !url.equals(RELEASES + platform(mobile) + "-v" + version
                        + (preview ? "-preview" : "") + "/Movie-" + version
                        + "-" + platform(mobile) + ".apk")
                || (!"stable".equals(channel) && !"preview".equals(channel))
                || ("stable".equals(channel) && preview))
            throw new IllegalArgumentException("Invalid update metadata");
    }

    static boolean newer(int offered, int installed) {
        return offered > installed;
    }

    static long resumeOffset(long requested, int status, String range, long size)
            throws java.io.IOException {
        if (requested < 0 || requested >= size) throw new java.io.IOException("invalid offset");
        if (status == 200) return 0;
        if (status == 404) throw new java.io.IOException("http 404");
        if (status != 206 || requested == 0 || range == null)
            throw new java.io.IOException("invalid range response");
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matcher(range);
        try {
            if (!m.matches()
                    || Long.parseLong(m.group(1)) != requested
                    || Long.parseLong(m.group(2)) != size - 1
                    || Long.parseLong(m.group(3)) != size)
                throw new java.io.IOException("range mismatch");
        } catch (NumberFormatException e) {
            throw new java.io.IOException("range number", e);
        }
        return requested;
    }
}
