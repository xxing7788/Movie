package com.pilipala.marcomovie;

/** A late response from a closed/renewed QR must never replace a newer account token. */
final class GoldLoginSession {
    interface Commit { void run() throws Exception; }
    private long generation;
    synchronized long begin() { return ++generation; }
    synchronized long id() { return generation; }
    synchronized void invalidate() { generation++; }
    synchronized boolean current(long expected) { return expected == generation; }
    synchronized void complete(long expected, Commit commit) throws Exception {
        if (expected != generation) throw new java.io.IOException("二维码已失效，请重新扫码登录");
        commit.run();
    }
}
