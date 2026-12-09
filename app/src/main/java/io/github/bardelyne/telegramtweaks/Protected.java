package io.github.bardelyne.telegramtweaks;

import android.view.ViewGroup;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Content the sender restricted: protected chats, view-once and self-destructing media, protected
 * stories, and screenshots.
 *
 * <p>The restrictions arrive as flags on Telegram's own network objects ({@code noforwards},
 * {@code ttl_seconds}). Those classes keep their names in release builds, so we clear the flags as
 * Telegram parses each object, through the static {@code TLdeserialize} factories, and the rest of
 * Telegram treats the content as ordinary. Objects already in memory keep their flags until Telegram
 * loads them again, for example when a chat is reopened.
 *
 * <p>Screenshots are blocked by {@code FLAG_SECURE} on Telegram's windows and secure video surfaces;
 * we remove it where windows are added and updated. Telegram doesn't detect screenshots itself, so
 * nobody is told.
 */
final class Protected {

    private static final String TLRPC = "org.telegram.tgnet.TLRPC$";

    private final Env env;

    Protected(Env env) {
        this.env = env;
    }

    void install() {
        hookMessages();
        hookChats();
        hookUserFull();
        hookStories();
        hookScreenshots();
    }

    // ---- messages: noforwards and timed media ------------------------------------------------

    private void hookMessages() {
        Field noforwards, out, ttl, media, mediaTtl;
        Method factory;
        try {
            Class<?> msg = cls(TLRPC + "Message");
            noforwards = msg.getField("noforwards");
            out = msg.getField("out");
            ttl = msg.getField("ttl");
            media = msg.getField("media");
            mediaTtl = media.getType().getField("ttl_seconds");
            factory = factory(msg);
        } catch (Throwable t) {
            env.e("protected: messages", t);
            env.status.hook(Keys.F_UNLOCK, "Messages: " + t);
            env.status.hook(Keys.F_TIMED_MEDIA, "Messages: " + t);
            return;
        }
        try {
            env.module.hook(factory).intercept(chain -> {
                Object m = chain.proceed();
                if (m == null) return null;
                try {
                    if (env.settings.on(Keys.UNLOCK) && noforwards.getBoolean(m)) {
                        noforwards.setBoolean(m, false);
                    }
                    if (env.settings.on(Keys.TIMED_MEDIA) && !out.getBoolean(m)) {
                        Object md = media.get(m);
                        if (md != null && mediaTtl.getInt(md) != 0) {
                            // Covers view-once photos, videos, voice and video messages (ttl 0x7fffffff)
                            // and timed ones; without a ttl Telegram shows, keeps and saves them normally.
                            mediaTtl.setInt(md, 0);
                            ttl.setInt(m, 0);
                            env.status.timedKept.incrementAndGet();
                        }
                    }
                } catch (Throwable ignored) {
                }
                return m;
            });
            env.status.hook(Keys.F_UNLOCK, null);
            env.status.hook(Keys.F_TIMED_MEDIA, null);
        } catch (Throwable t) {
            env.e("protected: hooking messages", t);
            env.status.hook(Keys.F_UNLOCK, "Messages: " + t);
            env.status.hook(Keys.F_TIMED_MEDIA, "Messages: " + t);
        }
    }

    // ---- chats and private chats -------------------------------------------------------------

    private void hookChats() {
        try {
            Class<?> chat = cls(TLRPC + "Chat");
            Field noforwards = chat.getField("noforwards");
            Field creator = chat.getField("creator");
            Field adminRights = chat.getField("admin_rights");
            Field id = chat.getField("id");
            int hooked = 0;
            for (Method m : chat.getDeclaredMethods()) {
                if (!isFactory(m, chat)) continue;
                env.module.hook(m).intercept(chain -> {
                    Object c = chain.proceed();
                    if (c == null) return null;
                    try {
                        // For Show IDs: channels and supergroups are written -100…, basic groups -….
                        Tweaks.channels.put(id.getLong(c), c.getClass().getSimpleName().toLowerCase().contains("channel"));
                    } catch (Throwable ignored) {
                    }
                    if (!env.settings.on(Keys.UNLOCK)) return c;
                    try {
                        // Leave our own chats alone, so "Restrict saving content" in their settings still
                        // shows what the chat really has.
                        if (noforwards.getBoolean(c) && !creator.getBoolean(c) && adminRights.get(c) == null) {
                            noforwards.setBoolean(c, false);
                        }
                    } catch (Throwable ignored) {
                    }
                    return c;
                });
                hooked++;
            }
            if (hooked == 0) throw new NoSuchMethodException("TLRPC.Chat.TLdeserialize");
            env.status.hook(Keys.F_UNLOCK, null);
        } catch (Throwable t) {
            env.e("protected: chats", t);
            env.status.hook(Keys.F_UNLOCK, "Groups and channels: " + t);
        }
    }

