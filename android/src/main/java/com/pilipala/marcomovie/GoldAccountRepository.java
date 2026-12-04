package com.pilipala.marcomovie;

import android.content.SharedPreferences;
import java.io.IOException;

/** One active account-space binding, without retaining an Activity or changing persisted keys. */
final class GoldAccountRepository {
    static final class Binding {
        private final SharedPreferences prefs;
        private final GoldHttpTransport transport;
        private long revision;
        private final boolean privateMode;
        private GoldMediaContext media;
        private Binding(SharedPreferences prefs, GoldHttpTransport transport, boolean privateMode) { this.prefs = prefs; this.transport = transport; this.privateMode = privateMode; }
        boolean uses(SharedPreferences candidate) { return prefs == candidate; }
    }

    static final class Snapshot {
        final Binding binding;
        final String token, deviceId;
        final GoldHttpTransport transport;
        private final long revision;
        private Snapshot(Binding binding, long revision, String token, String deviceId, GoldHttpTransport transport) {
            this.binding = binding;
            this.revision = revision;
            this.token = token;
            this.deviceId = deviceId;
            this.transport = transport;
        }
    }

    private Binding active;

    Binding bind(SharedPreferences prefs) { return bind(prefs, false); }
    Binding bind(SharedPreferences prefs, boolean privateMode) {
        if (prefs == null) throw new IllegalArgumentException("Account store required");
        GoldMediaContext retired; Binding next;
        synchronized (this) {
            retired = active == null ? null : active.media;
            GoldHttpTransport transport = active != null && active.uses(prefs) && active.privateMode == privateMode
                    ? active.transport : new GoldHttpTransport();
            next = new Binding(prefs, transport, privateMode); active = next;
        }
        if (retired != null) retired.close();
        return next;
    }
    synchronized Binding current() { return active; }
    synchronized boolean current(Binding binding) { return binding != null && binding == active; }
    void detach(Binding binding) {
        GoldMediaContext retired = null;
        synchronized (this) { if (active == binding) { retired = active == null ? null : active.media; active = null; } }
        if (retired != null) retired.close();
    }

    synchronized Snapshot snapshot() throws IOException { return snapshot(active); }

    synchronized Snapshot snapshot(Binding expected) throws IOException {
        if (expected != active) throw stale();
        if (expected == null) return new Snapshot(null, 0, "", "marco-gold-device", new GoldHttpTransport());
        String device = expected.prefs.getString(Prefs.GOLD_DEVICE, "");
        if (device == null || device.isEmpty()) {
            device = "marco-" + Long.toHexString(System.nanoTime());
            expected.prefs.edit().putString(Prefs.GOLD_DEVICE, device).apply();
        }
        return new Snapshot(expected, expected.revision, token(expected), device, expected.transport);
    }

    synchronized void check(Snapshot snapshot) throws IOException {
        if (!requestCurrent(snapshot)) throw stale();
    }

    synchronized boolean requestCurrent(Snapshot snapshot) {
        return snapshot.binding == active && (active == null
                || snapshot.revision == active.revision && snapshot.token.equals(token(active)));
    }

    private String token(Binding binding) {
        String value = binding.prefs.getString(Prefs.GOLD_TOKEN, ""); return value == null ? "" : value;
    }

    GoldHttpTransport.Current guard(Snapshot snapshot) {
        return new GoldHttpTransport.Current() {
            public boolean allowed() { return requestCurrent(snapshot); }
            public void commit(Runnable action) {
                synchronized (GoldAccountRepository.this) { if (requestCurrent(snapshot)) action.run(); }
            }
        };
    }

    GoldMediaContext mediaContext(Binding binding) throws IOException {
        GoldMediaContext retired = null, result;
        synchronized (this) {
            if (binding == null || binding != active) throw stale();
            if (binding.media != null && !binding.media.valid()) { retired = binding.media; binding.media = null; }
            if (binding.media == null) {
                Snapshot snapshot = snapshot(binding);
                String identity = (binding.privateMode ? "private\n" : "public\n") + snapshot.deviceId + "\n" + snapshot.token;
                try {
                    byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.getBytes("UTF-8"));
                    StringBuilder key = new StringBuilder(); for (byte value : digest) key.append(String.format(java.util.Locale.ROOT,"%02x",value & 255));
                    binding.media = new GoldMediaContext(snapshot.transport, guard(snapshot), key.toString());
                } catch (java.security.GeneralSecurityException failure) { throw new IOException("Cache identity unavailable", failure); }
            }
            result = binding.media;
        }
        if (retired != null) retired.close();
        return result;
    }
    synchronized GoldMediaContext mediaContext(String id) throws IOException {
        if (active == null || active.media == null || !active.media.id.equals(id)) throw stale();
        active.media.check(); return active.media;
    }

    void save(Binding expected, String value) throws IOException {
        String token = GoldLoginState.checkedToken(value); GoldMediaContext retired;
        synchronized (this) {
            if (expected == null || expected != active) throw stale();
            retired = expected.media; expected.media = null;
            expected.revision++;
            expected.prefs.edit().putString(Prefs.GOLD_TOKEN, token)
                    .putBoolean(Prefs.GOLD_AUTH_EXPIRED, false).apply();
        }
        if (retired != null) retired.close();
    }

    synchronized void markExpired(Snapshot request, String rejectedToken) {
        Binding binding = request.binding;
        if (binding == null || binding != active || request.revision != binding.revision
                || rejectedToken == null || rejectedToken.isEmpty()
                || !rejectedToken.equals(request.token)
                || !rejectedToken.equals(binding.prefs.getString(Prefs.GOLD_TOKEN, ""))) return;
        binding.prefs.edit().putBoolean(Prefs.GOLD_AUTH_EXPIRED, true).apply();
    }

    private static IOException stale() { return new IOException("账号空间已变化，请重新打开片源或登录窗口"); }
}
