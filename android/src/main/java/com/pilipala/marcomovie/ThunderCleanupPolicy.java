package com.pilipala.marcomovie;


/** Destructive background work never proceeds without live permission and a known owner. */
final class ThunderCleanupPolicy {
    interface Permission { boolean allowed(); }

    private ThunderCleanupPolicy() {}

    static boolean allowed(Permission setting, String owner, String currentAccount) {
        return owner != null && !owner.isEmpty() && owner.equals(currentAccount)
                && setting != null && setting.allowed();
    }
}
