package io.github.bardelyne.telegramtweaks;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Every version of every edited message we've seen, in memory and in files/tgkeep/edits.jsonl (one
 * JSON object per version: channel, message ID, dialog, unix time, text). Lives in Telegram's private
 * data folder.
 */
final class EditStore {

    static final class Version {
        final int date;
        final String text;

        Version(int date, String text) {
            this.date = date;
            this.text = text;
        }
    }

    private final Env env;
    private final File file;
    private final Map<Long, List<Version>> versions = new ConcurrentHashMap<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    EditStore(Env env) {
        this.env = env;
        this.file = new File(env.dir, "edits.jsonl");
        load();
    }

    private static long key(long channelId, int msgId) {
        return (channelId << 32) ^ (msgId & 0xFFFFFFFFL);
    }

    /** The versions of a message, oldest first; empty if it has no history. */
    List<Version> get(long channelId, int msgId) {
        List<Version> v = versions.get(key(channelId, msgId));
        if (v == null) return Collections.emptyList();
        synchronized (v) {
            return new ArrayList<>(v);
        }
    }

    boolean hasHistory(long channelId, int msgId) {
        List<Version> v = versions.get(key(channelId, msgId));
        return v != null && v.size() > 1;
    }

    int editedMessages() {
        int n = 0;
        for (List<Version> v : versions.values()) if (v.size() > 1) n++;
        return n;
    }

    /**
     * Records an edit: {@code before} is what the message said until now (null if we never had it),
     * {@code after} the new text. Nothing is recorded if the text didn't change (edits that only
     * touch media, buttons or reactions).
     */
    void edited(long dialogId, long channelId, int msgId, Version before, Version after) {
        List<Version> list = versions.computeIfAbsent(key(channelId, msgId), k -> new ArrayList<>());
        List<Version> added = new ArrayList<>(2);
        synchronized (list) {
            if (list.isEmpty() && before != null) {
                list.add(before);
                added.add(before);
            }
            String last = list.isEmpty() ? null : list.get(list.size() - 1).text;
            if (!Objects.equals(last, after.text)) {
                list.add(after);
                added.add(after);
            }
        }
        if (added.isEmpty()) return;
        if (list.size() > 1) {
            env.status.edits.incrementAndGet();
            env.status.editedTotal = editedMessages();
            env.i("edit history: message " + msgId + " in " + dialogId + " now has " + list.size() + " versions");
        }
        io.execute(() -> {
            try (FileWriter w = new FileWriter(file, true)) {
                for (Version v : added) {
                    JSONObject o = new JSONObject()
                            .put("c", channelId).put("m", msgId).put("d", dialogId)
                            .put("t", v.date).put("x", v.text == null ? "" : v.text);
                    w.write(o.toString());
                    w.write('\n');
                }
            } catch (Exception e) {
                env.w("could not write " + file + ": " + e);
            }
        });
    }

    private void load() {
        if (!file.isFile()) return;
        int n = 0;
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty()) continue;
                try {
                    JSONObject o = new JSONObject(line);
                    versions.computeIfAbsent(key(o.getLong("c"), o.getInt("m")), k -> new ArrayList<>())
                            .add(new Version(o.getInt("t"), o.getString("x")));
                    n++;
                } catch (Exception ignored) {
                    // a half-written last line after a crash
                }
            }
        } catch (Exception e) {
            env.w("could not read " + file + ": " + e);
        }
        env.status.editedTotal = editedMessages();
        env.i("remembered " + n + " message version(s), " + env.status.editedTotal + " edited message(s)");
    }
}
