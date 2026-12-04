package com.pilipala.marcomovie;

/** Offline arithmetic/identity checks, not Android pixels, native memory or TV acceptance. */
public final class BitmapAllocationTallyChecks {
    static int checks;
    static void check(boolean value, String message) { if (!value) throw new AssertionError(message); checks++; }
    static final class EqualObject {
        public boolean equals(Object other) { return other instanceof EqualObject; }
        public int hashCode() { return 1; }
    }
    public static void main(String[] args) {
        BitmapAllocationTally<Object> tally = new BitmapAllocationTally<>(4);
        Object one = new EqualObject(), two = new EqualObject();
        tally.add(one, 120); tally.add(one, 120); tally.add(two, 80); tally.add(null, 999);
        check(tally.count() == 2 && tally.totalBytes() == 200, "identity, not equals or membership, controls deduplication");
        tally.add(new Object(), -1);
        check(tally.totalBytes() == null && tally.knownBytes == 200 && tally.unknown == 1, "unknown allocation never becomes zero total");
        tally.add(new Object(), 0);
        check(tally.count() == 4 && tally.knownBytes == 200, "known zero differs from unknown and null identity");
        tally.add(new Object(), 10);
        check(tally.truncated && tally.count() == 4 && tally.totalBytes() == null, "budget truncation cannot claim a complete total");
        tally.add(one, Long.MAX_VALUE);
        check(!tally.overflow && tally.knownBytes == 200, "duplicate identity cannot inflate the subtotal");
        BitmapAllocationTally<Object> overflow = new BitmapAllocationTally<>(3);
        overflow.add(one, Long.MAX_VALUE); overflow.add(two, 1);
        check(overflow.overflow && overflow.totalBytes() == null && overflow.knownBytes >= 0, "overflow is explicit, not wrapped negative bytes");
        BitmapAllocationTally<Object> empty = new BitmapAllocationTally<>(1);
        check(empty.complete() && empty.totalBytes() == 0, "known empty observed group is zero");
        empty.sourceUnavailable = true;
        check(empty.totalBytes() == null && empty.knownBytes == 0, "missing source is unknown, not an observed empty total");
        for (int limit : new int[] {0, -1, 100001}) {
            try { new BitmapAllocationTally<>(limit); throw new AssertionError("invalid budget accepted"); }
            catch (IllegalArgumentException expected) { check(true, "invalid finite budget rejected"); }
        }
        System.out.println("ALL PASS BitmapAllocationTallyChecks: " + checks + "; diagnostic identity arithmetic only");
    }
}
