package io.github.bardelyne.telegramtweaks;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Anti-delete for whole groups and channels.
 *
 * <p>When a group or channel is deleted, or you're removed from it, the server says so in an update and
 * Telegram, while applying updates, deletes the chat and everything cached in it. We skip that one
 * deletion (only for chats that are now forbidden or that removed you, never ones you left yourself), so
 * the chat stays in your list with its messages, which get the red bin.
 *
 * <p>Private chats need nothing extra: when someone deletes one "for both", the server sends ordinary
 * message deletions, which {@link AntiDelete} already keeps.
 */
final class KeptChats {

    private final Env env;
    private final KeptStore store;
    private final Lookup lookup;
    private final ThreadLocal<Boolean> applyingUpdates = new ThreadLocal<>();

    KeptChats(Env env, KeptStore store, Lookup lookup) {
        this.env = env;
        this.store = store;
        this.lookup = lookup;
    }

    void install() {
        Method apply = lookup.method("applyUpdates", () -> MethodMatcher.create()
                .returnType(void.class)
                .paramCount(22)
                .usingStrings("updatePhoneCall: svc=", "overwrite_stories"));
        if (apply == null) {
            env.status.hook(Keys.F_ANTI_DELETE, "Deleted groups and channels: update method not found");
            return;
        }
        Class<?> controller = apply.getDeclaringClass();
        String applyDescriptor = Tweaks.descriptor(apply);
        Method deleteDialog = lookup.method("deleteDialogFromUpdates", () -> MethodMatcher.create()
                .declaredClass(controller.getName())
                .returnType(void.class)
                .paramTypes(int.class, long.class, boolean.class)
                .addCaller(applyDescriptor)
                // the real delete takes 7 arguments; this is the short form that forwards to it
                .addInvoke(MethodMatcher.create().declaredClass(controller.getName()).paramCount(7)));
        Method getChat = null;
        for (Method m : controller.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == Long.class && m.getReturnType().getName().equals("org.telegram.tgnet.TLRPC$Chat")) {
                getChat = m;
            }
        }
        if (deleteDialog == null || getChat == null) {
            env.status.hook(Keys.F_ANTI_DELETE, "Deleted groups and channels: "
                    + (deleteDialog == null ? "delete call" : "chat lookup") + " not found");
            return;
        }
        final Method chatOf = getChat;
        try {
            env.module.hook(apply).intercept(chain -> {
                applyingUpdates.set(Boolean.TRUE);
                try {
                    return chain.proceed();
                } finally {
                    applyingUpdates.remove();
                }
            });
            env.module.hook(deleteDialog).intercept(chain -> {
                if (applyingUpdates.get() == null || !env.settings.on(Keys.ANTI_DELETE)) return chain.proceed();
                try {
                    long dialogId = (long) chain.getArg(1);
                    if (dialogId >= 0) return chain.proceed();
                    Object chat = chatOf.invoke(chain.getThisObject(), -dialogId);
                    if (chat == null || !removedFrom(chat)) return chain.proceed();
                    boolean channel = !chat.getClass().getSimpleName().startsWith("TL_chat");
                    long chatId = -dialogId;
                    store.add("chat-deleted", dialogId, channel ? chatId : 0, cachedMessages(dialogId));
                    env.i("kept a " + (channel ? "channel or supergroup" : "group") + " that was deleted or removed you");
                    return null;
                } catch (Throwable t) {
                    env.e("kept chats", t);
                    return chain.proceed();
                }
            });
            env.i("kept chats: hooked " + apply.getName() + " / " + deleteDialog);
            env.status.hook(Keys.F_ANTI_DELETE, null);
        } catch (Throwable t) {
            env.e("kept chats", t);
            env.status.hook(Keys.F_ANTI_DELETE, "Deleted groups and channels: " + t);
        }
    }

    /** Deleted, or you were removed; not a chat you simply left. */
    private static boolean removedFrom(Object chat) {
        if (chat.getClass().getSimpleName().endsWith("Forbidden")) return true;
        try {
            return chat.getClass().getField("kicked").getBoolean(chat);
        } catch (Throwable t) {
            return false;
        }
    }

    private SQLiteDatabase db;

    private synchronized List<Integer> cachedMessages(long dialogId) {
        List<Integer> ids = new ArrayList<>();
        try {
            if (db == null || !db.isOpen()) {
                File path = new File(env.app.dataDir, "files/cache4.db");
                db = SQLiteDatabase.openDatabase(path.getPath(), null,
                        SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            }
            try (Cursor c = db.rawQuery("SELECT mid FROM messages_v2 WHERE uid = " + dialogId, null)) {
                while (c.moveToNext()) ids.add((int) c.getLong(0));
            }
        } catch (Throwable t) {
            env.w("kept chats: could not list messages: " + t);
        }
        return ids;
    }
}
