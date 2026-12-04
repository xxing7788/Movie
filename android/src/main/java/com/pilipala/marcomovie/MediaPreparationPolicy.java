package com.pilipala.marcomovie;

/** Decide when bypassing the bounded prefix probe is safe; locality is not a container type. */
final class MediaPreparationPolicy {
    private MediaPreparationPolicy() {}

    static boolean fastPath(boolean disguised, boolean live, String declaredMime,
            boolean explicitHls, boolean explicitDash, boolean knownContainer,
            boolean cloudOrProxy, boolean ownedSourceProxy) {
        if (disguised) return false;
        // Native CatPaw proxies can return DASH/HLS under an extensionless /proxy/... URL.
        // Confirm the response signature instead of blindly sending an MPD to MP4 extractors.
        if (!live && !explicitHls && !explicitDash && ownedSourceProxy) return false;
        // Keep the existing no-probe behavior for known files and external signed cloud links.
        return live || declaredMime != null || explicitHls || explicitDash
                || knownContainer || cloudOrProxy;
    }
}
