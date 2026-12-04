package com.pilipala.marcomovie;

import java.util.IdentityHashMap;

/** Diagnostic-only identity ledger. Does not belong to the production APK. */
final class BitmapAllocationTally<T> {
    private final int limit;
    private final IdentityHashMap<T, Boolean> identities = new IdentityHashMap<>();
    long knownBytes;
    int unknown;
    boolean truncated, overflow, sourceUnavailable;

    BitmapAllocationTally(int limit) {
        if (limit < 1 || limit > 100000) throw new IllegalArgumentException("finite identity budget required");
        this.limit = limit;
    }

    void add(T identity, long allocationBytes) {
        if (identity == null || identities.containsKey(identity)) return;
        if (identities.size() >= limit) { truncated = true; return; }
        identities.put(identity, Boolean.TRUE);
        if (allocationBytes < 0) { unknown++; return; }
        if (allocationBytes > Long.MAX_VALUE - knownBytes) { overflow = true; return; }
        knownBytes += allocationBytes;
    }

    int count() { return identities.size(); }
    boolean complete() { return !sourceUnavailable && !truncated && !overflow && unknown == 0; }
    Long totalBytes() { return complete() ? knownBytes : null; }
}
