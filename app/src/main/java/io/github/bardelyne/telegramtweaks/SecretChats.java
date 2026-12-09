package io.github.bardelyne.telegramtweaks;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Anti-delete for secret chats.
 *
 * <p>Secret chats never go through the server's delete updates. When the other person deletes messages,
 * their app sends an encrypted service message with a "delete messages" action listing the messages'
 * random IDs, or a "clear history" action for the whole chat. Telegram handles each decrypted action in
 * one method of its secret chat helper (found by a log string it uses). For those two actions we look up
 * which messages they mean in Telegram's database, keep them, and swap the action for an empty
 * "messages read" one, which Telegram handles by doing nothing.
 *
 * <p>Messages that vanish because of the chat's self-destruct timer are not deletions and aren't kept.
 */
final class SecretChats {

    private static final String DELETE = "TL_decryptedMessageActionDeleteMessages";
    private static final String FLUSH = "TL_decryptedMessageActionFlushHistory";

    private final Env env;
    private final KeptStore store;
    private final Lookup lookup;
    private SQLiteDatabase db;

    // ---- starting the other person's timer by hand ----
    /** Messages whose timer we've started on the other phone this session (random IDs). */
    private final java.util.Set<Long> started = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Per secret chat ID: everything up to this date was marked read (read on reply). */
    private static final java.util.Map<Integer, Integer> readUpTo = new java.util.concurrent.ConcurrentHashMap<>();
    private static File timersFile;
    private static final java.util.concurrent.Executor io = java.util.concurrent.Executors.newSingleThreadExecutor();
    private Field helpers;
    private Method messagesController, encryptedChat, sendRead;
    private Field msgDialog, msgRandom, msgTtl, msgDate, msgOut, chatTtl;

    SecretChats(Env env, KeptStore store, Lookup lookup) {
        this.env = env;
        this.store = store;
        this.lookup = lookup;
    }

    void install() {
        Method process = lookup.method("processDecryptedObject", () -> MethodMatcher.create()
                .usingStrings("we already have request key with higher exchange_id"));
        if (process == null) {
            env.status.hook(Keys.F_ANTI_DELETE, "Secret chats: handler not found");
            env.status.hook(Keys.F_GHOST, "Secret chats: handler not found");
            return;
        }
        int chatArg = -1, objectArg = -1;
        Class<?>[] p = process.getParameterTypes();
        for (int i = 0; i < p.length; i++) {
            if (p[i].getName().equals("org.telegram.tgnet.TLRPC$EncryptedChat")) chatArg = i;
            if (p[i].getName().equals("org.telegram.tgnet.TLObject")) objectArg = i;
        }
        if (chatArg < 0 || objectArg < 0) {
            env.status.hook(Keys.F_ANTI_DELETE, "Secret chats: unexpected handler " + process);
            return;
        }
        loadTimers();
        hookTaskWrites();
        keepDeletedChats(process.getDeclaringClass());
        prepareTimers(process.getDeclaringClass(), p[chatArg]);
        final int chatAt = chatArg, objectAt = objectArg;
        try {
            Class<?> chatClass = p[chatArg];
            Field chatId = chatClass.getField("id");
            java.lang.reflect.Constructor<?> noop = chatClass.getClassLoader()
                    .loadClass("org.telegram.tgnet.TLRPC$TL_decryptedMessageActionReadMessages").getConstructor();
            env.module.hook(process).intercept(chain -> {
                if (!env.settings.on(Keys.ANTI_DELETE)) return keepOnThisPhone(chain.proceed());
                Object chat = chain.getArg(chatAt);
                Object action = actionOf(chain.getArg(objectAt));
                if (chat == null || action == null) return keepOnThisPhone(chain.proceed());
                String kind = action.getClass().getSimpleName();
                boolean delete = kind.endsWith(DELETE), flush = kind.endsWith(FLUSH);
                if (!delete && !flush) return keepOnThisPhone(chain.proceed());
                try {
                    // Telegram's dialog ID for a secret chat: the chat ID with bit 62 set.
                    long dialogId = (chatId.getInt(chat) & 0xffffffffL) | (1L << 62);
                    List<Integer> ids = delete ? byRandomIds(dialogId, randomIds(action)) : wholeChat(dialogId);
                    store.add(delete ? "secret" : "secret-clear", dialogId, 0, ids);
                } catch (Throwable t) {
                    env.e("secret chats: could not record kept messages", t);
                }
                // Let Telegram handle the message with a harmless "read nothing" action instead, so its
                // key and sequence bookkeeping at the top of the handler still runs; only the deletion is skipped.
                Object decrypted = chain.getArg(objectAt);
                Field actionField = decrypted.getClass().getField("action");
                actionField.set(decrypted, noop.newInstance());
                return chain.proceed();
            });
            env.i("secret chats: hooked " + process);
            env.status.hook(Keys.F_ANTI_DELETE, null);
            env.status.hook(Keys.F_GHOST, msgTtl != null ? null : "No self-destruct in secret chats: message fields not found");
        } catch (Throwable t) {
            env.e("secret chats", t);
            env.status.hook(Keys.F_ANTI_DELETE, "Secret chats: " + t);
            env.status.hook(Keys.F_GHOST, "Secret chats: " + t);
        }
    }

