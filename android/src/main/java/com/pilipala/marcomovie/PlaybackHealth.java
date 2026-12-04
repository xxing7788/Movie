package com.pilipala.marcomovie;

/** Monotonic no-progress detector. Pause/background time never consumes the grace period. */
final class PlaybackHealth {
    static final long TIMEOUT_MS = 45000L;
    private long lastProgress;
    private int lastPosition = -1;

    PlaybackHealth(long now) { lastProgress = now; }

    boolean timedOut(long now, boolean shouldAdvance, int position) {
        if (!shouldAdvance || position != lastPosition) {
            lastProgress = now;
            lastPosition = position;
        }
        return shouldAdvance && now - lastProgress >= TIMEOUT_MS;
    }
}
