package io.github.bardelyne.telegramtweaks;

import android.content.SharedPreferences;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;

/**
 * The switches from the settings app, read inside Telegram. LSPosed keeps these preferences in sync
 * with the app, so a switch takes effect immediately, without restarting Telegram.
 */
final class Settings {

    interface Listener {
        void changed(boolean on);
    }

    private final Env env;
    private final SharedPreferences prefs;
    private final Map<String, Listener> listeners = new ConcurrentHashMap<>();
    private final Map<String, Runnable> commands = new ConcurrentHashMap<>();
    // Held here: SharedPreferences may only keep a weak reference to it.
    private final SharedPreferences.OnSharedPreferenceChangeListener onChange;

    Settings(XposedModule module, Env env) {
        this.env = env;
        SharedPreferences p = null;
        try {
            p = module.getRemotePreferences(Keys.PREFS);
        } catch (Throwable t) {
            env.w("settings unavailable, every feature stays on: " + t);
        }
        prefs = p;
        onChange = (sp, key) -> {
            if (key == null) return;
            Runnable command = commands.get(key);
            if (command != null) {
                env.i("command " + key);
                try {
                    command.run();
                } catch (Throwable t) {
                    env.e("running " + key, t);
                }
                return;
            }
            boolean on = on(key);
            env.i("setting " + key + " -> " + (on ? "on" : "off"));
            Listener l = listeners.get(key);
            if (l != null) {
                try {
                    l.changed(on);
                } catch (Throwable t) {
                    env.e("reacting to " + key, t);
                }
            }
        };
        if (prefs != null) prefs.registerOnSharedPreferenceChangeListener(onChange);
    }

    boolean on(String key) {
        if (prefs == null) return true;
        try {
            return prefs.getBoolean(key, true);
        } catch (Throwable t) {
            return true;
        }
    }

    void listen(String key, Listener listener) {
        listeners.put(key, listener);
    }

    /** Runs {@code command} whenever the app changes {@code key} (a timestamp, see {@link Keys#DELETE_KEPT_AT}). */
    void onCommand(String key, Runnable command) {
        commands.put(key, command);
    }

    long number(String key) {
        if (prefs == null) return 0;
        try {
            return prefs.getLong(key, 0);
        } catch (Throwable t) {
            return 0;
        }
    }
}