    /**
     * Telegram's "these messages were read" sender (a secret chat service message listing random IDs,
     * normally sent when you open timed media). The other phone starts the self-destruct timer of
     * exactly those messages. The helper keeps one instance per account in a static array.
     */
    private void prepareTimers(Class<?> helper, Class<?> chatClass) {
        try {
            Class<?> message = chatClass.getClassLoader().loadClass("org.telegram.tgnet.TLRPC$Message");
            sendRead = lookup.method("secretSendRead", () -> MethodMatcher.create()
                    .declaredClass(helper.getName())
                    .returnType(void.class)
                    .paramTypes(chatClass, ArrayList.class, message)
                    .addInvoke("Lorg/telegram/tgnet/TLRPC$TL_decryptedMessageActionReadMessages;-><init>()V"));
            for (Field f : helper.getDeclaredFields()) {
                if (f.getType().isArray() && f.getType().getComponentType() == helper
                        && java.lang.reflect.Modifier.isStatic(f.getModifiers())) helpers = f;
            }
            messagesController = helper.getMethod("getMessagesController");
            for (Method m : messagesController.getReturnType().getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() == chatClass && p.length == 1 && p[0] == Integer.class) encryptedChat = m;
            }
            msgDialog = message.getField("dialog_id");
            msgRandom = message.getField("random_id");
            msgTtl = message.getField("ttl");
            msgDate = message.getField("date");
            msgOut = message.getField("out");
            chatTtl = chatClass.getField("ttl");
            if (sendRead == null || helpers == null || encryptedChat == null) {
                throw new NoSuchMethodException((sendRead == null ? "read sender" : helpers == null ? "helper instances" : "chat lookup") + " not found");
            }
            helpers.setAccessible(true);
            env.i("secret chats: timer button via " + sendRead);
            env.status.hook(Keys.F_GHOST, null);
        } catch (Throwable t) {
            sendRead = null;
            env.e("secret chats: timer button unavailable", t);
            env.status.hook(Keys.F_GHOST, "Timer button in secret chats: " + t);
        }
    }

    /** Remembered across restarts: lines "r chatId date" (read up to) and "s randomId" (timer started). */
    private void loadTimers() {
        timersFile = new File(env.dir, "secret_timers.txt");
        if (!timersFile.exists()) return;
        try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.FileReader(timersFile))) {
            for (String line; (line = in.readLine()) != null; ) {
                String[] f = line.trim().split(" ");
                try {
                    if (f.length == 3 && f[0].equals("r")) readUpTo.merge(Integer.parseInt(f[1]), Integer.parseInt(f[2]), Math::max);
                    else if (f.length == 2 && f[0].equals("s")) started.add(Long.parseLong(f[1]));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception e) {
            env.w("could not read " + timersFile + ": " + e);
        }
    }

    private static void remember(String line) {
        File f = timersFile;
        if (f == null) return;
        io.execute(() -> {
            try (java.io.FileWriter w = new java.io.FileWriter(f, true)) {
                w.write(line + "\n");
            } catch (Exception ignored) {
            }
        });
    }

    /** Read on reply marked this secret chat read up to {@code date}: their timers are running. */
    static void markedRead(int chatId, int date) {
        readUpTo.merge(chatId, date, Math::max);
        remember("r " + chatId + " " + date);
    }

    private static boolean isSecret(long dialogId) {
        return (dialogId & (1L << 62)) != 0 && dialogId > 0;
    }

    /** {helper, chat} for a secret chat ID, whichever account it belongs to. */
    private Object[] find(int chatId) throws Exception {
        Object[] all = (Object[]) helpers.get(null);
        if (all == null) return null;
        for (Object h : all) {
            if (h == null) continue;
            Object chat = encryptedChat.invoke(messagesController.invoke(h), chatId);
            if (chat != null) return new Object[]{h, chat};
        }
        return null;
    }

    /** Whether to offer the timer button on this message: theirs, in a secret chat with a timer, not started yet. */
    boolean timerPending(Object message) {
        if (sendRead == null || message == null || !env.settings.on(Keys.GHOST_READ_SECRET)) return false;
        try {
            long dialog = msgDialog.getLong(message);
            if (!isSecret(dialog) || msgOut.getBoolean(message)) return false;
            long random = msgRandom.getLong(message);
            if (random == 0 || started.contains(random)) return false;
            Integer upTo = readUpTo.get((int) dialog);
            if (upTo != null && msgDate.getInt(message) <= upTo) return false;
            if (msgTtl.getInt(message) > 0) return true;
            Object[] found = find((int) dialog);
            return found != null && chatTtl.getInt(found[1]) > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Tells the other phone this one message was read, which starts its self-destruct timer there. */
    boolean startTimer(Object message) {
        try {
            long dialog = msgDialog.getLong(message);
            long random = msgRandom.getLong(message);
            Object[] found = find((int) dialog);
            if (found == null) return false;
            ArrayList<Long> ids = new ArrayList<>();
            ids.add(random);
            // Seen first (up to this message: the only kind of read secret chats have), then the timer.
            Ghost ghost = Ghost.instance;
            boolean seen = false;
            if (ghost != null) {
                Object cm = found[0].getClass().getMethod("getConnectionsManager").invoke(found[0]);
                seen = ghost.markSecretRead(cm, found[1], msgDate.getInt(message));
            }
            sendRead.invoke(found[0], found[1], ids, null);
            started.add(random);
            remember("s " + random);
            env.i("secret chats: started the other side's timer for 1 message" + (seen ? ", marked read up to it" : ""));
            return true;
        } catch (Throwable t) {
            env.e("secret chats: could not start timer", t);
            return false;
        }
    }

    /**
     * When the other person deletes a secret chat, their phone closes it with "history deleted", and
     * Telegram here removes the whole chat. Clearing that flag first leaves it in the chat list as a
     * closed secret chat with every message; the messages are marked kept, so they get the red bin.
     */
    private void keepDeletedChats(Class<?> helper) {
        // The one method of the helper that checks "history deleted" on a closed chat.
        Method onUpdate = lookup.method("secretChatUpdate", () -> MethodMatcher.create()
                .declaredClass(helper.getName())
                .addUsingField("Lorg/telegram/tgnet/TLRPC$EncryptedChat;->history_deleted:Z",
                        org.luckypray.dexkit.query.enums.UsingType.Read));
        if (onUpdate == null || onUpdate.getParameterTypes().length == 0) {
            env.status.hook(Keys.F_ANTI_DELETE, "Deleted secret chats: update handler not found");
            return;
        }
        try {
            env.i("secret chats: chat updates via " + onUpdate);
            Field chatField = onUpdate.getParameterTypes()[0].getField("chat");
            env.module.hook(onUpdate).intercept(chain -> {
                Object update = chain.getArg(0);
                Object chat = update == null ? null : chatField.get(update);
                if (chat != null && env.settings.on(Keys.ANTI_DELETE)
                        && chat.getClass().getSimpleName().endsWith("Discarded")) {
                    try {
                        Field deleted = chat.getClass().getField("history_deleted");
                        if (deleted.getBoolean(chat)) {
                            deleted.setBoolean(chat, false);
                            int id = chat.getClass().getField("id").getInt(chat);
                            long dialogId = (id & 0xffffffffL) | (1L << 62);
                            store.add("secret-chat-deleted", dialogId, 0, wholeChat(dialogId));
                            env.i("secret chats: kept a chat the other side deleted");
                        }
                    } catch (Throwable t) {
                        env.e("secret chats: could not keep deleted chat", t);
                    }
                }
                return chain.proceed();
            });
            env.status.hook(Keys.F_ANTI_DELETE, null);
        } catch (Throwable t) {
            env.e("secret chats: deleted chats", t);
            env.status.hook(Keys.F_ANTI_DELETE, "Deleted secret chats: " + t);
        }
    }

    private static final String TASKS = "REPLACE INTO enc_tasks_v4";
    private final java.util.Set<Object> sinkReady =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    /**
     * Every self-destruct on this phone, for your messages and theirs, is a row Telegram writes into its
     * enc_tasks_v4 table and later acts on. While the switch is on, those writes go to a temporary table
     * of ours instead (gone when Telegram closes), so nothing is ever scheduled to vanish here.
     */
    private void hookTaskWrites() {
        try {
            Class<?> db = env.classLoader.loadClass("org.telegram.SQLite.SQLiteDatabase");
            Method exec = db.getMethod("executeFast", String.class);
            env.module.hook(exec).intercept(chain -> {
                Object sql = chain.getArg(0);
                if (!(sql instanceof String) || !((String) sql).startsWith(TASKS) || !env.settings.on(Keys.GHOST_READ_SECRET)) {
                    return chain.proceed();
                }
                Object self = chain.getThisObject();
                if (!sinkReady.contains(self)) {
                    Object st = exec.invoke(self, "CREATE TEMP TABLE IF NOT EXISTS tgtweaks_tasks_sink"
                            + "(mid INTEGER, uid INTEGER, date INTEGER, media INTEGER)");
                    st.getClass().getMethod("stepThis").invoke(st);
                    st.getClass().getMethod("dispose").invoke(st);
                    sinkReady.add(self);
                }
                return chain.proceed(new Object[]{"REPLACE INTO tgtweaks_tasks_sink VALUES(?, ?, ?, ?)"});
            });
        } catch (Throwable t) {
            env.e("secret chats: could not hook self-destruct tasks", t);
            env.status.hook(Keys.F_GHOST, "No self-destruct in secret chats: " + t);
        }
    }

    /**
     * The handler turns each incoming secret message into the message Telegram stores. Telegram only
     * schedules self-destruct for stored messages with a ttl, so storing theirs without one keeps them on
     * this phone. Their copies are untouched and still follow the timer.
     */
    private Object keepOnThisPhone(Object message) {
        if (message == null || msgTtl == null || !env.settings.on(Keys.GHOST_READ_SECRET)) return message;
        try {
            if (msgOut.getBoolean(message) || msgTtl.getInt(message) == 0) return message;
            msgTtl.setInt(message, 0);
            Object media = message.getClass().getField("media").get(message);
            if (media != null) {
                Field ttlSeconds = media.getClass().getField("ttl_seconds");
                ttlSeconds.setInt(media, 0);
            }
            env.status.timedKept.incrementAndGet();
        } catch (Throwable t) {
            env.e("secret chats: could not keep message", t);
        }
        return message;
    }

    private static Object actionOf(Object decrypted) {
        if (decrypted == null) return null;
        try {
            return decrypted.getClass().getField("action").get(decrypted);
        } catch (Throwable t) {
            return null; // an ordinary message, not a service action
        }
    }

    private static List<?> randomIds(Object action) throws Exception {
        Object list = action.getClass().getField("random_ids").get(action);
        return list instanceof List ? (List<?>) list : new ArrayList<>();
    }

    private synchronized List<Integer> byRandomIds(long dialogId, List<?> randomIds) {
        List<Integer> ids = new ArrayList<>();
        if (randomIds.isEmpty()) return ids;
        StringBuilder in = new StringBuilder();
        for (Object r : randomIds) {
            if (!(r instanceof Long)) continue;
            if (in.length() > 0) in.append(',');
            in.append((long) (Long) r);
        }
        if (in.length() == 0) return ids;
        // Random IDs are 64-bit random numbers, so they identify the message on their own.
        query("SELECT mid FROM randoms_v2 WHERE random_id IN (" + in + ")", ids);
        return ids;
    }

    private synchronized List<Integer> wholeChat(long dialogId) {
        List<Integer> ids = new ArrayList<>();
        query("SELECT mid FROM messages_v2 WHERE uid = " + dialogId, ids);
        return ids;
    }

    private void query(String sql, List<Integer> into) {
        if (db == null || !db.isOpen()) {
            File path = new File(env.app.dataDir, "files/cache4.db");
            db = SQLiteDatabase.openDatabase(path.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
        }
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) into.add((int) c.getLong(0));
        }
    }
}
