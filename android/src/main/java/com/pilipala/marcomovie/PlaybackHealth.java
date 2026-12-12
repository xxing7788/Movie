package com.pilipala.marcomovie;

import java.net.URI;
import java.util.regex.Pattern;

/** Monotonic no-progress detector. Pause/background time never consumes the grace period. */
final class PlaybackHealth {
    static final long TIMEOUT_MS = 45000L;
    // P2P preparation already has up to 24 x 2.5s of retry backoff. A general
    // 45-second watchdog must not interrupt that bounded startup on its own.
    static final long TORRENT_STARTUP_TIMEOUT_MS = 90000L;
    private static final Pattern LOCAL_TORRENT = Pattern.compile(
            "/stream/[0-9a-fA-F-]{36}/.+");
    private static final Pattern CAT_TORRENT = Pattern.compile(
            "/[0-9a-f]{64}/[0-9a-f]{64}/(?:spider/[^/]+/[^/]+/)?stream(?:\\.[A-Za-z0-9_-]+)?(?:/.*)?");
    private long lastProgress;
    private int lastPosition = -1;
    private boolean prepared;

    PlaybackHealth(long now) { lastProgress = now; }

    static boolean isTorrentStartup(String address) {
        return isTorrentStartup(address, com.pilipala.catpaw.CatPawHost.ownsPlaybackAddress(address));
    }

    static boolean isTorrentStartup(String address, boolean ownedCatPaw) {
        try {
            URI uri = new URI(address);
            if (!"http".equalsIgnoreCase(uri.getScheme()) || !ProxyAddress.isLoopbackHost(uri.getHost())
                    || uri.getUserInfo() != null || uri.getPort() < 1) return false;
            String path = uri.getRawPath();
            return path != null && (LOCAL_TORRENT.matcher(path).matches()
                    || (ownedCatPaw && CAT_TORRENT.matcher(path).matches()));
        } catch (Exception invalid) { return false; }
    }

    static boolean recoverLive(String site, boolean live, boolean catchup,
            boolean foreground, boolean expected) {
        return "live".equals(site) && live && !catchup && foreground && expected;
    }

    static int recoveryPosition(int position, int queued, int pendingSeek) {
        if (pendingSeek > 0) return pendingSeek;
        return position > 0 ? position : Math.max(0, queued);
    }

    boolean timedOut(long now, boolean shouldAdvance, int position) {
        return timedOut(now, shouldAdvance, position, false, false);
    }

    boolean timedOut(long now, boolean shouldAdvance, int position,
            boolean prepared, boolean torrent) {
        if (prepared != this.prepared) {
            lastProgress = now;
            this.prepared = prepared;
        }
        if (!shouldAdvance || position != lastPosition) {
            lastProgress = now;
            lastPosition = position;
        }
        long timeout = torrent && !prepared ? TORRENT_STARTUP_TIMEOUT_MS : TIMEOUT_MS;
        return shouldAdvance && now - lastProgress >= timeout;
    }
}
