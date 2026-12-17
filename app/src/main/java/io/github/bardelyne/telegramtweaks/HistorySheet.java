package io.github.bardelyne.telegramtweaks;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The edit history of one message, shown inside Telegram as a bottom sheet of chat bubbles, oldest
 * first. Colours come from the message's own bubble (sampled from the screen), so the sheet matches
 * whatever Telegram theme is in use without reading any of Telegram's (obfuscated) theme code.
 * Long-press a version to copy it.
 */
final class HistorySheet {

    private final Context ctx;
    private final float dp;
    private final boolean dark;
    private final int bubble, text, muted, accent, sheet, chat, handle;
    private final boolean outgoing;

    private HistorySheet(Context ctx, int bubbleColor, boolean outgoing) {
        this.ctx = ctx;
        this.dp = ctx.getResources().getDisplayMetrics().density;
        this.outgoing = outgoing;
        this.bubble = bubbleColor;
        this.dark = luminance(bubbleColor) < 0.5;
        this.text = dark ? 0xFFFFFFFF : 0xFF000000;
        this.muted = dark ? 0x99FFFFFF : 0x80000000;
        this.accent = dark ? 0xFF6AB3F3 : 0xFF3390EC;
        this.sheet = dark ? blend(bubbleColor, 0xFF000000, 0.25f) : 0xFFFFFFFF;
        this.chat = dark ? blend(bubbleColor, 0xFF000000, 0.45f) : 0xFFEFF2F5;
        this.handle = dark ? 0x33FFFFFF : 0x22000000;
    }

    /**
     * @param cell   the chat bubble view the clock belongs to
     * @param bubble the bubble's bounds inside {@code cell}: left, top, right, bottom
     */
    static void show(View cell, int[] bubble, boolean outgoing, List<EditStore.Version> versions) {
        int color = sampleBubble(cell, bubble);
        new HistorySheet(cell.getContext(), color, outgoing).show(versions);
    }

    private void show(List<EditStore.Version> versions) {
        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(sheet);
        float r = 16 * dp;
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        root.setBackground(bg);

        // drag handle
        View grip = new View(ctx);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(handle);
        gd.setCornerRadius(2 * dp);
        grip.setBackground(gd);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(px(36), px(4));
        glp.gravity = Gravity.CENTER_HORIZONTAL;
        glp.setMargins(0, px(8), 0, px(10));
        root.addView(grip, glp);

        TextView title = label(ctx.getString(R.string.feature_edit_history), 20, text, true);
        title.setPadding(px(20), 0, px(20), 0);
        root.addView(title);
        EditStore.Version last = versions.get(versions.size() - 1);
        TextView sub = label(ctx.getString(R.string.sheet_versions, versions.size(), when(last.date)), 14, muted, false);
        sub.setPadding(px(20), px(2), px(20), px(12));
        root.addView(sub);

        // the versions, as chat bubbles on a chat-coloured strip
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(px(10), px(10), px(10), px(10));
        for (int i = 0; i < versions.size(); i++) {
            String tag = i == 0 ? ctx.getString(R.string.sheet_original)
                    : i == versions.size() - 1 ? ctx.getString(R.string.sheet_current)
                    : ctx.getString(R.string.sheet_edit, i);
            list.addView(bubble(versions.get(i), tag, i == versions.size() - 1));
        }
        int maxHeight = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.6f);
        ScrollView scroll = new ScrollView(ctx) {
            @Override
            protected void onMeasure(int w, int h) {
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
            }
        };
        scroll.setBackgroundColor(chat);
        scroll.addView(list);
        root.addView(scroll);

