package com.pilipala.marcomovie;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONObject;

/** Install-only verification: opaque private-preference digests, no Activity/audio/media calls. */
public final class TvInstallSnapshotProbe extends Instrumentation {
    static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format(Locale.US, "%02x", b & 255));
        return text.toString();
    }
    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }
    @Override public void onStart() {
        JSONObject report = new JSONObject();
        try {
            File directory = new File(getTargetContext().getApplicationInfo().dataDir, "shared_prefs");
            File[] entries = directory.listFiles();
            if (entries == null) throw new IOException("Preference directory unavailable");
            Arrays.sort(entries, Comparator.comparing(File::getName));
            JSONObject digests = new JSONObject(); int count = 0;
            byte[] buffer = new byte[8192];
            for (File entry : entries) {
                if (!entry.isFile() || !entry.getName().endsWith(".xml")) continue;
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream in = new FileInputStream(entry)) {
                    int n; while ((n = in.read(buffer)) != -1) if (n > 0) digest.update(buffer, 0, n);
                }
                String identity = hex(MessageDigest.getInstance("SHA-256").digest(entry.getName().getBytes("UTF-8")));
                digests.put(identity, hex(digest.digest())); count++;
            }
            if (count == 0) throw new IOException("Existing preferences not found");
            report.put("passed", true).put("preference_file_count", count).put("preference_file_digests", digests)
                    .put("activity_started", false).put("audio_changed", false).put("playback_started", false)
                    .put("credentials_or_preference_values_exported", false);
        } catch (Exception error) {
            try { report.put("passed", false).put("failure_type", error.getClass().getSimpleName()); }
            catch (Exception ignored) { }
        }
        Bundle result = new Bundle(); result.putString("result", report.toString());
        finish(Activity.RESULT_OK, result);
    }
}
