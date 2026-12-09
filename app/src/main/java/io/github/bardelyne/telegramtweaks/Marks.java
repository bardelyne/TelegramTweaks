package io.github.bardelyne.telegramtweaks;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Draws marks next to chat bubbles: a red bin on messages someone deleted but {@link AntiDelete} kept,
 * and a history clock on messages with a saved edit history ({@link EditHistory}). Tapping the clock
 * shows every version.
 *
 * <p>The chat bubble view (ChatMessageCell in Telegram's source) is renamed in release builds, but it
 * keeps a few readable public methods: {@code getPrimaryMessageObject}, {@code getMessageObject},
 * {@code getBackgroundDrawableLeft/Right/Top/Bottom} and {@code onDraw}. DexKit finds the class by
 * those; everything else comes from the protocol classes, which are never renamed.
 *
 * <p>Marks sit just outside the bubble, by its bottom corner (right of incoming messages, left of
 * your own), so they never cover text or the time. With both, the clock sits beside the bin.
 */
final class Marks {

    private static final int RED = 0xFFE53935;
    private static final int BLUE = 0xFF3390EC;
    private static final int ORANGE = 0xFFF5A623;

    private final Env env;
    private final KeptStore store;
    private final EditStore edits;
    private final Lookup lookup;
    private final SecretChats secret;

    private Method getMessageObject, bgLeft, bgTop, bgRight, bgBottom;
    private Field messageOwner, msgId, msgOut, msgPeer, peerChannelId;

    private final float dp = Resources.getSystem().getDisplayMetrics().density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint clockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path bin = new Path();
    private final RectF rect = new RectF();

    /** Where each cell last drew its history clock, for taps. Cells are only touched on the UI thread. */
    private final WeakHashMap<Object, RectF> clocks = new WeakHashMap<>();
    /** Same for the secret chat timer button. */
    private final WeakHashMap<Object, RectF> timers = new WeakHashMap<>();
    private final Paint timerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path glass = new Path();
    private Object pressed;

    Marks(Env env, KeptStore store, EditStore edits, Lookup lookup, SecretChats secret) {
        this.env = env;
        this.secret = secret;
        this.store = store;
        this.edits = edits;
        this.lookup = lookup;
        paint.setColor(RED);
        paint.setStyle(Paint.Style.FILL);
        paint.setShadowLayer(1.5f * dp, 0, 0.5f * dp, 0x55000000);
        clockPaint.setColor(BLUE);
        clockPaint.setStyle(Paint.Style.FILL);
        clockPaint.setShadowLayer(1.5f * dp, 0, 0.5f * dp, 0x55000000);
        handPaint.setColor(0xFFFFFFFF);
        handPaint.setStyle(Paint.Style.STROKE);
        handPaint.setStrokeCap(Paint.Cap.ROUND);
        timerPaint.setColor(ORANGE);
        timerPaint.setStyle(Paint.Style.FILL);
        timerPaint.setShadowLayer(1.5f * dp, 0, 0.5f * dp, 0x55000000);
    }

    void install() {
        Class<?> cell = lookup.type("ChatMessageCell", () -> ClassMatcher.create()
                .addMethod(MethodMatcher.create().name("getPrimaryMessageObject"))
                .addMethod(MethodMatcher.create().name("getBackgroundDrawableRight"))
                .addMethod(MethodMatcher.create().name("getTimeX")));
        if (cell == null) {
            env.w("marks: chat bubble class not found, bins and history won't be shown");
            env.status.hook(Keys.F_ANTI_DELETE, "Red bin: chat bubble class not found");
            env.status.hook(Keys.F_EDIT_HISTORY, "History button: chat bubble class not found");
            env.status.hook(Keys.F_SECONDS, "Chat bubble class not found");
            return;
        }
        try {
            getMessageObject = cell.getMethod("getMessageObject");
            bgLeft = cell.getMethod("getBackgroundDrawableLeft");
            bgRight = cell.getMethod("getBackgroundDrawableRight");
            bgTop = cell.getMethod("getBackgroundDrawableTop");
            bgBottom = cell.getMethod("getBackgroundDrawableBottom");

            Class<?> tlMessage = Class.forName("org.telegram.tgnet.TLRPC$Message", false, env.classLoader);
            messageOwner = fieldOfType(getMessageObject.getReturnType(), tlMessage);
            msgId = tlMessage.getField("id");
            msgOut = tlMessage.getField("out");
            msgPeer = tlMessage.getField("peer_id");
            peerChannelId = msgPeer.getType().getField("channel_id");

            Method onDraw = cell.getDeclaredMethod("onDraw", Canvas.class);
            env.module.hook(onDraw).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    draw(chain.getThisObject(), (Canvas) chain.getArg(0));
                } catch (Throwable ignored) {
                    // Never break chat drawing over a missing mark.
                }
                return result;
            });
            env.i("marks: hooked " + cell.getName() + "#onDraw (message object "
                    + getMessageObject.getReturnType().getName() + "." + messageOwner.getName() + ")");
            env.status.hook(Keys.F_ANTI_DELETE, null);
        } catch (Throwable t) {
            env.e("marks: could not hook " + cell.getName(), t);
            env.status.hook(Keys.F_ANTI_DELETE, "Red bin: chat bubble found, but: " + t);
            env.status.hook(Keys.F_EDIT_HISTORY, "History button: chat bubble found, but: " + t);
            return;
        }
        hookSeconds(cell);
        try {
            Method onTouch = cell.getDeclaredMethod("onTouchEvent", MotionEvent.class);
            env.module.hook(onTouch).intercept(chain -> {
                try {
                    if (touch(chain.getThisObject(), (MotionEvent) chain.getArg(0))) return true;
                } catch (Throwable t) {
                    env.e("marks: touch", t);
                }
                return chain.proceed();
            });
            env.status.hook(Keys.F_EDIT_HISTORY, null);
        } catch (Throwable t) {
            env.e("marks: could not hook touches", t);
            env.status.hook(Keys.F_EDIT_HISTORY, "History button: can't be tapped: " + t);
        }
    }

    private static final java.util.regex.Pattern CLOCK = java.util.regex.Pattern.compile("(\\d{1,2}[:.]\\d{2})(?![:.]?\\d)");

    /**
     * Seconds in the time under each message ("1:14:07 PM"). The bubble builds that text in one
     * static method: String (MessageObject, MessageObject, boolean, int), the only one of that shape
     * in the class. We add ":ss" after the last h:mm in what it returns, so 12/24-hour formats and
     * prefixes like "edited" stay as Telegram made them, and the bubble sizes itself to the new text.
     */
    private void hookSeconds(Class<?> cell) {
        Class<?> mo = getMessageObject.getReturnType();
        Method target = null;
        for (Method m : cell.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == String.class && p.length == 4
                    && p[0] == mo && p[1] == mo && p[2] == boolean.class && p[3] == int.class) {
                if (target != null) {
                    env.status.hook(Keys.F_SECONDS, "Time text: several candidate methods");
                    return;
                }
                target = m;
            }
        }
        if (target == null) {
            env.status.hook(Keys.F_SECONDS, "Time text method not found");
            return;
        }
        try {
            Field date = messageOwner.getType().getField("date");
            env.module.hook(target).intercept(chain -> {
                Object result = chain.proceed();
                if (!(result instanceof String) || ((String) result).isEmpty() || !env.settings.on(Keys.SECONDS)) return result;
                try {
                    Object mObj = chain.getArg(1) != null ? chain.getArg(1) : chain.getArg(0);
                    Object msg = mObj == null ? null : messageOwner.get(mObj);
                    if (msg == null) return result;
                    int seconds = Math.floorMod(date.getInt(msg), 60);
                    String s = (String) result;
                    java.util.regex.Matcher m = CLOCK.matcher(s);
                    int end = -1;
                    while (m.find()) end = m.end(1);
                    if (end < 0) return result;
                    String sep = s.substring(end - 3, end - 2); // ':' or '.'
                    return s.substring(0, end) + sep + (seconds < 10 ? "0" : "") + seconds + s.substring(end);
                } catch (Throwable t) {
                    return result;
                }
            });
            env.i("seconds: hooked " + cell.getName() + "#" + target.getName());
            env.status.hook(Keys.F_SECONDS, null);
        } catch (Throwable t) {
            env.e("seconds: could not hook " + target, t);
            env.status.hook(Keys.F_SECONDS, "Time text: " + t);
        }
    }

    /** A tap on a history clock opens the history, one on a timer button starts that timer; everything else goes to Telegram. */
    private boolean touch(Object cell, MotionEvent e) throws Exception {
        RectF clock = clocks.get(cell), timer = timers.get(cell);
        boolean onClock = clock != null && clock.contains(e.getX(), e.getY());
        boolean onTimer = !onClock && timer != null && timer.contains(e.getX(), e.getY());
        boolean inside = onClock || onTimer;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!inside) return false;
                pressed = cell;
                // Keep the chat list from turning this into a tap or long press on the message.
                View v = (View) cell;
                if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                return pressed == cell;
            case MotionEvent.ACTION_UP:
                if (pressed != cell) return false;
                pressed = null;
                if (onClock) showHistory((View) cell);
                else if (onTimer) startTimer((View) cell);
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (pressed != cell) return false;
                pressed = null;
                return true;
            default:
                return pressed == cell;
        }
    }

    private void showHistory(View cell) throws Exception {
        Object messageObject = getMessageObject.invoke(cell);
        if (messageObject == null) return;
        Object message = messageOwner.get(messageObject);
        if (message == null) return;
        Object peer = msgPeer.get(message);
        long channelId = peer != null ? peerChannelId.getLong(peer) : 0;
        List<EditStore.Version> versions = edits.get(channelId, msgId.getInt(message));
        if (versions.size() < 2) return;

        int[] bounds = {
                (int) bgLeft.invoke(cell), (int) bgTop.invoke(cell),
                (int) bgRight.invoke(cell), (int) bgBottom.invoke(cell)};
        HistorySheet.show(cell, bounds, msgOut.getBoolean(message), versions);
    }

    private void startTimer(View cell) throws Exception {
        Object messageObject = getMessageObject.invoke(cell);
        Object message = messageObject == null ? null : messageOwner.get(messageObject);
        if (message == null) return;
        boolean ok = secret.startTimer(message);
        android.widget.Toast.makeText(cell.getContext(),
                ok ? "Seen and timer started on their phone" : "Couldn't start the timer", android.widget.Toast.LENGTH_SHORT).show();
        cell.invalidate();
    }

    private void draw(Object cell, Canvas canvas) throws Exception {
        clocks.remove(cell);
        timers.remove(cell);
        Object messageObject = getMessageObject.invoke(cell);
        if (messageObject == null) return;
        Object message = messageOwner.get(messageObject);
        if (message == null) return;
        Object peer = msgPeer.get(message);
        long channelId = peer != null ? peerChannelId.getLong(peer) : 0;
        int id = msgId.getInt(message);
        boolean kept = env.settings.on(Keys.ANTI_DELETE) && store.isKept(channelId, id);
        boolean history = env.settings.on(Keys.EDIT_HISTORY) && edits.hasHistory(channelId, id);
        // Nothing left to time on their phone once they deleted it.
        boolean timer = !store.isKept(channelId, id) && secret != null && secret.timerPending(message);
        if (!kept && !history && !timer) return;

        float size = 18 * dp;
        float gap = 6 * dp;
        float bottom = (int) bgBottom.invoke(cell) - 2 * dp;
        float left = msgOut.getBoolean(message)
                ? (int) bgLeft.invoke(cell) - gap - size
                : (int) bgRight.invoke(cell) + gap;
        // Side by side when there's room (a one-line bubble is only about as tall as one mark);
        // stacked when the bubble is so wide the second mark would fall off the screen.
        boolean out = msgOut.getBoolean(message);
        float step = (size + 5 * dp) * (out ? -1 : 1);
        boolean both = (kept ? 1 : 0) + (history ? 1 : 0) + (timer ? 1 : 0) > 1;
        boolean sideways = !both || (out ? left + step >= 0 : left + step + size <= ((View) cell).getWidth());
        if (kept) {
            drawBin(canvas, left, bottom - size, size);
            if (sideways) left += step;
            else bottom -= size + 6 * dp;
        }
        if (history) {
            float top = bottom - size;
            drawClock(canvas, left, top, size);
            float slop = 10 * dp;
            clocks.put(cell, new RectF(left - slop, top - slop, left + size + slop, top + size + slop));
            if (sideways) left += step;
            else bottom -= size + 6 * dp;
        }
        if (timer) {
            float top = bottom - size;
            drawTimer(canvas, left, top, size);
            float slop = 10 * dp;
            timers.put(cell, new RectF(left - slop, top - slop, left + size + slop, top + size + slop));
        }
    }

    /** An orange disc with a white hourglass: "tap to start their self-destruct timer". */
    private void drawTimer(Canvas c, float x, float y, float s) {
        float cx = x + s / 2, cy = y + s / 2, r = s / 2;
        c.drawCircle(cx, cy, r, timerPaint);
        float w = r * 0.42f, h = r * 0.52f;
        handPaint.setStrokeWidth(s * 0.08f);
        c.drawLine(cx - w * 1.15f, cy - h, cx + w * 1.15f, cy - h, handPaint);
        c.drawLine(cx - w * 1.15f, cy + h, cx + w * 1.15f, cy + h, handPaint);
        glass.reset();
        glass.moveTo(cx - w, cy - h);
        glass.lineTo(cx + w, cy - h);
        glass.lineTo(cx, cy);
        glass.lineTo(cx + w, cy + h);
        glass.lineTo(cx - w, cy + h);
        glass.lineTo(cx, cy);
        glass.close();
        c.drawPath(glass, handPaint);
    }

    /** A blue disc with a white clock face: "this message has history". */
    private void drawClock(Canvas c, float x, float y, float s) {
        float cx = x + s / 2, cy = y + s / 2, r = s / 2;
        c.drawCircle(cx, cy, r, clockPaint);
        handPaint.setStrokeWidth(s * 0.09f);
        c.drawCircle(cx, cy, r * 0.62f, handPaint);
        c.drawLine(cx, cy, cx, cy - r * 0.4f, handPaint);
        c.drawLine(cx, cy, cx + r * 0.3f, cy + r * 0.12f, handPaint);
    }

    /** A filled bin glyph in a {@code size}×{@code size} box: lid with handle, tapered body, three slots. */
    private void drawBin(Canvas c, float x, float y, float s) {
        float u = s / 24f; // design on a 24-unit grid
        bin.reset();
        // handle
        rect.set(x + 9 * u, y + 2 * u, x + 15 * u, y + 4.5f * u); // touches, never overlaps, the lid
        bin.addRoundRect(rect, 1.2f * u, 1.2f * u, Path.Direction.CW);
        // lid
        rect.set(x + 3 * u, y + 4.5f * u, x + 21 * u, y + 7.5f * u);
        bin.addRoundRect(rect, 1.2f * u, 1.2f * u, Path.Direction.CW);
        // body (slightly tapered)
        bin.moveTo(x + 5 * u, y + 9 * u);
        bin.lineTo(x + 19 * u, y + 9 * u);
        bin.lineTo(x + 17.6f * u, y + 21 * u);
        bin.quadTo(x + 17.4f * u, y + 22.5f * u, x + 16 * u, y + 22.5f * u);
        bin.lineTo(x + 8 * u, y + 22.5f * u);
        bin.quadTo(x + 6.6f * u, y + 22.5f * u, x + 6.4f * u, y + 21 * u);
        bin.close();
        // slots, cut out of the body
        bin.setFillType(Path.FillType.EVEN_ODD);
        for (float sx : new float[]{8.8f, 11.4f, 14.0f}) {
            rect.set(x + sx * u, y + 11.5f * u, x + (sx + 1.2f) * u, y + 20 * u);
            bin.addRoundRect(rect, 0.6f * u, 0.6f * u, Path.Direction.CW);
        }
        c.drawPath(bin, paint);
    }

    /** The one instance field declared (anywhere up the hierarchy) with exactly {@code type}. */
    private static Field fieldOfType(Class<?> owner, Class<?> type) throws NoSuchFieldException {
        Field found = null;
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType() == type && !Modifier.isStatic(f.getModifiers())) {
                    if (found != null) throw new NoSuchFieldException("several " + type.getName() + " fields in " + owner.getName());
                    found = f;
                }
            }
        }
        if (found == null) throw new NoSuchFieldException("no " + type.getName() + " field in " + owner.getName());
        found.setAccessible(true);
        return found;
    }
}
