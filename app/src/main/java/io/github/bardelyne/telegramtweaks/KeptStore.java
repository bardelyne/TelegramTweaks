package io.github.bardelyne.telegramtweaks;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Remembers which messages were deleted by someone else but kept on this phone.
 *
 * <p>Backed by files/tgkeep/deleted.tsv (append-only) and mirrored in memory so the chat can ask
 * "is this message a kept one?" on every frame without touching the disk.
 *
 * <p>Telegram message IDs are per-account for private chats and basic groups, and per-channel for
 * channels and supergroups, so the key is {@code channelId:messageId} with channelId 0 for the former.
 */
final class KeptStore {

    private final Env env;
    private final File file;
    private final Set<Long> keys = ConcurrentHashMap.newKeySet();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TelegramTweaks-io");
        t.setDaemon(true);
        return t;
    });

    KeptStore(Env env) {
        this.env = env;
        this.file = new File(env.dir, "deleted.tsv");
        load();
    }

    static long key(long channelId, int messageId) {
        // channel IDs fit comfortably in 40 bits; message IDs are positive 32-bit ints.
        return (channelId << 32) ^ (messageId & 0xffffffffL);
    }

    boolean isKept(long channelId, int messageId) {
        return !keys.isEmpty() && keys.contains(key(channelId, messageId));
    }

    /** Columns: unix ms, source, dialog id (push only), channel id, comma-separated message IDs. */
    void add(String source, long dialogId, long channelId, List<Integer> ids) {
        StringBuilder line = new StringBuilder()
                .append(System.currentTimeMillis()).append('\t').append(source).append('\t')
                .append(dialogId).append('\t').append(channelId).append('\t');
        int added = 0;
        for (Integer id : ids) {
            // The same deletion often arrives twice (push and server update): record it once.
            if (id == null || !keys.add(key(channelId, id))) continue;
            if (added++ > 0) line.append(',');
            line.append(id);
        }
        if (added == 0) return;
        env.status.kept.addAndGet(added);
        env.status.keptTotal = keys.size();
        String text = line.toString();
        env.i("kept deleted message(s): " + text.replace('\t', ' '));
        io.execute(() -> {
            try (FileWriter w = new FileWriter(file, true)) {
                w.write(text);
                w.write('\n');
            } catch (Exception e) {
                env.w("could not write " + file + ": " + e);
            }
        });
    }

    int size() {
        return keys.size();
    }

    /**
     * Every kept message grouped by chat, as Telegram's own delete method wants them: dialog ID
     * (0 for private chats and basic groups reached through server updates, which is how Telegram
     * itself handles those), channel ID, message IDs.
     */
    Map<String, ArrayList<Integer>> byChat() {
        Map<String, ArrayList<Integer>> out = new LinkedHashMap<>();
        if (!file.isFile()) return out;
        Set<Long> seen = new HashSet<>();
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] cols = line.split("\t");
                if (cols.length < 5 || cols[4].isEmpty()) continue;
                long dialogId = Long.parseLong(cols[2]);
                long channelId = Long.parseLong(cols[3]);
                if (channelId != 0) dialogId = -channelId;
                ArrayList<Integer> ids = out.computeIfAbsent(dialogId + ":" + channelId, k -> new ArrayList<>());
                for (String id : cols[4].split(",")) {
                    int mid = Integer.parseInt(id.trim());
                    if (seen.add(key(channelId, mid))) ids.add(mid);
                }
            }
        } catch (Exception e) {
            env.w("could not read " + file + ": " + e);
        }
        return out;
    }

    /** Forget everything (after the kept messages were really deleted). */
    void clear() {
        keys.clear();
        env.status.keptTotal = 0;
        io.execute(() -> {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        });
    }

    private void load() {
        if (!file.isFile()) return;
        int n = 0;
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] cols = line.split("\t");
                if (cols.length < 5 || cols[4].isEmpty()) continue;
                long channelId = Long.parseLong(cols[3]);
                for (String id : cols[4].split(",")) {
                    keys.add(key(channelId, Integer.parseInt(id.trim())));
                    n++;
                }
            }
        } catch (Exception e) {
            env.w("could not read " + file + ": " + e);
        }
        env.status.keptTotal = keys.size();
        env.i("remembered " + n + " kept message(s)");
    }
}