        TextView hint = label(ctx.getString(R.string.sheet_hint), 13, muted, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(px(20), px(10), px(20), 0);
        root.addView(hint);

        TextView close = label(ctx.getString(R.string.sheet_close), 16, accent, true);
        close.setGravity(Gravity.CENTER);
        close.setPadding(px(20), px(14), px(20), px(18));
        close.setOnClickListener(v -> dialog.dismiss());
        root.addView(close);

        dialog.setContentView(root);
        dialog.setCanceledOnTouchOutside(true);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.4f);
            w.setWindowAnimations(android.R.style.Animation_InputMethod); // slides up from the bottom
        }
        dialog.show();
    }

    private View bubble(EditStore.Version v, String tag, boolean current) {
        LinearLayout b = new LinearLayout(ctx);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(px(12), px(7), px(12), px(6));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(bubble);
        float r = 16 * dp, small = 6 * dp;
        // Telegram-like: the corner on the sender's side is tighter
        shape.setCornerRadii(outgoing
                ? new float[]{r, r, r, r, small, small, r, r}
                : new float[]{r, r, r, r, r, r, small, small});
        b.setBackground(shape);

        TextView name = label(tag, 14, current ? accent : blend(accent, muted, 0.35f), true);
        b.addView(name);

        String body = v.text == null || v.text.isEmpty() ? ctx.getString(R.string.sheet_no_text) : v.text;
        TextView t = label(body, 16, text, false);
        t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        t.setPadding(0, px(2), 0, 0);
        b.addView(t);

        TextView time = label(when(v.date), 12, muted, false);
        time.setGravity(Gravity.END);
        b.addView(time, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        b.setOnLongClickListener(view -> {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(tag, v.text == null ? "" : v.text));
            Toast.makeText(ctx, ctx.getString(R.string.sheet_copied, tag), Toast.LENGTH_SHORT).show();
            return true;
        });

        FrameLayout row = new FrameLayout(ctx);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                outgoing ? Gravity.END : Gravity.START);
        row.addView(b, lp);
        // keep bubbles from spanning the whole width, like in a chat
        b.setMinimumWidth(px(140));
        int max = (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.82f);
        t.setMaxWidth(max - px(24));
        row.setPadding(0, px(3), 0, px(3));
        return row;
    }

    private String when(int unix) {
        if (unix <= 0) return "";
        // with seconds: edits often come within the same minute
        long ms = unix * 1000L;
        return DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH)
                + ", " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(new java.util.Date(ms));
    }

    private TextView label(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private int px(float d) {
        return Math.round(d * dp);
    }

    /**
     * The message bubble's own colour: draw the cell small and take the most common opaque colour
     * inside the bubble (text and time are a minority of its pixels). Falls back to a dark bubble.
     */
    private static int sampleBubble(View cell, int[] b) {
        try {
            int w = cell.getWidth(), h = cell.getHeight();
            if (w <= 0 || h <= 0) return 0xFF182533;
            float s = 0.25f;
            Bitmap bmp = Bitmap.createBitmap(Math.max(1, (int) (w * s)), Math.max(1, (int) (h * s)), Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            c.scale(s, s);
            cell.draw(c);
            Map<Integer, Integer> counts = new HashMap<>();
            int x0 = Math.max(0, (int) (b[0] * s) + 2), x1 = Math.min(bmp.getWidth(), (int) (b[2] * s) - 2);
            int y0 = Math.max(0, (int) (b[1] * s) + 2), y1 = Math.min(bmp.getHeight(), (int) (b[3] * s) - 2);
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    int p = bmp.getPixel(x, y);
                    if (Color.alpha(p) < 250) continue;
                    counts.merge(p & 0xFFF8F8F8, 1, Integer::sum); // merge near-identical shades
                }
            }
            bmp.recycle();
            int best = 0xFF182533, n = 0;
            for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
                if (e.getValue() > n) {
                    n = e.getValue();
                    best = e.getKey() | 0xFF000000;
                }
            }
            return best;
        } catch (Throwable t) {
            return 0xFF182533;
        }
    }

    private static double luminance(int c) {
        return (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0;
    }

    private static int blend(int a, int b, float t) {
        return Color.argb(
                Math.round(Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t),
                Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }
}
