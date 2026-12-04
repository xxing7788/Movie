package com.pilipala.marcomovie;

import android.view.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;

/** Executes the actual production focus policy with isolated Android View test doubles. */
public final class SearchFocusChecks {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }
    public static void main(String[] args) throws Exception {
        KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN), up = new KeyEvent(KeyEvent.ACTION_UP);
        ViewGroup row = new ViewGroup();
        View label = new View(), first = new View(), second = new View();
        label.focusable = false;
        row.children.add(label); row.children.add(first); row.children.add(second);
        int[] fallback = {0};
        check(TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_DOWN, down, row, () -> fallback[0]++),
                "Down from source tab is handled");
        check(first.requests == 1 && second.requests == 0 && label.requests == 0 && fallback[0] == 0,
                "Down enters first title suggestion, not label or results");
        check(TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_DOWN, down, row, null) && first.requests == 2,
                "Down from search button reaches title suggestion without a results fallback");
        check(!TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_DOWN, up, row, () -> fallback[0]++),
                "key-up cannot move focus twice");
        check(!TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_UP, down, row, () -> fallback[0]++),
                "other arrow keys retain normal behavior");
        check(!TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_CENTER, down, row, () -> fallback[0]++),
                "confirmation key remains available to select a title");
        first.enabled = false;
        check(TvSearchFocus.firstSuggestion(row) && second.requests == 1,
                "disabled suggestion is skipped");
        first.enabled = true; first.shown = false;
        check(TvSearchFocus.firstSuggestion(row) && second.requests == 2, "hidden suggestion is skipped");
        first.shown = true; first.acceptFocus = false;
        check(TvSearchFocus.firstSuggestion(row) && second.requests == 3,
                "a failed requestFocus tries the next suggestion");
        row.shown = false;
        int previous = first.requests + second.requests;
        check(TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_DOWN, down, row, () -> fallback[0]++)
                        && fallback[0] == 1 && previous == first.requests + second.requests,
                "hidden row falls through to results without targeting detached choices");
        check(!TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_DOWN, down, row, null),
                "search button without suggestions retains normal keyboard navigation");
        check(!TvSearchFocus.firstSuggestion(null), "not-yet-created row is safe");
        row.shown = true; row.children.clear();
        check(TvSearchFocus.down(KeyEvent.KEYCODE_DPAD_DOWN, down, row, () -> fallback[0]++)
                        && fallback[0] == 2, "empty row preserves source-tab results navigation");
        View refreshed = new View(); row.children.add(refreshed);
        check(TvSearchFocus.firstSuggestion(row) && refreshed.requests == 1,
                "asynchronous row replacement uses the current suggestion, not stale view ids");
        String source = new String(Files.readAllBytes(Paths.get(args[0],
                "android/src/main/java/com/pilipala/marcomovie/GlobalSearchScreen.java")), StandardCharsets.UTF_8);
        check(source.contains("TvSearchFocus.down(key, event, titleSuggestions, null)"),
                "real search button is wired to tested focus policy");
        check(source.contains("keyCode, event, titleSuggestions, this::focusSelectedResults)"),
                "real source tabs are wired to tested suggestion-before-results policy");
        check(source.contains("if (TvSearchFocus.firstSuggestion(titleSuggestions)) return true;"),
                "first poster row Up cannot skip the suggestion row");
        System.out.println("ALL PASS SearchFocusChecks: " + checks + " checks; View test doubles, no TV");
    }
}
