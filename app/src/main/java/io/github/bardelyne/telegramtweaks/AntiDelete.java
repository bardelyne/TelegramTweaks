package io.github.bardelyne.telegramtweaks;

import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps messages that other people delete.
 *
 * <p>Telegram learns about a deletion in two ways, and both are handled:
 * <ol>
 *   <li><b>Server updates</b> ({@code updateDeleteMessages} / {@code updateDeleteChannelMessages}) while
 *       Telegram is connected, and when it catches up after being offline. These TL classes keep their
 *       real names in release builds. We let Telegram read the update, then empty its list of message
 *       IDs. The update's {@code pts} sequence numbers stay intact, so syncing with the server is
 *       unaffected; Telegram just has nothing to delete.</li>
 *   <li><b>Push notifications</b> ({@code MESSAGE_DELETED}) while Telegram is in the background. The
 *       method that handles them is obfuscated and renamed in every release, so we find it with DexKit:
 *       the only {@code void (long, long, ArrayList)} method called from the code that reads the
 *       {@code "MESSAGE_DELETED"} push type. We skip it.</li>
 * </ol>
 *
 * <p>Turning anti-delete off only <i>hides</i> what it kept: kept messages are left out when a chat
 * loads, and come back when it's turned on again. Deleting them for real is a separate command from
 * the app ({@link Keys#DELETE_KEPT_AT}).
 *
 * <p>Deletions you make yourself on this phone are not affected: Telegram removes those locally without
 * waiting for a server update. Deletions you make from another device <i>are</i> kept here.
 */
final class AntiDelete {

    /* MTProto constructor IDs. They are part of the protocol schema, so they identify the right class
       even if Telegram moves it to another Java package (as it did from TLRPC to tl.TL_update). */
    private static final int UPDATE_DELETE_MESSAGES = 0xa20db0e5;
    private static final int UPDATE_DELETE_CHANNEL_MESSAGES = 0xc32d5b12;

    private static final String[] TL_PACKAGES = {
            "org.telegram.tgnet.tl.TL_update$",
            "org.telegram.tgnet.TLRPC$",
    };

    private final Env env;
    private final KeptStore store;
    private final Lookup lookup;
    /** Telegram's own "delete these messages locally" method, and how to get the controller to call it on. */
    private Method deleteLocally, controllerForAccount;
    /** Set while we call Telegram's delete method ourselves, so our own hook lets it through. */
    private final ThreadLocal<Boolean> deleting = new ThreadLocal<>();

    AntiDelete(Env env, KeptStore store, Lookup lookup) {
        this.env = env;
        this.store = store;
        this.lookup = lookup;
    }

    void install() {
        int ok = 0;
        if (hookUpdate("TL_updateDeleteMessages", UPDATE_DELETE_MESSAGES)) ok++;
        if (hookUpdate("TL_updateDeleteChannelMessages", UPDATE_DELETE_CHANNEL_MESSAGES)) ok++;
        if (hookPush()) ok++;
        if (hookNotificationRemoval()) ok++;
        if (hookChatLoading()) ok++;
        env.i("anti-delete: " + ok + "/5 hooks active");

        env.settings.onCommand(Keys.DELETE_KEPT_AT, this::deleteKeptIfAsked);
        if (env.settings.number(Keys.DELETE_KEPT_AT) > handledDeleteRequest()) {
            // Asked while Telegram wasn't running: do it once Telegram is up.
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(this::deleteKeptIfAsked, 5000);
        }
    }

    // ---- server updates -------------------------------------------------------------------------

    private boolean hookUpdate(String simpleName, int constructorId) {
        Class<?> cls = findTlClass(simpleName, constructorId);
        String part = channelPart(simpleName);
        if (cls == null) {
            env.w(simpleName + " (#" + Integer.toHexString(constructorId) + ") not found");
            env.status.hook(Keys.F_ANTI_DELETE, part + ": update class not found");
            return false;
        }
        try {
            Field messages = cls.getField("messages");
            Field channelId = optField(cls, "channel_id");
            Method readParams = findReadParams(cls);

            env.module.hook(readParams).intercept(chain -> {
                Object result = chain.proceed();
                if (!env.settings.on(Keys.ANTI_DELETE)) return result;
                Object update = chain.getThisObject();
                @SuppressWarnings("unchecked")
                List<Integer> ids = (List<Integer>) messages.get(update);
                if (ids != null && !ids.isEmpty()) {
                    long channel = channelId != null ? channelId.getLong(update) : 0;
                    store.add("update", 0, channel, new ArrayList<>(ids));
                    messages.set(update, new ArrayList<Integer>());
                }
                return result;
            });
            env.i("hooked " + cls.getName() + "#" + readParams.getName());
            env.status.hook(Keys.F_ANTI_DELETE, null);
            return true;
        } catch (Throwable t) {
            env.e("could not hook " + cls.getName(), t);
            env.status.hook(Keys.F_ANTI_DELETE, part + ": " + t);
            return false;
        }
    }

    private static String channelPart(String simpleName) {
        return simpleName.contains("Channel") ? "Deletions in channels and supergroups"
                : "Deletions in private chats and basic groups";
    }

    /** Finds a TL class by name in the known packages, checking its constructor ID to be sure. */
    private Class<?> findTlClass(String simpleName, int constructorId) {
        for (String pkg : TL_PACKAGES) {
            try {
                Class<?> cls = Class.forName(pkg + simpleName, false, env.classLoader);
                Field f = cls.getField("constructor");
                if (Modifier.isStatic(f.getModifiers()) && f.getInt(null) == constructorId) return cls;
                env.w(cls.getName() + " has constructor #" + Integer.toHexString(f.getInt(null))
                        + ", expected #" + Integer.toHexString(constructorId) + " (protocol layer changed?)");
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable t) {
                env.e("checking " + pkg + simpleName, t);
            }
        }
        return null;
    }

    /** {@code readParams(<input stream>, boolean)}. The stream type has been renamed before, so match by shape. */
    private static Method findReadParams(Class<?> cls) throws NoSuchMethodException {
        for (Method m : cls.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("readParams") && p.length == 2 && p[1] == boolean.class) return m;
        }
        throw new NoSuchMethodException(cls.getName() + ".readParams");
    }

    private static Field optField(Class<?> cls, String name) {
        try {
            return cls.getField(name);
        } catch (NoSuchFieldException e) {
            return null;
        }
    }

    // ---- push notifications ---------------------------------------------------------------------

    private boolean hookPush() {
        Method target = lookup.method("deleteMessagesByPush", () -> MethodMatcher.create()
                .returnType(void.class)
                .paramTypes(long.class, long.class, ArrayList.class)
                .addCaller(MethodMatcher.create().usingStrings("MESSAGE_DELETED")));
        if (target == null) {
            env.w("push deletions will NOT be blocked (handler not found)");
            env.status.hook(Keys.F_ANTI_DELETE, "Deletions while Telegram is in the background: handler not found");
            return false;
        }
        deleteLocally = target;
        controllerForAccount = findGetInstance(target.getDeclaringClass());
        try {
            env.module.hook(target).intercept(chain -> {
                if (deleting.get() != null || !env.settings.on(Keys.ANTI_DELETE)) return chain.proceed();
                long dialogId = (Long) chain.getArg(0);
                long channelId = (Long) chain.getArg(1);
                @SuppressWarnings("unchecked")
                List<Integer> ids = (List<Integer>) chain.getArg(2);
                store.add("push", dialogId, channelId, ids == null ? List.of() : new ArrayList<>(ids));
                return null; // skip: don't delete
            });
            env.i("hooked push delete handler " + target);
            env.status.hook(Keys.F_ANTI_DELETE, null);
            return true;
        } catch (Throwable t) {
            env.e("could not hook " + target, t);
            env.status.hook(Keys.F_ANTI_DELETE, "Deletions while Telegram is in the background: " + t);
            return false;
        }
    }

    /**
     * A background deletion first removes the message's notification, then deletes the message. Keep
     * the notification too: skip NotificationsController.removeDeletedMessagesFromNotifications(map,
     * isReactions) for deletions (isReactions == false). Found as the only void (object, boolean)
     * method called from the "MESSAGE_DELETED" handler that isn't Telegram's byte-buffer reader.
     */
    private boolean hookNotificationRemoval() {
        Method target = lookup.method("removeDeletedFromNotifications", () -> MethodMatcher.create()
                .returnType(void.class)
                .paramCount(2)
                .addCaller(MethodMatcher.create().usingStrings("MESSAGE_DELETED")),
                m -> {
                    Class<?>[] p = m.getParameterTypes();
                    return p.length == 2 && p[1] == boolean.class && !p[0].isPrimitive() && !p[0].isArray()
                            && !m.getDeclaringClass().getName().startsWith("org.telegram.tgnet.");
                });
        String part = "Notifications of deleted messages";
        if (target == null) {
            env.status.hook(Keys.F_ANTI_DELETE, part + ": method not found");
            return false;
        }
        try {
            env.module.hook(target).intercept(chain -> {
                boolean reactions = (Boolean) chain.getArg(1);
                if (!reactions && env.settings.on(Keys.ANTI_DELETE)) return null; // keep the notification
                return chain.proceed();
            });
            env.i("hooked notification removal " + target);
            env.status.hook(Keys.F_ANTI_DELETE, null);
            return true;
        } catch (Throwable t) {
            env.e("could not hook " + target, t);
            env.status.hook(Keys.F_ANTI_DELETE, part + ": " + t);
            return false;
        }
    }

    // ---- hiding while off -------------------------------------------------------------------------

    /**
     * While anti-delete is off, leave kept messages out when a chat loads, so they look deleted but
     * come back when it's turned on again. Every chat page, from the local cache or the server, goes
     * through MessagesController.processLoadedMessages(messages_Messages, ...): the controller's only
     * method taking a {@code TLRPC.messages_Messages} first with many more parameters after it.
     */
    private boolean hookChatLoading() {
        String part = "Hiding kept messages while off";
        if (deleteLocally == null) {
            env.status.hook(Keys.F_ANTI_DELETE, part + ": MessagesController not found");
            return false;
        }
        String controller = deleteLocally.getDeclaringClass().getName();
        Method target = lookup.method("processLoadedMessages", () -> MethodMatcher.create()
                .declaredClass(controller)
                .returnType(void.class)
                .paramCount(12, 60),
                m -> m.getParameterTypes()[0].getName().endsWith("$messages_Messages"));
        if (target == null) {
            env.status.hook(Keys.F_ANTI_DELETE, part + ": method not found");
            return false;
        }
        try {
            Field messages = target.getParameterTypes()[0].getField("messages");
            Class<?> tlMessage = Class.forName("org.telegram.tgnet.TLRPC$Message", false, env.classLoader);
            Field id = tlMessage.getField("id");
            Field peer = tlMessage.getField("peer_id");
            Field channel = peer.getType().getField("channel_id");
            env.module.hook(target).intercept(chain -> {
                if (env.settings.on(Keys.ANTI_DELETE) || store.size() == 0) return chain.proceed();
                try {
                    Object page = chain.getArg(0);
                    List<?> list = page == null ? null : (List<?>) messages.get(page);
                    if (list != null) {
                        int before = list.size();
                        list.removeIf(m -> {
                            try {
                                Object p = peer.get(m);
                                return store.isKept(p == null ? 0 : channel.getLong(p), id.getInt(m));
                            } catch (Throwable t) {
                                return false;
                            }
                        });
                        if (list.size() != before) env.i("anti-delete off: hid " + (before - list.size()) + " kept message(s)");
                    }
                } catch (Throwable t) {
                    env.e("hiding kept messages", t);
                }
                return chain.proceed();
            });
            env.i("hooked chat loading " + target.getName() + " (" + target.getParameterCount() + " params)");
            env.status.hook(Keys.F_ANTI_DELETE, null);
            return true;
        } catch (Throwable t) {
            env.e("could not hook " + target, t);
            env.status.hook(Keys.F_ANTI_DELETE, part + ": " + t);
            return false;
        }
    }

    // ---- deleting for real --------------------------------------------------------------------------

    private java.io.File handledFile() {
        return new java.io.File(env.dir, "delete_handled");
    }

    private long handledDeleteRequest() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(handledFile()))) {
            return Long.parseLong(r.readLine().trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** The app asks by writing a new timestamp; each one is handled once. */
    private synchronized void deleteKeptIfAsked() {
        long asked = env.settings.number(Keys.DELETE_KEPT_AT);
        if (asked <= handledDeleteRequest()) return;
        deleteKept();
        try (java.io.FileWriter w = new java.io.FileWriter(handledFile())) {
            w.write(Long.toString(asked));
        } catch (Throwable t) {
            env.w("could not write " + handledFile() + ": " + t);
        }
    }

    /**
     * Deletes every kept message through Telegram's own local-delete path (the same one a background
     * deletion uses): it removes them from the database, fixes the chat list and tells open chats.
     * Then forgets them. Uses account 0; kept messages aren't tagged by account.
     */
    private synchronized void deleteKept() {
        if (store.size() == 0) return;
        if (deleteLocally == null || controllerForAccount == null) {
            env.w("asked to delete kept messages, but Telegram's delete method wasn't found");
            return;
        }
        try {
            Object controller = controllerForAccount.invoke(null, 0);
            int n = 0;
            deleting.set(true);
            try {
                for (java.util.Map.Entry<String, ArrayList<Integer>> e : store.byChat().entrySet()) {
                    String[] k = e.getKey().split(":");
                    long dialogId = Long.parseLong(k[0]);
                    long channelId = Long.parseLong(k[1]);
                    deleteLocally.invoke(controller, dialogId, channelId, e.getValue());
                    n += e.getValue().size();
                }
            } finally {
                deleting.remove();
            }
            store.clear();
            env.i("deleted " + n + " kept message(s)");
        } catch (Throwable t) {
            env.e("could not delete kept messages", t);
        }
    }

    /** MessagesController.getInstance(int): the only static (int) method returning its own class. */
    private Method findGetInstance(Class<?> controller) {
        Method found = null;
        for (Method m : controller.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (Modifier.isStatic(m.getModifiers()) && p.length == 1 && p[0] == int.class
                    && m.getReturnType() == controller) {
                if (found != null) {
                    env.w("several getInstance candidates in " + controller.getName());
                    return null;
                }
                found = m;
            }
        }
        if (found != null) found.setAccessible(true);
        return found;
    }
}
