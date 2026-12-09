package io.github.bardelyne.telegramtweaks;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.os.Bundle;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.luckypray.dexkit.query.enums.UsingType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/** Smaller changes to Telegram's interface: saving stories, channel switching and IDs. */
final class Tweaks {

    private static final String TL_USER = "Lorg/telegram/tgnet/TLRPC$User;";

    private final Env env;
    private final Lookup lookup;

    /** Whether each chat ID we've seen is a channel or supergroup (shown as -100…) or a basic group. */
    static final Map<Long, Boolean> channels = new ConcurrentHashMap<>();

    private final ThreadLocal<Boolean> inStoryMenu = new ThreadLocal<>();

    Tweaks(Env env, Lookup lookup) {
        this.env = env;
        this.lookup = lookup;
    }

    void install() {
        storySaveMenu();
        noChannelSwitch();
        showIds();
    }

    // ---- saving other people's stories ---------------------------------------------------------

    /**
     * Telegram offers "Save to gallery" on other people's public stories, but only to Premium users.
     * While the story menu is being built we answer "Premium" to that check, and {@link Protected}
     * marks stories as public and unprotected when they load.
     */
    private void storySaveMenu() {
        Method menu = lookup.method("storyOptionsMenu", () -> MethodMatcher.create()
                .returnType(void.class)
                .paramTypes("org.telegram.ui.ActionBar.ActionBarPopupWindow$ActionBarPopupWindowLayout")
                .addUsingField(TL_USER + "->stories_hidden:Z", UsingType.Read)
                .addUsingField("Lorg/telegram/tgnet/tl/TL_stories$StoryItem;->pinned:Z", UsingType.Read));
        Method premium = lookup.method("isPremium", () -> MethodMatcher.create()
                .returnType(boolean.class)
                .paramCount(0)
                .addUsingField(TL_USER + "->premium:Z", UsingType.Read)
                .declaredClass(ClassMatcher.create().usingStrings("userconfing")));
        if (menu == null || premium == null) {
            env.status.hook(Keys.F_SAVE_STORIES, "Save to gallery in the story menu: "
                    + (menu == null ? "menu" : "Premium check") + " not found");
            return;
        }
        try {
            env.module.hook(menu).intercept(chain -> {
                if (!env.settings.on(Keys.SAVE_STORIES)) return chain.proceed();
                inStoryMenu.set(Boolean.TRUE);
                try {
                    return chain.proceed();
                } finally {
                    inStoryMenu.remove();
                }
            });
            env.module.hook(premium).intercept(chain ->
                    inStoryMenu.get() != null ? Boolean.TRUE : chain.proceed());
            env.status.hook(Keys.F_SAVE_STORIES, null);
        } catch (Throwable t) {
            env.e("story menu", t);
            env.status.hook(Keys.F_SAVE_STORIES, "Story menu: " + t);
        }
    }

    // ---- no accidental channel switch ----------------------------------------------------------

