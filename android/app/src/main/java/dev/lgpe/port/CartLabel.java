// SPDX-FileCopyrightText: Copyright 2026 Twinleaf contributors (CartLabel.java of the BDSP port: label, icon, backdrop)
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.lgpe.port;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

/**
 * Pictures for the game picker (GamePickerActivity, CartStage). Nothing of the games comes with the app, so a cart's art
 * is one of Cerulean's own emblems (original shapes: a bolt badge for Pikachu, a star of petals for Eevee) on the
 * cart's colour. The label, the home-screen icon and the blurred backdrop are made from that art as Twinleaf's are.
 */
final class CartLabel {
    static final int PIKACHU = 0, EEVEE = 1;
    private static final int WIDTH = 512, ART = 512;

    private CartLabel() {}

    /** The emblem on the cart's colour, square (a soft light behind it). */
    static Bitmap art(int emblem, int color) {
        Bitmap b = Bitmap.createBitmap(ART, ART, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, ART, Glass.mix(color, Color.WHITE, 0.12f), Glass.mix(color, Color.BLACK, 0.30f),
                Shader.TileMode.CLAMP));
        c.drawRect(0, 0, ART, ART, p);
        float cx = ART / 2f, cy = ART / 2f, size = ART * 0.9f;
        p.setShader(new RadialGradient(cx, cy, size * 0.9f, 0x40FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, size * 0.9f, p);
        if (emblem == PIKACHU) drawBolt(c, cx, cy, size);
        else drawStar(c, cx, cy, size);
        return b;
    }

    /**
     * An adaptive icon for a home screen shortcut: launchers mask and show the middle 72 of 108 units, which the art
     * fills; the rest, seen only when an icon moves, is the cart's colour.
     */
    static Bitmap homeIcon(Bitmap art, int color) {
        int size = 432, edge = size / 6; // 108 dp at xxxhdpi
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        b.eraseColor(0xFF000000 | color);
        new Canvas(b).drawBitmap(art, null, new Rect(edge, edge, size - edge, size - edge), new Paint(Paint.FILTER_BITMAP_FLAG));
        return b;
    }

    /**
     * A cartridge label: the art as wide as the label between two bands in the cart's colour, its name below; a mod's
     * cart says so in its top band. Faded when the game isn't set up.
     */
    static Bitmap draw(String title, Bitmap art, int color, boolean mod, boolean installed, float aspect) {
        int h = Math.round(WIDTH / aspect);
        Bitmap label = Bitmap.createBitmap(WIDTH, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(label);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        paint.setShader(new LinearGradient(0, 0, 0, h, Glass.mix(color, Color.WHITE, 0.16f), Glass.mix(color, Color.BLACK, 0.30f),
                Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, WIDTH, h, paint);
        paint.setShader(null);

        float header = (h - WIDTH) * 0.34f;
        paint.setColor(Color.WHITE);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        paint.setLetterSpacing(0.18f);
        paint.setTextSize(header * 0.48f);
        float baseline = header / 2 - (paint.ascent() + paint.descent()) / 2;
        canvas.drawText("CERULEAN", WIDTH * 0.05f, baseline, paint);
        if (mod) {
            paint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("MOD", WIDTH * 0.95f, baseline, paint);
            paint.setTextAlign(Paint.Align.LEFT);
        }
        paint.setLetterSpacing(0f);

        canvas.drawBitmap(art, null, new RectF(0, header, WIDTH, header + WIDTH), paint);

        float footer = h - header - WIDTH, size = footer * 0.36f;
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(size);
        float width = paint.measureText(title), most = WIDTH * 0.92f;
        if (width > most) paint.setTextSize(size * most / width);
        canvas.drawText(title, WIDTH / 2f, h - footer / 2 - (paint.ascent() + paint.descent()) / 2, paint);
        if (!installed) canvas.drawColor(0x99101218); // not set up: faded
        return label;
    }

    /** The art over the cart's colour, made tiny: stretched over a screen by a filtering paint, it is a soft blur. */
    static Bitmap backdrop(Bitmap art, int color) {
        Bitmap small = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(small);
        canvas.drawColor(color);
        if (art != null) canvas.drawBitmap(art, null, new RectF(0, 0, 48, 48), new Paint(Paint.FILTER_BITMAP_FLAG));
        return Bitmap.createScaledBitmap(small, 9, 9, true);
    }

    // ------------------------------------------------------------------ emblems (the earlier picker's, original shapes)

    /** A round badge with a slanted lightning bolt across it. */
    private static void drawBolt(Canvas c, float cx, float cy, float size) {
        Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG), line = stroke();
        float r = size * 0.42f;
        mark.setShader(new LinearGradient(cx, cy - r, cx, cy + r, 0xFFFFF3B0, 0xFFFFC21A, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, r, mark);
        mark.setShader(null);
        line.setColor(0x33000000);
        line.setStrokeWidth(size * 0.025f);
        c.drawCircle(cx, cy, r * 0.86f, line);
        // the bolt: a zigzag of two parallelograms
        float u = r / 10f;
        Path shape = new Path();
        shape.moveTo(cx + 2.6f * u, cy - 7.8f * u);
        shape.lineTo(cx - 4.4f * u, cy + 1.0f * u);
        shape.lineTo(cx - 0.2f * u, cy + 1.0f * u);
        shape.lineTo(cx - 2.6f * u, cy + 7.8f * u);
        shape.lineTo(cx + 4.6f * u, cy - 1.4f * u);
        shape.lineTo(cx + 0.4f * u, cy - 1.4f * u);
        shape.close();
        mark.setColor(0xFF3A2A12);
        c.drawPath(shape, mark);
        line.setColor(0xFFFFFFFF);
        line.setStrokeWidth(size * 0.018f);
        c.drawPath(shape, line);
    }

    /** Eight rounded petals around a small ring: a star of possibilities. */
    private static void drawStar(Canvas c, float cx, float cy, float size) {
        Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);
        float r = size * 0.44f;
        Path shape = new Path();
        for (int k = 0; k < 8; k++) {
            double a = Math.PI * 2 * k / 8 - Math.PI / 2;
            float dx = (float) Math.cos(a), dy = (float) Math.sin(a);
            float len = k % 2 == 0 ? 1f : 0.78f; // (long and short petals in turn)
            float tipX = cx + dx * r * len, tipY = cy + dy * r * len;
            float baseX = cx + dx * r * 0.22f, baseY = cy + dy * r * 0.22f;
            float nx = -dy, ny = dx, wdt = r * (k % 2 == 0 ? 0.26f : 0.18f);
            float midX = cx + dx * r * 0.55f, midY = cy + dy * r * 0.55f;
            shape.reset();
            shape.moveTo(baseX, baseY);
            shape.quadTo(midX + nx * wdt * 1.6f, midY + ny * wdt * 1.6f, tipX, tipY);
            shape.quadTo(midX - nx * wdt * 1.6f, midY - ny * wdt * 1.6f, baseX, baseY);
            shape.close();
            mark.setShader(new LinearGradient(baseX, baseY, tipX, tipY, 0xFFFFF1D6, 0xFFE7B97A, Shader.TileMode.CLAMP));
            c.drawPath(shape, mark);
        }
        mark.setShader(null);
        mark.setColor(0xFF5A3418);
        c.drawCircle(cx, cy, r * 0.20f, mark);
        mark.setColor(0xFFFFF6E6);
        c.drawCircle(cx, cy, r * 0.11f, mark);
    }

    private static Paint stroke() {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeCap(Paint.Cap.ROUND);
        return p;
    }
}
