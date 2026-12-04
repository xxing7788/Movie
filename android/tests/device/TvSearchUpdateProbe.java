package com.pilipala.marcomovie;

import android.app.*;
import android.content.*;
import android.media.AudioManager;
import android.os.*;
import android.view.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Temporary same-signed acceptance probe: actual remote events, no account/settings writes. */
public final class TvSearchUpdateProbe extends Instrumentation {
    MainActivity activity;
    GlobalSearchScreen screen;
    PhoneticSearchIndex index;
    boolean addedHotTitle;
    final CountDownLatch launched = new CountDownLatch(1);
    final JSONObject report = new JSONObject();
    final Map<String, Object> before = new HashMap<>();
    final String[] protectedKeys = {Prefs.PLAYER_ENGINE, Prefs.TUNNELED_PLAYBACK, Prefs.DECODER_MODE,
            Prefs.VIDEO_OUTPUT, Prefs.GOLD_TOKEN, Prefs.GOLD_DEVICE, Prefs.GOLD_AUTH_EXPIRED, Prefs.ORIGIN};
    int checks, originalHistory;

    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }
    @Override public void callActivityOnCreate(Activity a, Bundle state) {
        super.callActivityOnCreate(a, state);
        if (a instanceof MainActivity) { activity = (MainActivity) a; launched.countDown(); }
    }
    <T> T ui(Callable<T> work) throws Exception {
        Object[] value = {null}; Throwable[] error = {null};
        runOnMainSync(() -> { try { value[0] = work.call(); } catch (Throwable e) { error[0] = e; } });
        if (error[0] != null) throw new Exception(error[0]);
        return (T) value[0];
    }
    void check(boolean ok, String name) throws Exception {
        if (!ok) throw new AssertionError(name);
        checks++; Bundle status = new Bundle(); status.putString("check", name); sendStatus(0, status);
    }
    boolean muted() {
        return ((AudioManager) getTargetContext().getSystemService(Context.AUDIO_SERVICE))
                .isStreamMute(AudioManager.STREAM_MUSIC);
    }
    String focus() throws Exception {
        return ui(() -> {
            View v = activity.getCurrentFocus();
            return v == null || v.getTag() == null ? "" : String.valueOf(v.getTag());
        });
    }
    void down() { sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); waitForIdleSync(); }
    void up() { sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP); waitForIdleSync(); }
    void resources(String phase) throws Exception {
        String[] fds = new java.io.File("/proc/self/fd").list();
        JSONArray rows = report.optJSONArray("resource_observations");
        if (rows == null) { rows = new JSONArray(); report.put("resource_observations", rows); }
        rows.put(new JSONObject().put("phase", phase).put("uptime_ms", SystemClock.elapsedRealtime())
                .put("self_fd", fds == null ? JSONObject.NULL : fds.length)
                .put("java_stack_trace_threads", Thread.getAllStackTraces().size()));
    }

    void roundtrips(int batch) throws Exception {
        for (int round = 0; round < 10; round++) {
            ui(() -> {
                activity.openSearch(""); GlobalSearchScreen temporary = activity.searchScreen;
                if (temporary.pendingSearch != null) activity.ui.removeCallbacks(temporary.pendingSearch);
                temporary.pendingSearch = null; temporary.cancelWork(); temporary.submitted = "";
                temporary.close(); activity.home(); return null;
            });
            SystemClock.sleep(150);
            check(ui(() -> activity.current != null && activity.current.home && activity.root.isAttachedToWindow()),
                    "search_home_roundtrip_" + batch + "_" + round);
        }
        // Observe normal idle reclamation, never force GC or clear app caches.
        SystemClock.sleep(35000); resources("after_batch_" + batch + "_and_35s_idle");
    }
    Cms.Video video(String id, String title) { Cms.Video v = new Cms.Video(); v.id = id; v.title = title; return v; }

    void exercise() throws Exception {
        check(!ui(() -> activity.privateMode), "normal_public_space_without_switching_settings");
        check(activity.phoneticReady.await(12, TimeUnit.SECONDS), "phonetic_index_initialization_finished");
        index = ui(() -> activity.phonetic);
        check(index != null, "real_installed_dictionary_available");
        synchronized (index) { addedHotTitle = !index.hotTitles.containsKey("可能的爱"); }
        index.learnHotTitles(Collections.singletonList("可能的爱")); // In-memory hot list only, never persisted.
        ui(() -> {
            activity.openSearch(""); screen = activity.searchScreen;
            if (screen.pendingSearch != null) activity.ui.removeCallbacks(screen.pendingSearch);
            screen.pendingSearch = null; screen.cancelWork();
            screen.keyboard.set("knda"); screen.syncingInput = true;
            screen.input.setText("knda"); screen.syncingInput = false;
            screen.updateTitleSuggestions();
            Cms.Site site = new Cms.Site(); site.key = "local-navigation-fixture"; site.name = "本地导航检查";
            screen.results.clear(); screen.searchSites.clear(); screen.searchSites.add(site);
            screen.results.put(site.key, new GlobalSearchScreen.SourceResult(site,
                    Arrays.asList(video("one", "可能的爱"), video("two", "可能的爱（测试）")),
                    SearchCoordinator.Outcome.RESULT));
            screen.sourceCount = screen.finished = screen.matched = 1;
            screen.resetGrid(); screen.renderFilters(); screen.renderResults();
            return null;
        });
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (SystemClock.elapsedRealtime() < deadline
                && !ui(() -> screen.titleSuggestions.findViewWithTag("search-title:可能的爱") != null))
            SystemClock.sleep(100);
        check(ui(() -> screen.current()), "real_search_page_context_current");
        check(ui(() -> screen.titleSuggestions.findViewWithTag("search-title:可能的爱") != null),
                "knda_displays_real_possible_title_choice");
        check(ui(() -> !screen.matchesTitle("完全无关的推荐", "可能的爱")), "installed_Chinese_title_filter_rejects_noise");
        check(ui(() -> screen.matchesTitle("可能的爱", "knda")), "installed_initials_match_preserved");
        List<Cms.Video> filtered = SearchVariants.run("可能的爱", Collections.singletonList("可能的爱"),
                t -> SearchTitleMatch.matches(t, "可能的爱", index),
                t -> Arrays.asList(video("n", "完全无关的推荐"), video("y", "可能的爱")));
        check(filtered.size() == 1 && filtered.get(0).id.equals("y"), "installed_direct_search_filters_source_recommendations");
        check(ui(() -> activity.root.findViewWithTag("search-submit").requestFocus()), "search_button_focused");
        down(); check(focus().startsWith("search-title:"), "remote_down_from_search_enters_title_choice");
        ui(() -> { screen.filterButtons.get("").requestFocus(); return null; });
        down(); check(focus().startsWith("search-title:"), "remote_down_from_source_tab_enters_title_choice");
        down(); check(focus().startsWith("global-result:"), "remote_down_from_title_enters_poster");
        up(); check(focus().startsWith("search-title:"), "remote_up_from_first_poster_returns_to_title_choice");
        up(); check(focus().startsWith("search-filter:"), "remote_up_from_title_returns_to_source_tab");
        ui(() -> { screen.suggestionScroll.setVisibility(View.GONE); screen.filterButtons.get("").requestFocus(); return null; });
        down(); check(focus().startsWith("global-result:"), "no_title_choice_keeps_original_results_navigation");
        report.put("remote_events_tested", true).put("search_results_fixture_only", true)
                .put("real_source_search_requested", false).put("video_playback_started", false);
    }

    @Override public void onStart() {
        try {
            Context target = getTargetContext();
            Map<String, ?> initial = target.getSharedPreferences(Prefs.FILE, 0).getAll();
            for (String key : protectedKeys) before.put(key, initial.get(key));
            check(muted(), "media_muted_before_test");
            target.startActivity(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            check(launched.await(20, TimeUnit.SECONDS), "updated_activity_created");
            long deadline = SystemClock.elapsedRealtime() + 15000;
            while (SystemClock.elapsedRealtime() < deadline && ui(() -> activity.config == null
                    || !activity.layoutReady || !activity.foreground || !activity.hasWindowFocus())) SystemClock.sleep(200);
            check(ui(() -> activity.config != null), "existing_configuration_loaded_after_update");
            check(ui(() -> activity.layoutReady && activity.foreground && activity.hasWindowFocus()),
                    "normal_layout_ready_before_input");
            resources("before_search_warmup");
            originalHistory = ui(() -> activity.watchHistoryRecords().size());
            report.put("history_source_records", originalHistory)
                    .put("history_display_films", ui(() -> activity.watchHistory().size()))
                    .put("gold_login_state", ui(() -> GoldLoginServer.status(activity)))
                    .put("configured_source_count", ui(() -> activity.config.sites.size()));
            exercise();
            // Batch 1 is warmup; later equal-sized batches allow trend inspection.
            // Counts are evidence only, not an automatic leak/no-leak verdict.
            for (int batch = 1; batch <= 3; batch++) roundtrips(batch);
            report.put("resource_scope", "instrumented main-process FD and Java stack-trace threads; not kernel task count or controlled old/new memory comparison")
                    .put("resource_leak_verdict", "not_automatically_determined");
            check(ui(() -> activity.watchHistoryRecords().size()) == originalHistory, "history_records_not_changed_by_test");
            check(muted(), "media_remains_muted");
            report.put("passed", true);
        } catch (Throwable error) {
            try { report.put("passed", false).put("failure_type", error.getClass().getSimpleName())
                    .put("failure", String.valueOf(error.getMessage()).replaceAll("https?://[^\\s]+", "[URL]")); }
            catch (Exception ignored) {}
        } finally {
            try {
                if (screen != null) ui(() -> { screen.submitted = ""; screen.close(); return null; });
                if (index != null && addedHotTitle) synchronized (index) { index.hotTitles.remove("可能的爱"); }
                if (activity != null) ui(() -> { activity.home(); return null; });
                Map<String, ?> now = getTargetContext().getSharedPreferences(Prefs.FILE, 0).getAll();
                boolean same = true;
                for (String key : protectedKeys) if (!Objects.equals(before.get(key), now.get(key))) same = false;
                report.put("protected_account_and_player_settings_unchanged", same).put("checks", checks)
                        .put("saved_settings_edited", false).put("login_or_sms_attempted", false);
                if (!same) report.put("passed", false);
            } catch (Exception ignored) {}
            Bundle result = new Bundle(); result.putString("result", report.toString());
            sendStatus(0, result); finish(Activity.RESULT_OK, result);
        }
    }
}
