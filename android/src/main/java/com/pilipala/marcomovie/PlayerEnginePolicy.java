package com.pilipala.marcomovie;

/** Explicit user choice owns initial backend selection. There is no implicit "auto" engine. */
final class PlayerEnginePolicy {
    static final int EXO = 0, SYSTEM = 1, IJK = 2, MPV = 3;

    private PlayerEnginePolicy() {}

    static int initialEngine(int requested, boolean live, int sourcePlayerType) {
        // live/playerType describe source compatibility, not permission to override
        // a selected backend. Only a real playback error may enter the existing,
        // visibly announced recovery path.
        return requested >= EXO && requested <= MPV ? requested : EXO;
    }

    static boolean prefersIjk(int selected) {
        return selected == IJK;
    }
}
