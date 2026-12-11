package com.pilipala.marcomovie;

import java.util.concurrent.atomic.AtomicBoolean;

/** Synthetic consent/owner changes; no cloud requests or account data. */
public final class ThunderCleanupPolicyChecks {
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    public static void main(String[] args) {
        AtomicBoolean enabled = new AtomicBoolean(true);
        ThunderCleanupPolicy.Permission permit = enabled::get;
        check(ThunderCleanupPolicy.allowed(permit, "fixture-a", "fixture-a"), "opted in and owns entry");
        enabled.set(false);
        check(!ThunderCleanupPolicy.allowed(permit, "fixture-a", "fixture-a"),
                "disable after scheduling prevents dispatch and retries");
        enabled.set(true);
        check(!ThunderCleanupPolicy.allowed(permit, "fixture-a", "fixture-b"), "replacement account");
        check(!ThunderCleanupPolicy.allowed(permit, "fixture-a", ""), "signed-out cannot cleanup");
        check(!ThunderCleanupPolicy.allowed(permit, "", "fixture-a"), "legacy unowned retry ignored");
        check(!ThunderCleanupPolicy.allowed(permit, null, null), "missing owner cannot match null");
        check(!ThunderCleanupPolicy.allowed(null, "fixture-a", "fixture-a"), "no permission is off");
        System.out.println("PASS ThunderCleanupPolicyChecks: 7 checks; no cloud requests");
    }
}
