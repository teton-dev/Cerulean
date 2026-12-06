// SPDX-FileCopyrightText: Copyright 2026 fearkov, Sekyleky (Zakuroishi / EmblemDS: GamePicker.java's list, MIT)
// SPDX-FileCopyrightText: Copyright 2026 Twinleaf contributors
// SPDX-License-Identifier: GPL-3.0-or-later AND MIT

package dev.lgpe.port;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The pane beside the carts, laid out as EmblemDS's list: a strip of the carts at the top (the chosen one in gold
 * between its neighbours; a tap on one chooses it), a note, what can be done with the chosen cart (Play first; the gold
 * line is the one A uses, up and down move it, a tap uses a line) and a hint. A line can ask first: the question
 * replaces the lines until it is answered or cancelled. The picker owns the keys and calls move / use / cancel.
 */
final class CartList extends FrameLayout {
    private static final int STRIP_DP = 72;

    /** What the list shows: the picker's carts, and the lines of one of them. */
    interface Host {
        int count();
        int chosen();
        String name(int index);
        Bitmap art(int index);
        boolean installed(int index);
        /** The picker's chosen cart becomes index (the picker fills the list again). */
        void choose(int index);
        /** Adds the lines for the chosen cart (add, ask, note). */
        void fill(CartList list);
    }

    private final Host host;
    private final ScrollView scroll;
    private final LinearLayout column;
    private final List<View> rows = new ArrayList<>();
    private final List<Runnable> actions = new ArrayList<>();
    private TextView noteText;
    private View hint;
    private int selected, asked;   // asked: which question is up; a later answer to an older one is dropped
    private boolean asking;

    CartList(Context c, Host host) {
        super(c);
        this.host = host;
        setBackground(Glass.panel(c));
        column = new LinearLayout(c);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = Glass.dp(c, 20);
        column.setPadding(pad, pad, pad, pad);
        column.setClipToPadding(false);
        column.setClipChildren(false); // the chosen cart's glow
        scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipChildren(false);
        scroll.setFocusable(false); // (see unfocusable)
        scroll.addView(column);
        addView(scroll, new FrameLayout.LayoutParams(-1, -1));
    }

    // ------------------------------------------------------------------ for Host.fill

    /** A line: label, and what A or a tap on it does. */
    void add(String label, Runnable action) {
        Context c = getContext();
        TextView line = Glass.text(c, label, 16, Glass.INK, true);
        int pad = Glass.dp(c, 13);
        line.setPadding(pad, pad, pad, pad);
        line.setBackground(Glass.row(c, true));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Glass.dp(c, 10);
        int index = rows.size();
        line.setOnClickListener(v -> { selected = index; showSelection(); use(); });
        unfocusable(line);
        column.addView(line, column.indexOfChild(hint), lp);
        rows.add(line);
        actions.add(action);
    }

