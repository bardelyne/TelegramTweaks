package io.github.bardelyne.telegramtweaks;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Saves what a message said before it was edited.
 *
 * <p>An edit reaches Telegram as an {@code updateEditMessage} / {@code updateEditChannelMessage}
 * carrying the new message. We read it as Telegram parses it, which is before Telegram stores it, so
 * the old version is still in Telegram's local database ({@code messages_v2}, keyed by message ID and
 * dialog ID). We read that row through a separate read-only connection and parse it with Telegram's
 * own TL classes, which keep their names in release builds.
 *
 * <p>Only text and captions are compared; an edit that changes nothing else we can show is skipped.
 * The database is account 0's; edits in other logged-in accounts get the new text only.
 */
final class EditHistory {

    private static final int UPDATE_EDIT_MESSAGE = 0xe40370a3;
    private static final int UPDATE_EDIT_CHANNEL_MESSAGE = 0x1b3f4df7;

    private static final String[] TL_PACKAGES = {
            "org.telegram.tgnet.tl.TL_update$",
            "org.telegram.tgnet.TLRPC$",
    };

    private final Env env;
    private final EditStore store;

    private Field fId, fOut, fPeer, fFrom, fText, fDate, fEditDate, fUser, fChat, fChannel;
    private Constructor<?> serializedData;
    private Method readInt32, deserialize;
    private SQLiteDatabase db;

    EditHistory(Env env, EditStore store) {
        this.env = env;
        this.store = store;
    }

