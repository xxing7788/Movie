package com.pilipala.marcomovie;

import org.json.JSONObject;

/** Regression for stable releases not being visible to TVs without an explicit channel. */
public final class UpdateChannelChecks {
    private static int checks;

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        for (Object missingOrStale : new Object[] {null, "", "unknown", 7, false}) {
            String channel = UpdatePolicy.configuredChannel(missingOrStale);
            check("stable".equals(channel), "absent/invalid updater choice defaults to stable");
            check(UpdatePolicy.feeds(channel, false)[0].endsWith("/android-tv.json"),
                    "unset TV channel does not fetch the old preview pointer");
        }
        check("stable".equals(UpdatePolicy.configuredChannel("stable")), "explicit stable preserved");
        check("preview".equals(UpdatePolicy.configuredChannel("preview")), "explicit preview preserved");
        JSONObject stable = UpdateEditionChecks.feed(false, "0.6.5", 107);
        UpdateRelease legacy = new UpdateRelease(stable, "preview", false);
        check(!legacy.preview && UpdatePolicy.newer(legacy.code, 105),
                "legacy preview pointer can safely alias a newer stable TV artifact");
        check(!UpdatePolicy.newer(legacy.code, 107), "same installed APK is not offered again");
        check(new UpdateRelease(stable, UpdatePolicy.configuredChannel(null), false).url.equals(legacy.url),
                "new default and legacy alias resolve the same signed release URI");
        System.out.println("ALL PASS UpdateChannelChecks: " + checks + "; no network or TV");
    }
}
