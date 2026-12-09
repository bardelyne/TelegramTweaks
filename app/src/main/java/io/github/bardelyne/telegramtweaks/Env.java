package io.github.bardelyne.telegramtweaks;

import android.content.pm.ApplicationInfo;
import android.util.Log;

import java.io.File;

import io.github.libxposed.api.XposedModule;

/** Everything a feature needs: the framework, Telegram's class loader, settings, status and storage. */
final class Env {

    final XposedModule module;
    final ClassLoader classLoader;
    final ApplicationInfo app;
    /** /data/data/<telegram>/files/tgkeep: private to Telegram, wiped if Telegram is uninstalled. */
    final File dir;
    final Settings settings;
    final Status status = new Status();

    Env(XposedModule module, ClassLoader classLoader, ApplicationInfo app) {
        this.module = module;
        this.classLoader = classLoader;
        this.app = app;
        this.dir = new File(app.dataDir, "files/tgkeep");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        this.settings = new Settings(module, this);
    }

    void i(String msg) { module.log(Log.INFO, Entry.TAG, msg); }

    void w(String msg) { module.log(Log.WARN, Entry.TAG, msg); }

    void e(String msg, Throwable t) { module.log(Log.ERROR, Entry.TAG, msg, t); }
}
