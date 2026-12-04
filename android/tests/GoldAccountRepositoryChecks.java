package com.pilipala.marcomovie;

import java.io.IOException;
import java.lang.reflect.Field;

/** Synthetic SharedPreferences only; the real repository performs every tested state transition. */
public final class GoldAccountRepositoryChecks {
    static int checks;
    static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks++;
    }
    interface Attempt { void run() throws Exception; }
    static void rejects(Attempt work, String name) throws Exception {
        boolean refused = false;
        try { work.run(); } catch (IOException expected) { refused = true; }
        check(refused, name);
    }

    public static void main(String[] args) throws Exception {
        GoldReloginChecks.PrefsFixture publicStore = new GoldReloginChecks.PrefsFixture();
        GoldReloginChecks.PrefsFixture privateStore = new GoldReloginChecks.PrefsFixture();
        publicStore.values.put(Prefs.GOLD_TOKEN, "synthetic-shared-token");
        privateStore.values.put(Prefs.GOLD_TOKEN, "synthetic-shared-token");
        publicStore.values.put(Prefs.GOLD_DEVICE, "synthetic-public-device");
        privateStore.values.put(Prefs.GOLD_DEVICE, "synthetic-private-device");
        publicStore.values.put("unrelated", "keep");
        GoldAccountRepository repository = new GoldAccountRepository();
        check(repository.snapshot().binding == null && repository.snapshot().token.isEmpty(),
                "unbound requests remain anonymous");
        GoldAccountRepository.Binding original = repository.bind(publicStore.prefs);
        GoldAccountRepository.Snapshot before = repository.snapshot(original);
        check(before.token.equals("synthetic-shared-token") && before.deviceId.equals("synthetic-public-device"),
                "request token and device come from one bound store");
        repository.save(original, "synthetic-shared-token");
        repository.markExpired(before, before.token);
        check(!publicStore.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, true),
                "same-text re-login revokes old expiry response");
        GoldAccountRepository.Snapshot fresh = repository.snapshot(original);
        repository.markExpired(fresh, fresh.token);
        check(publicStore.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, false), "current response can mark expiry");
        repository.save(original, "synthetic-new-token");
        check(!publicStore.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, true), "save clears expiry atomically");
        check(publicStore.prefs.getString(Prefs.GOLD_DEVICE, "").equals("synthetic-public-device")
                && publicStore.values.get("unrelated").equals("keep"), "device and unrelated preferences preserved");
        rejects(() -> repository.save(original, "null"), "invalid token rejected without replacing account");
        check(publicStore.prefs.getString(Prefs.GOLD_TOKEN, "").equals("synthetic-new-token"),
                "invalid login leaves stored token unchanged");
        GoldAccountRepository.Binding next = repository.bind(privateStore.prefs);
        rejects(() -> repository.snapshot(original), "old source cannot acquire new profile credentials");
        rejects(() -> repository.check(fresh), "old in-flight response cannot escape after profile switch");
        rejects(() -> repository.save(original, "synthetic-late-login"), "old QR cannot commit across profiles");
        repository.markExpired(before, before.token);
        check(!privateStore.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, false),
                "same token text in another profile is not an expiry target");
        check(publicStore.prefs.getString(Prefs.GOLD_TOKEN, "").equals("synthetic-new-token")
                && privateStore.prefs.getString(Prefs.GOLD_TOKEN, "").equals("synthetic-shared-token"),
                "profile switch does not copy or delete tokens");
        repository.detach(original);
        check(repository.current(next), "old Activity teardown cannot detach replacement");
        repository.detach(next);
        rejects(() -> repository.save(next, "synthetic-late-login"), "destroyed binding rejects pending QR commit");
        check(repository.current() == null, "detach releases active preference reference");
        GoldAccountRepository.Binding restored = repository.bind(publicStore.prefs);
        check(repository.snapshot(restored).token.equals("synthetic-new-token"), "new binding reads original persistent format");
        rejects(() -> repository.snapshot(original), "same-store rebinding still revokes old source identity");
        GoldReloginChecks.PrefsFixture empty = new GoldReloginChecks.PrefsFixture();
        GoldAccountRepository.Binding emptyBinding = repository.bind(empty.prefs);
        String device = repository.snapshot(emptyBinding).deviceId;
        check(!device.isEmpty() && device.equals(repository.snapshot(emptyBinding).deviceId),
                "device generated once and reused within its original store");
        check(empty.values.size() == 1 && empty.values.containsKey(Prefs.GOLD_DEVICE),
                "anonymous read does not create token or expiry fields");
        for (Class<?> type : new Class<?>[] {GoldEngine.class, GoldAccountRepository.class,
                GoldAccountRepository.Binding.class, GoldAccountRepository.Snapshot.class}) {
            for (Field field : type.getDeclaredFields())
                check(!MainActivity.class.isAssignableFrom(field.getType()), "account components do not retain Activity fields");
        }
        System.out.println("ALL PASS GoldAccountRepositoryChecks: " + checks + "; synthetic preferences only");
    }
}