    /** The note under the strip (null: none). */
    void note(String text) {
        noteText.setText(text);
        noteText.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /**
     * Asks before yes runs: the note, then yesLabel and Cancel in place of the lines. Returns what changes the note while
     * that question is up (a measurement that comes later); after an answer or a refill it does nothing.
     */
    Consumer<String> ask(String text, String yesLabel, Runnable yes) {
        int id = ++asked;
        asking = true;
        clearLines();
        note(text);
        add(yesLabel, () -> { refill(false); yes.run(); });
        add("Cancel", () -> refill(false));
        showSelection();
        return t -> { if (asked == id) note(t); };
    }

    // ------------------------------------------------------------------ for the picker

    boolean asking() { return asking; }

    /**
     * Everything again for the chosen cart (a question that was up is dropped). keepLine: the same line stays chosen
     * (the cart's state changed under it), else the first one (another cart).
     */
    void refill(boolean keepLine) {
        int was = selected;
        asked++;
        asking = false;
        Context c = getContext();
        column.removeAllViews();
        column.addView(strip(c));
        noteText = Glass.text(c, "", 13, Glass.MUTED, false);
        noteText.setPadding(Glass.dp(c, 4), Glass.dp(c, 12), Glass.dp(c, 4), Glass.dp(c, 2));
        column.addView(noteText);
        TextView h = Glass.text(c, (host.count() > 1 ? "Left/right: game   " : "") + "Up/down: option   A: choose", 12,
                                Glass.MUTED, false);
        h.setPadding(Glass.dp(c, 4), Glass.dp(c, 14), 0, 0);
        column.addView(h);
        hint = h;
        note(null);
        rows.clear();
        actions.clear();
        host.fill(this);
        selected = keepLine ? was : 0;
        showSelection();
    }

    /** Up (-1) or down (1), going round. */
    void move(int by) {
        if (rows.isEmpty()) return;
        selected = (selected + by + rows.size()) % rows.size();
        showSelection();
    }

    /** A: the gold line. */
    void use() {
        if (selected >= 0 && selected < actions.size()) actions.get(selected).run();
    }

    /** B: drops a question that is up; false when there was none. */
    boolean cancel() {
        if (!asking) return false;
        refill(false);
        return true;
    }

    // ------------------------------------------------------------------ building

    private void clearLines() {
        for (View r : rows) column.removeView(r);
        rows.clear();
        actions.clear();
        selected = 0;
    }

    /** [ the cart before | the chosen cart, twice as wide, in gold | the cart after ]; the picker's row doesn't go round. */
    private View strip(Context c) {
        LinearLayout strip = new LinearLayout(c);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setClipChildren(false);
        strip.setClipToPadding(false);
        int at = host.chosen(), height = Glass.dp(c, STRIP_DP);
        strip.addView(cell(c, at - 1, false), new LinearLayout.LayoutParams(0, height, 1));
        LinearLayout.LayoutParams middle = new LinearLayout.LayoutParams(0, height, 2);
        middle.setMargins(Glass.dp(c, 8), Glass.dp(c, 6), Glass.dp(c, 8), Glass.dp(c, 6));
        strip.addView(cell(c, at, true), middle);
        strip.addView(cell(c, at + 1, false), new LinearLayout.LayoutParams(0, height, 1));
        return strip;
    }

    /** One cart of the strip: its emblem and name. Past either end of the row, an empty space. */
    private View cell(Context c, int index, boolean chosen) {
        if (index < 0 || index >= host.count()) return new View(c);
        LinearLayout cell = new LinearLayout(c);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        int pad = Glass.dp(c, 6);
        cell.setPadding(pad, pad, pad, pad);
        Drawable back = Glass.row(c, host.installed(index));
        if (chosen) {
            back.setState(new int[] {android.R.attr.state_activated});
            cell.setBackground(back.getCurrent());
            cell.setElevation(Glass.dp(c, 10)); // the glow: a gold shadow round the chosen cart
            cell.setOutlineAmbientShadowColor(Glass.GOLD);
            cell.setOutlineSpotShadowColor(Glass.GOLD);
        } else {
            cell.setBackground(back);
            cell.setOnClickListener(v -> host.choose(index));
            unfocusable(cell);
        }
        ImageView art = new ImageView(c);
        art.setImageBitmap(host.art(index));
        int size = Glass.dp(c, chosen ? 30 : 26);
        cell.addView(art, new LinearLayout.LayoutParams(size, size));
        TextView name = Glass.text(c, host.name(index), chosen ? 14 : 12, chosen ? Glass.INK : Glass.MUTED, chosen);
        name.setGravity(Gravity.CENTER);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setPadding(0, Glass.dp(c, 4), 0, 0);
        cell.addView(name, new LinearLayout.LayoutParams(-2, -2));
        cell.setAlpha(host.installed(index) ? (chosen ? 1f : 0.75f) : (chosen ? 0.8f : 0.45f));
        return cell;
    }

    /**
     * The list keeps its own chosen line (setActivated), so nothing in it takes the focus. A clickable view does by
     * default, and then the first D-pad press after a touch only took the window out of touch mode and was lost.
     */
    private static void unfocusable(View v) {
        v.setFocusable(View.NOT_FOCUSABLE);
        v.setDefaultFocusHighlightEnabled(false);
    }

    private void showSelection() {
        if (rows.isEmpty()) return;
        selected = Math.max(0, Math.min(selected, rows.size() - 1));
        for (int i = 0; i < rows.size(); i++) rows.get(i).setActivated(i == selected);
        View row = rows.get(selected);
        if (selected == 0) scroll.post(() -> scroll.smoothScrollTo(0, 0)); // the strip and the note with it
        else row.post(() -> row.requestRectangleOnScreen(new Rect(0, 0, row.getWidth(), row.getHeight()), false));
    }
}