    void install() {
        try {
            Class<?> msg = Class.forName("org.telegram.tgnet.TLRPC$Message", false, env.classLoader);
            fId = msg.getField("id");
            fOut = msg.getField("out");
            fPeer = msg.getField("peer_id");
            fFrom = msg.getField("from_id");
            fText = msg.getField("message");
            fDate = msg.getField("date");
            fEditDate = msg.getField("edit_date");
            Class<?> peer = fPeer.getType();
            fUser = peer.getField("user_id");
            fChat = peer.getField("chat_id");
            fChannel = peer.getField("channel_id");

            Class<?> sd = Class.forName("org.telegram.tgnet.SerializedData", false, env.classLoader);
            serializedData = sd.getConstructor(byte[].class);
            readInt32 = sd.getMethod("readInt32", boolean.class);
            for (Method m : msg.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getName().equals("TLdeserialize") && Modifier.isStatic(m.getModifiers()) && p.length == 3
                        && p[1] == int.class && p[2] == boolean.class && p[0].isAssignableFrom(sd)) {
                    deserialize = m;
                }
            }
            if (deserialize == null) throw new NoSuchMethodException("TLRPC.Message.TLdeserialize");
            env.status.hook(Keys.F_EDIT_HISTORY, null);
        } catch (Throwable t) {
            env.e("edit history: can't read Telegram's messages", t);
            env.status.hook(Keys.F_EDIT_HISTORY, "Reading the version before an edit: " + t);
            return;
        }
        int ok = 0;
        if (hookUpdate("TL_updateEditMessage", UPDATE_EDIT_MESSAGE)) ok++;
        if (hookUpdate("TL_updateEditChannelMessage", UPDATE_EDIT_CHANNEL_MESSAGE)) ok++;
        env.i("edit history: " + ok + "/2 hooks active");
        new Thread(this::selfTest, "TelegramTweaks-edits").start();
    }

    /** Reads one stored message the way an edit would, so a broken reader shows up in the status now. */
    private void selfTest() {
        String part = "Reading the version before an edit";
        try {
            int id;
            long uid;
            synchronized (this) {
                open();
                try (Cursor c = db.rawQuery("SELECT mid, uid FROM messages_v2 ORDER BY rowid DESC LIMIT 1", null)) {
                    if (!c.moveToFirst()) {
                        env.status.hook(Keys.F_EDIT_HISTORY, null);
                        return;
                    }
                    id = c.getInt(0);
                    uid = c.getLong(1);
                }
            }
            EditStore.Version v = stored(id, uid);
            if (v == null) throw new IllegalStateException("couldn't parse a stored message");
            env.i("edit history: self-test read a stored message (" + (v.text == null ? 0 : v.text.length()) + " chars)");
            env.status.hook(Keys.F_EDIT_HISTORY, null);
        } catch (Throwable t) {
            env.e("edit history: self-test failed", t);
            env.status.hook(Keys.F_EDIT_HISTORY, part + ": " + t);
        }
    }

    private void open() {
        if (db != null && db.isOpen()) return;
        File path = new File(env.app.dataDir, "files/cache4.db");
        db = SQLiteDatabase.openDatabase(path.getPath(), null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
    }

    private boolean hookUpdate(String simpleName, int constructorId) {
        String part = simpleName.contains("Channel") ? "Edits in channels and supergroups"
                : "Edits in private chats and basic groups";
        Class<?> cls = findTlClass(simpleName, constructorId);
        if (cls == null) {
            env.status.hook(Keys.F_EDIT_HISTORY, part + ": update class not found");
            return false;
        }
        try {
            Field message = cls.getField("message");
            Method readParams = null;
            for (Method m : cls.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getName().equals("readParams") && p.length == 2 && p[1] == boolean.class) readParams = m;
            }
            if (readParams == null) throw new NoSuchMethodException(cls.getName() + ".readParams");
            env.module.hook(readParams).intercept(chain -> {
                Object result = chain.proceed();
                if (env.settings.on(Keys.EDIT_HISTORY)) {
                    try {
                        record(message.get(chain.getThisObject()));
                    } catch (Throwable t) {
                        env.e("edit history: recording failed", t);
                    }
                }
                return result;
            });
            env.i("hooked " + cls.getName() + "#readParams");
            env.status.hook(Keys.F_EDIT_HISTORY, null);
            return true;
        } catch (Throwable t) {
            env.e("could not hook " + cls.getName(), t);
            env.status.hook(Keys.F_EDIT_HISTORY, part + ": " + t);
            return false;
        }
    }

    private void record(Object msg) throws Exception {
        if (msg == null) return;
        int id = fId.getInt(msg);
        Object peer = fPeer.get(msg);
        if (peer == null || id == 0) return;
        long channelId = fChannel.getLong(peer);
        long dialogId = dialogId(msg, peer);
        String text = (String) fText.get(msg);
        int when = fEditDate.getInt(msg);
        if (when == 0) when = (int) (System.currentTimeMillis() / 1000);

        EditStore.Version before = store.get(channelId, id).isEmpty() ? stored(id, dialogId) : null;
        store.edited(dialogId, channelId, id, before, new EditStore.Version(when, text));
    }

    /** Telegram's dialog ID for a message (MessageObject.getDialogId). */
    private long dialogId(Object msg, Object peer) throws Exception {
        long channel = fChannel.getLong(peer);
        if (channel != 0) return -channel;
        long chat = fChat.getLong(peer);
        if (chat != 0) return -chat;
        Object from = fFrom.get(msg);
        if (fOut.getBoolean(msg) || from == null) return fUser.getLong(peer);
        long fromUser = fUser.getLong(from);
        return fromUser != 0 ? fromUser : fUser.getLong(peer);
    }

    /** The version Telegram has stored now, or null if it doesn't have the message. */
    private synchronized EditStore.Version stored(int id, long dialogId) {
        try {
            open();
            try (Cursor c = db.rawQuery("SELECT data FROM messages_v2 WHERE mid = ? AND uid = ?",
                    new String[]{Integer.toString(id), Long.toString(dialogId)})) {
                if (!c.moveToFirst()) return null;
                byte[] data = c.getBlob(0);
                if (data == null) return null;
                Object in = serializedData.newInstance((Object) data);
                int constructor = (int) readInt32.invoke(in, false);
                Object old = deserialize.invoke(null, in, constructor, false);
                if (old == null) return null;
                int date = fEditDate.getInt(old);
                if (date == 0) date = fDate.getInt(old);
                return new EditStore.Version(date, (String) fText.get(old));
            }
        } catch (Throwable t) {
            env.w("edit history: couldn't read the old version of " + id + ": " + t);
            return null;
        }
    }

    private Class<?> findTlClass(String simpleName, int constructorId) {
        for (String pkg : TL_PACKAGES) {
            try {
                Class<?> cls = Class.forName(pkg + simpleName, false, env.classLoader);
                Field f = cls.getField("constructor");
                if (Modifier.isStatic(f.getModifiers()) && f.getInt(null) == constructorId) return cls;
                env.w(cls.getName() + " has constructor #" + Integer.toHexString(f.getInt(null))
                        + ", expected #" + Integer.toHexString(constructorId));
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable t) {
                env.e("checking " + pkg + simpleName, t);
            }
        }
        return null;
    }
}