    /**
     * At the end of a channel, pulling up opens the next unread channel (or, in forums, topic). The
     * drawable behind it asks one static method for the next dialog; we answer "none", route the
     * chat and topic variants to the same empty path, and skip its drawing, so pulling up just bounces.
     */
    private void noChannelSwitch() {
        Method next = lookup.method("nextUnreadDialog", () -> MethodMatcher.create()
                .returnType("org.telegram.tgnet.TLRPC$Dialog")
                .paramTypes(long.class, int.class, int.class, boolean.class, int[].class));
        if (next == null || !Modifier.isStatic(next.getModifiers())) {
            env.status.hook(Keys.F_CHANNEL_SWITCH, "Next-channel lookup not found");
            return;
        }
        Class<?> drawable = next.getDeclaringClass();
        String nextDescriptor = descriptor(next);
        Method empty = lookup.method("pullDownUpdate", () -> MethodMatcher.create()
                .declaredClass(drawable.getName())
                .returnType(void.class)
                .paramCount(0)
                .addInvoke(nextDescriptor));
        try {
            env.module.hook(next).intercept(chain ->
                    env.settings.on(Keys.NO_CHANNEL_SWITCH) ? null : chain.proceed());
            int hooked = 1;
            for (Method m : drawable.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) continue;
                Class<?>[] p = m.getParameterTypes();
                boolean draw = p.length == 4 && p[0] == Canvas.class && p[2] == float.class && p[3] == float.class;
                boolean panel = p.length == 3 && p[0] == Canvas.class && p[1] == int.class && p[2] == int.class;
                boolean showPanel = p.length == 2 && p[0] == boolean.class && View.class.isAssignableFrom(p[1]);
                boolean chat = p.length == 1 && p[0].getName().equals("org.telegram.tgnet.TLRPC$Chat");
                boolean topic = p.length == 0 && empty != null && !m.equals(empty);
                if (draw || panel) {
                    env.module.hook(m).intercept(chain -> env.settings.on(Keys.NO_CHANNEL_SWITCH) ? null : chain.proceed());
                } else if (showPanel) {
                    env.module.hook(m).intercept(chain -> env.settings.on(Keys.NO_CHANNEL_SWITCH) && Boolean.TRUE.equals(chain.getArg(0))
                            ? chain.proceed(new Object[]{false, chain.getArg(1)}) : chain.proceed());
                } else if ((chat || topic) && empty != null) {
                    env.module.hook(m).intercept(chain -> {
                        if (!env.settings.on(Keys.NO_CHANNEL_SWITCH)) return chain.proceed();
                        empty.invoke(chain.getThisObject());
                        return null;
                    });
                } else {
                    continue;
                }
                hooked++;
            }
            env.i("channel switch: " + hooked + " hooks on " + drawable.getName());
            env.status.hook(Keys.F_CHANNEL_SWITCH, null);
            if (empty == null) env.status.hook(Keys.F_CHANNEL_SWITCH, "Forum topics: update method not found");
        } catch (Throwable t) {
            env.e("channel switch", t);
            env.status.hook(Keys.F_CHANNEL_SWITCH, "Hooking: " + t);
        }
    }

    // ---- IDs on profiles -----------------------------------------------------------------------

    /** Our item's ID in the profile's ⋮ menu; Telegram's own items use small numbers. */
    private static final int COPY_ID = 0x7e1d;

    private final Map<Object, Bundle> profileArgs = new WeakHashMap<>();
    private final ThreadLocal<Object[]> buildingMenu = new ThreadLocal<>();
    private final java.util.Set<Class<?>> clickHandlers = ConcurrentHashMap.newKeySet();

    /**
     * An "ID …" item in every profile's ⋮ menu; tapping it copies the ID. Profiles are
     * {@code org.telegram.ui.ProfileActivity}, which keeps its name and gets the user or chat ID in its
     * arguments. Telegram rebuilds that menu in one method (found by a string only it uses); we add our
     * item after each rebuild, and answer its tap in the profile's menu click handler.
     */
    private void showIds() {
        try {
            Class<?> profile = Class.forName("org.telegram.ui.ProfileActivity", false, env.classLoader);
            int ctors = 0;
            for (Constructor<?> c : profile.getDeclaredConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length == 0 || p[0] != Bundle.class) continue;
                env.module.hook(c).intercept(chain -> {
                    Object r = chain.proceed();
                    Object args = chain.getArg(0);
                    if (args instanceof Bundle) {
                        synchronized (profileArgs) {
                            profileArgs.put(chain.getThisObject(), (Bundle) args);
                        }
                    }
                    return r;
                });
                ctors++;
            }
            if (ctors == 0) {
                env.status.hook(Keys.F_IDS, "Profile arguments not found");
                return;
            }

            Method build = lookup.method("profileMenu", () -> MethodMatcher.create()
                    .declaredClass(profile.getName())
                    .returnType(void.class)
                    .paramTypes(boolean.class)
                    .usingStrings("DeleteTopics"));
            Method addItem = build == null ? null : addItemMethod(profile);
            if (addItem == null) {
                env.status.hook(Keys.F_IDS, "Profile menu: " + (build == null ? "builder" : "add-item method") + " not found");
                return;
            }
            // The menu builder fills one menu item (the ⋮ button); note which while it runs.
            env.module.hook(addItem).intercept(chain -> {
                Object[] menu = buildingMenu.get();
                if (menu != null && menu[0] == null) menu[0] = chain.getThisObject();
                return chain.proceed();
            });
            env.module.hook(build).intercept(chain -> {
                Object[] menu = new Object[1];
                buildingMenu.set(menu);
                Object r;
                try {
                    r = chain.proceed();
                } finally {
                    buildingMenu.remove();
                }
                if (menu[0] == null || !env.settings.on(Keys.SHOW_IDS)) return r;
                try {
                    String id = idOf(chain.getThisObject());
                    if (id != null) {
                        View view = (View) menu[0];
                        int icon = view.getResources().getIdentifier("msg_copy", "drawable", view.getContext().getPackageName());
                        addItem.invoke(menu[0], COPY_ID, icon, "ID " + id);
                    }
                } catch (Throwable t) {
                    env.e("profile menu ID", t);
                }
                return r;
            });

            // The tap goes to the click handler the profile gives its action bar; catch it as it's set.
            Method setHandler = null;
            Class<?> bar = null;
            for (Class<?> c = profile; c != null && bar == null; c = c.getSuperclass()) {
                try {
                    bar = c.getDeclaredField("actionBar").getType();
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (bar == null) throw new NoSuchFieldException("actionBar");
            for (Method m : bar.getDeclaredMethods()) {
                if (m.getName().equals("setActionBarMenuOnItemClick") && m.getParameterTypes().length == 1) setHandler = m;
            }
            if (setHandler == null) throw new NoSuchMethodException("setActionBarMenuOnItemClick");
            env.module.hook(setHandler).intercept(chain -> {
                Object handler = chain.getArg(0);
                if (handler != null && fieldOf(handler.getClass(), profile) != null) {
                    try {
                        hookClickHandler(handler.getClass(), profile);
                    } catch (Throwable t) {
                        env.e("profile menu click", t);
                    }
                }
                return chain.proceed();
            });
            env.i("profile IDs: menu " + build + ", add item " + addItem);
            env.status.hook(Keys.F_IDS, null);
        } catch (Throwable t) {
            env.e("show IDs", t);
            env.status.hook(Keys.F_IDS, "Profile page: " + t);
        }
    }

    /** ActionBarMenuItem.addSubItem(id, icon, text): a menu-item field type's (int, int, String) method returning a view. */
    private static Method addItemMethod(Class<?> profile) {
        for (Field f : profile.getDeclaredFields()) {
            Class<?> t = f.getType();
            if (!FrameLayout.class.isAssignableFrom(t)) continue;
            for (Method m : t.getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 3 && p[0] == int.class && p[1] == int.class && p[2] == String.class
                        && View.class.isAssignableFrom(m.getReturnType())) return m;
            }
        }
        return null;
    }

    private void hookClickHandler(Class<?> handler, Class<?> profile) throws Exception {
        if (!clickHandlers.add(handler)) return;
        Field owner = fieldOf(handler, profile);
        for (Method m : handler.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() != void.class || p.length != 1 || p[0] != int.class) continue;
            env.module.hook(m).intercept(chain -> {
                if (!Integer.valueOf(COPY_ID).equals(chain.getArg(0))) return chain.proceed();
                Object fragment = owner.get(chain.getThisObject());
                String id = idOf(fragment);
                Object bar = actionBar(fragment);
                if (id != null && bar instanceof View) {
                    Context ctx = ((View) bar).getContext();
                    ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("ID", id));
                    Toast.makeText(ctx, "ID copied", Toast.LENGTH_SHORT).show();
                }
                return null;
            });
            env.i("profile IDs: click handler " + m);
            return;
        }
        env.w("profile IDs: no click method in " + handler.getName());
    }

    private static Object actionBar(Object fragment) throws Exception {
        for (Class<?> c = fragment.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("actionBar");
                f.setAccessible(true);
                return f.get(fragment);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Field fieldOf(Class<?> c, Class<?> type) {
        for (Field f : c.getDeclaredFields()) {
            if (f.getType() == type) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private String idOf(Object fragment) {
        Bundle args;
        synchronized (profileArgs) {
            args = profileArgs.get(fragment);
        }
        return args == null ? null : idOf(args);
    }

    /** The ID as bots and the API write it: users as is, channels -100…, basic groups negative. */
    private static String idOf(Bundle args) {
        long user = args.getLong("user_id", 0);
        if (user > 0) return Long.toString(user);
        long chat = args.getLong("chat_id", 0);
        if (chat <= 0) chat = args.getInt("chat_id", 0);
        if (chat <= 0) return null;
        Boolean channel = channels.get(chat);
        return (channel == null || channel ? "-100" : "-") + chat;
    }

    static String descriptor(Method m) {
        StringBuilder sb = new StringBuilder(type(m.getDeclaringClass())).append("->").append(m.getName()).append('(');
        for (Class<?> p : m.getParameterTypes()) sb.append(type(p));
        return sb.append(')').append(type(m.getReturnType())).toString();
    }

    private static String type(Class<?> c) {
        if (c.isArray()) return "[" + type(c.getComponentType());
        if (c == void.class) return "V";
        if (c == boolean.class) return "Z";
        if (c == int.class) return "I";
        if (c == long.class) return "J";
        if (c == float.class) return "F";
        if (c == double.class) return "D";
        if (c == byte.class) return "B";
        if (c == char.class) return "C";
        if (c == short.class) return "S";
        return "L" + c.getName().replace('.', '/') + ";";
    }
}
