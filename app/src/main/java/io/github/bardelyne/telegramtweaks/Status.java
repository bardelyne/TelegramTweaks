package io.github.bardelyne.telegramtweaks;

import android.os.Bundle;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * What each feature managed to do in this Telegram process: whether its hooks attached, and counters
 * that show it is actually doing something. Sent to the settings app as a {@link Bundle}.
 */
final class Status {

    enum State { WORKING, PARTIAL, BROKEN }

    private static final class Feature {
        int ok, total;
        final StringBuilder problems = new StringBuilder();
    }

    private final Map<String, Feature> features = new ConcurrentHashMap<>();
    final AtomicInteger kept = new AtomicInteger();
    final AtomicInteger blocked = new AtomicInteger();
    final AtomicInteger readOnReply = new AtomicInteger();
    final AtomicInteger edits = new AtomicInteger();
    final AtomicInteger adsBlocked = new AtomicInteger();
    final AtomicInteger timedKept = new AtomicInteger();
    /** Messages with a saved edit history on this phone. */
    volatile int editedTotal;
    final long startedAt = System.currentTimeMillis();
    /** All kept messages remembered on this phone, set when a report is built. */
    volatile int keptTotal;

    /** Records one hook of {@code feature}: attached ({@code problem == null}) or not, and why. */
    synchronized void hook(String feature, String problem) {
        Feature f = features.computeIfAbsent(feature, k -> new Feature());
        f.total++;
        if (problem == null) {
            f.ok++;
        } else {
            if (f.problems.length() > 0) f.problems.append('\n');
            f.problems.append(problem);
        }
    }

    synchronized State state(String feature) {
        Feature f = features.get(feature);
        if (f == null || f.ok == 0) return State.BROKEN;
        return f.ok == f.total ? State.WORKING : State.PARTIAL;
    }

    /** Every recorded problem, for the log. */
    synchronized String problemText() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Feature> e : features.entrySet()) {
            if (e.getValue().problems.length() == 0) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(e.getKey()).append(": ").append(e.getValue().problems.toString().replace("\n", "; "));
        }
        return sb.toString();
    }

    /** Human-readable names of features that are not fully working. */
    synchronized String broken() {
        StringBuilder sb = new StringBuilder();
        for (String id : Keys.FEATURES) {
            if (state(id) == State.WORKING) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(label(id));
        }
        return sb.toString();
    }

    synchronized Bundle toBundle(String telegramVersion, long telegramCode) {
        Bundle b = new Bundle();
        b.putString("telegram.version", telegramVersion);
        b.putLong("telegram.code", telegramCode);
        b.putLong("started", startedAt);
        b.putLong("reported", System.currentTimeMillis());
        b.putInt("kept", kept.get());
        b.putInt("keptTotal", keptTotal);
        b.putInt("blocked", blocked.get());
        b.putInt("readOnReply", readOnReply.get());
        b.putInt("edits", edits.get());
        b.putInt("adsBlocked", adsBlocked.get());
        b.putInt("timedKept", timedKept.get());
        b.putInt("editedTotal", editedTotal);
        for (String id : Keys.FEATURES) {
            Feature f = features.get(id);
            b.putString("f." + id + ".state", state(id).name());
            b.putInt("f." + id + ".ok", f == null ? 0 : f.ok);
            b.putInt("f." + id + ".total", f == null ? 0 : f.total);
            b.putString("f." + id + ".problems", f == null ? "not started" : f.problems.toString());
        }
        return b;
    }

    static String label(String feature) {
        switch (feature) {
            case Keys.F_ANTI_DELETE: return "Anti-delete";
            case Keys.F_GHOST: return "Ghost mode";
            case Keys.F_EDIT_HISTORY: return "Edit history";
            case Keys.F_SECONDS: return "Seconds in message time";
            case Keys.F_ADS: return "Hide ads";
            case Keys.F_UNLOCK: return "Unlock protected chats";
            case Keys.F_TIMED_MEDIA: return "Keep view-once and timed media";
            case Keys.F_SCREENSHOTS: return "Allow screenshots";
            case Keys.F_SAVE_STORIES: return "Save stories";
            case Keys.F_IDS: return "Show IDs";
            case Keys.F_CHANNEL_SWITCH: return "No accidental channel switch";
            default: return feature;
        }
    }
}