    private void hookUserFull() {
        try {
            Class<?> full = cls(TLRPC + "UserFull");
            // Only the other person's protection: our own switch for the chat keeps showing its real state.
            Field peer = full.getField("noforwards_peer_enabled");
            env.module.hook(factory(full)).intercept(chain -> {
                Object u = chain.proceed();
                if (u != null && env.settings.on(Keys.UNLOCK)) {
                    try {
                        peer.setBoolean(u, false);
                    } catch (Throwable ignored) {
                    }
                }
                return u;
            });
            env.status.hook(Keys.F_UNLOCK, null);
        } catch (Throwable t) {
            env.e("protected: private chats", t);
            env.status.hook(Keys.F_UNLOCK, "Private chats: " + t);
        }
    }

    // ---- stories -----------------------------------------------------------------------------

    private void hookStories() {
        try {
            Class<?> story = cls("org.telegram.tgnet.tl.TL_stories$StoryItem");
            Field noforwards = story.getField("noforwards");
            Field isPublic = story.getField("isPublic");
            Field out = story.getField("out");
            env.module.hook(factory(story)).intercept(chain -> {
                Object s = chain.proceed();
                if (s != null && env.settings.on(Keys.SAVE_STORIES) && !out.getBoolean(s)) {
                    try {
                        noforwards.setBoolean(s, false);
                        // Telegram only offers saving for public stories; ours keep their real setting.
                        isPublic.setBoolean(s, true);
                    } catch (Throwable ignored) {
                    }
                }
                return s;
            });
            env.status.hook(Keys.F_SAVE_STORIES, null);
        } catch (Throwable t) {
            env.e("protected: stories", t);
            env.status.hook(Keys.F_SAVE_STORIES, "Protected stories: " + t);
        }
    }

    // ---- screenshots -------------------------------------------------------------------------

    private void hookScreenshots() {
        int hooked = 0;
        try {
            Class<?> global = Class.forName("android.view.WindowManagerGlobal");
            for (Method m : global.getDeclaredMethods()) {
                if (!m.getName().equals("addView") && !m.getName().equals("updateViewLayout")) continue;
                int at = -1;
                Class<?>[] p = m.getParameterTypes();
                for (int i = 0; i < p.length; i++) if (p[i] == ViewGroup.LayoutParams.class) at = i;
                if (at < 0) continue;
                final int arg = at;
                env.module.hook(m).intercept(chain -> {
                    if (env.settings.on(Keys.SCREENSHOTS)) {
                        Object lp = chain.getArg(arg);
                        if (lp instanceof WindowManager.LayoutParams) {
                            WindowManager.LayoutParams w = (WindowManager.LayoutParams) lp;
                            if ((w.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                                w.flags &= ~WindowManager.LayoutParams.FLAG_SECURE;
                            }
                        }
                    }
                    return chain.proceed();
                });
                hooked++;
            }
        } catch (Throwable t) {
            env.e("protected: windows", t);
        }
        try {
            Method secure = android.view.SurfaceView.class.getMethod("setSecure", boolean.class);
            env.module.hook(secure).intercept(chain -> {
                if (env.settings.on(Keys.SCREENSHOTS) && Boolean.TRUE.equals(chain.getArg(0))) {
                    return chain.proceed(new Object[]{false});
                }
                return chain.proceed();
            });
            hooked++;
        } catch (Throwable t) {
            env.e("protected: video surfaces", t);
        }
        env.status.hook(Keys.F_SCREENSHOTS, hooked >= 2 ? null : "Could not reach Android's window settings");
    }

    // ---- helpers -----------------------------------------------------------------------------

    private Class<?> cls(String name) throws ClassNotFoundException {
        return Class.forName(name, false, env.classLoader);
    }

    /** The static {@code TLdeserialize(InputSerializedData, int, boolean)} of a TL base class. */
    private static Method factory(Class<?> base) throws NoSuchMethodException {
        for (Method m : base.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (isFactory(m, base) && p.length == 3) return m;
        }
        throw new NoSuchMethodException(base.getSimpleName() + ".TLdeserialize");
    }

    private static boolean isFactory(Method m, Class<?> base) {
        Class<?>[] p = m.getParameterTypes();
        return m.getName().equals("TLdeserialize") && Modifier.isStatic(m.getModifiers())
                && m.getReturnType() == base && p.length >= 3 && p[1] == int.class && p[2] == boolean.class;
    }
}
