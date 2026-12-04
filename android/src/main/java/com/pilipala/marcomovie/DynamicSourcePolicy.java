package com.pilipala.marcomovie;

/** Dynamic subscription episode IDs/URLs must not be treated as a permanent catalogue. */
final class DynamicSourcePolicy {
    private DynamicSourcePolicy() {}

    static boolean freshDetail(Cms.Site site) {
        if (site == null) return false;
        String api = site.api == null ? "" : site.api;
        // Gold's available resolutions depend on the current account. A guest snapshot
        // must not survive sign-in/re-login and hide the newly available lines.
        return GoldEngine.isGold(site) || site.type == 3 || site.type == 4 || site.type == 5
                || api.startsWith("catpaw://");
    }
}
