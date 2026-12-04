package com.pilipala.marcomovie;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;

/**
 * Shared "liquid glass" treatment for in-app dialogs.
 *
 * <p>{@link MainActivity#glass(View, float)} already gives a panel the real backdrop blur, but on
 * a dark 10-foot UI that blur alone reads as "flat dark card": there is no highlight, so nothing
 * tells the eye the surface is glass. This adds the two cues that make it legible as glass —
 * a milky veil that lifts the panel off the page, and a bright specular rim with a stronger top
 * edge, mirroring the bevel in {@code GlassworkMaterial}.
 */
final class GlassCard {

    private GlassCard() {}

    static void apply(MainActivity a, View panel, int radiusDp) {
        if (a == null || panel == null) return;
        a.glass(panel, radiusDp);
        int radius = a.dp(radiusDp);
        Drawable glass = panel.getBackground();

        // Slight vertical sheen: brighter along the top edge, settling into a faint milkiness.
        GradientDrawable veil =
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[] {0x33ffffff, 0x17ffffff, 0x1fffffff});
        veil.setShape(GradientDrawable.RECTANGLE);
        veil.setCornerRadius(radius);

        if (glass != null) {
            panel.setBackground(new LayerDrawable(new Drawable[] {glass, veil}));
        } else {
            panel.setBackground(veil);
        }

        GradientDrawable rim = new GradientDrawable();
        rim.setShape(GradientDrawable.RECTANGLE);
        rim.setCornerRadius(radius);
        rim.setColor(0x00000000);
        rim.setStroke(Math.max(2, a.dp(1.2f)), 0x4dffffff);
        panel.setForeground(rim);
    }
}
