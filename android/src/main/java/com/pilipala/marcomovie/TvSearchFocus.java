package com.pilipala.marcomovie;

import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;

/** Explicit cross-column navigation: suggestions precede results, independent of geometry. */
final class TvSearchFocus {
    private TvSearchFocus() {}

    static boolean firstSuggestion(ViewGroup suggestions) {
        if (suggestions == null || !suggestions.isShown()) return false;
        for (int i = 0; i < suggestions.getChildCount(); i++) {
            View child = suggestions.getChildAt(i);
            if (child.isShown() && child.isEnabled() && child.isFocusable()
                    && child.requestFocus()) return true;
        }
        return false;
    }

    static boolean down(int key, KeyEvent event, ViewGroup suggestions, Runnable fallback) {
        if (key != KeyEvent.KEYCODE_DPAD_DOWN || event.getAction() != KeyEvent.ACTION_DOWN)
            return false;
        if (firstSuggestion(suggestions)) return true;
        if (fallback == null) return false; // No suggestions: retain normal keyboard navigation.
        fallback.run();
        return true;
    }
}
