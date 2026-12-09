package io.github.bardelyne.telegramtweaks;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

/** Module entry point, listed in META-INF/xposed/java_init.list. */
public final class Entry extends XposedModule {

    static final String TAG = "TelegramTweaks";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage()) return;

        log(Log.INFO, TAG, "loaded into " + param.getPackageName()
                + " via " + getFrameworkName() + " " + getFrameworkVersion()
                + " (API " + getApiVersion() + ")");

        Env env = new Env(this, param.getClassLoader(), param.getApplicationInfo());
        KeptStore store = new KeptStore(env);
        EditStore edits = new EditStore(env);
        // Each feature is independent: if one can't find its target after a Telegram update, it logs
        // why and switches itself off, and the others keep working.
        try (Lookup lookup = new Lookup(env)) {
            new AntiDelete(env, store, lookup).install();
            SecretChats secret = new SecretChats(env, store, lookup);
            secret.install();
            new KeptChats(env, store, lookup).install();
            new Marks(env, store, edits, lookup, secret).install();
            new Tweaks(env, lookup).install();
        }
        new EditHistory(env, edits).install();
        new Protected(env).install();
        new Ghost(env).install();
        new StatusBridge(env).install();
    }
}
