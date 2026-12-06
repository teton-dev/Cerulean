// SPDX-FileCopyrightText: Copyright 2026 fearkov, Sekyleky (Zakuroishi / EmblemDS: Glass.java, MIT)
// SPDX-FileCopyrightText: Copyright 2026 Twinleaf contributors
// SPDX-License-Identifier: GPL-3.0-or-later AND MIT

package dev.lgpe.port;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.widget.TextView;

/**
 * The launcher's look, ported from EmblemDS: panes of glass (a dark tint, a sheen from the top, a fine bright edge) over
 * the chosen game's blurred art. Nothing here is a live blur or costs anything per frame.
 */
final class Glass {
    static final int INK = 0xFFFFFFFF, MUTED = 0xFFC3C9D8, GOLD = 0xFFE3C24D, DARK = 0xFF1A1508;
    private static final int TINT = 0x66080C1E, SHEEN_TOP = 0x2EFFFFFF, SHEEN_BOTTOM = 0x0AFFFFFF, EDGE = 0x47FFFFFF;
    private static final int SCRIM_TOP = 0x8C070A16, SCRIM_BOTTOM = 0xD9050812;
    private static final int PANEL_RADIUS = 22, ROW_RADIUS = 16;

    private Glass() {}

    static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    static int mix(int a, int b, float t) {
        return Color.rgb(Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    private static GradientDrawable fill(Context c, int top, int bottom, int radius) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {top, bottom});
        g.setCornerRadius(dp(c, radius));
        return g;
    }

    private static GradientDrawable edge(Context c, int color, float width, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0);
        g.setCornerRadius(dp(c, radius));
        g.setStroke(Math.max(1, dp(c, width)), color);
        return g;
    }

    static Drawable panel(Context c) {
        return new LayerDrawable(new Drawable[] {fill(c, TINT, TINT, PANEL_RADIUS), fill(c, SHEEN_TOP, SHEEN_BOTTOM, PANEL_RADIUS),
                edge(c, EDGE, 1.2f, PANEL_RADIUS)});
    }

    /** A button: plain glass, or gold when it is the main one; a brighter edge when focused or pressed. */
    static Drawable button(Context c, boolean primary) {
        StateListDrawable states = new StateListDrawable();
        Drawable lit = primary
                ? new LayerDrawable(new Drawable[] {fill(c, 0xFFF5DE8C, GOLD, ROW_RADIUS), edge(c, INK, 2f, ROW_RADIUS)})
                : new LayerDrawable(new Drawable[] {fill(c, 0x3DE3C24D, 0x24E3C24D, ROW_RADIUS), edge(c, GOLD, 2f, ROW_RADIUS)});
        states.addState(new int[] {android.R.attr.state_focused}, lit);
        states.addState(new int[] {android.R.attr.state_pressed}, lit);
        states.addState(new int[] {}, primary ? fill(c, 0xFFEBCF6A, 0xFFD3AE45, ROW_RADIUS)
                : new LayerDrawable(new Drawable[] {fill(c, 0x1FFFFFFF, 0x0DFFFFFF, ROW_RADIUS), edge(c, 0x38FFFFFF, 1f, ROW_RADIUS)}));
        return states;
    }

    /**
     * A line of a list (EmblemDS's Glass.row): faint glass, gold when it is the chosen line (activated) or touched.
     * A line that can't be used now is fainter still.
     */
    static Drawable row(Context c, boolean enabled) {
        StateListDrawable states = new StateListDrawable();
        Drawable chosen = new LayerDrawable(new Drawable[] {fill(c, 0x3DE3C24D, 0x24E3C24D, ROW_RADIUS), edge(c, GOLD, 2f, ROW_RADIUS)});
        states.addState(new int[] {android.R.attr.state_activated}, chosen);
        states.addState(new int[] {android.R.attr.state_pressed}, chosen);
        states.addState(new int[] {}, new LayerDrawable(new Drawable[] {
                fill(c, enabled ? 0x14FFFFFF : 0x0AFFFFFF, enabled ? 0x08FFFFFF : 0x04FFFFFF, ROW_RADIUS),
                edge(c, 0x24FFFFFF, 1f, ROW_RADIUS)}));
        return states;
    }

    static TextView text(Context c, String text, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        return t;
    }

    /** The ground behind the glass: a tiny backdrop (CartLabel.backdrop) stretched to cover the view, under a scrim. */
    static final class Ground extends Drawable {
        private final Paint picture = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG), shade = new Paint(Paint.DITHER_FLAG);
        private final Matrix matrix = new Matrix();
        private Bitmap backdrop;

        void set(Bitmap b) { backdrop = b; invalidateSelf(); }

        @Override protected void onBoundsChange(Rect b) {
            shade.setShader(new LinearGradient(0, b.top, 0, b.bottom, SCRIM_TOP, SCRIM_BOTTOM, Shader.TileMode.CLAMP));
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            canvas.drawColor(0xFF0D111C);
            if (backdrop != null) {
                // the outermost half pixel of a stretched picture is not filtered: keep it off the screen
                float s = Math.max(b.width() / (backdrop.getWidth() - 1f), b.height() / (backdrop.getHeight() - 1f));
                matrix.setScale(s, s);
                matrix.postTranslate(b.exactCenterX() - backdrop.getWidth() * s / 2, b.exactCenterY() - backdrop.getHeight() * s / 2);
                canvas.drawBitmap(backdrop, matrix, picture);
            }
            canvas.drawRect(b, shade);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter f) {}
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }
}
