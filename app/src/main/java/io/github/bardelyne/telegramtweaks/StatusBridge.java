package io.github.bardelyne.telegramtweaks;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Runs inside Telegram once it has started. It does two things:
 * <ul>
 *   <li>answers status requests from the settings app (Telegram can't see other apps, so the app
 *       includes a {@link PendingIntent} that only it can create, and we reply through it);</li>
 *   <li>after a Telegram update, if any feature failed to attach, shows a one-time toast saying so.</li>
 * </ul>
 */
final class StatusBridge {

    private final Env env;

    StatusBridge(Env env) {
        this.env = env;
    }

    /** Telegram's Application isn't created yet when hooks are installed; wait for the main loop. */
    void install() {
        new Handler(Looper.getMainLooper()).post(this::start);
    }

    @SuppressLint("PrivateApi")
    private void start() {
        try {
            Application app = (Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app == null) {
                env.w("status: Telegram has no Application yet");
                return;
            }
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            String version = pi.versionName;
            long code = pi.getLongVersionCode();

            IntentFilter filter = new IntentFilter(Keys.ACTION_STATUS_REQUEST);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    reply(context, intent, version, code);
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            env.i("status: ready (Telegram " + version + ", " + code + ")");
            warnIfBroken(app, version, code);
        } catch (Throwable t) {
            env.e("status: could not start", t);
        }
    }

    private void reply(Context context, Intent intent, String version, long code) {
        try {
            Bundle extras = intent.getExtras();
            Object raw = extras == null ? null : extras.get(Keys.EXTRA_REPLY);
            if (!(raw instanceof PendingIntent)) return;
            PendingIntent reply = (PendingIntent) raw;
            // Telegram can't see other apps, so Android usually hides the creator (null). A PendingIntent
            // always runs as whoever created it, never as Telegram, and the report only holds versions and
            // counters, so answering is harmless; still refuse one that visibly belongs to someone else.
            String creator = reply.getCreatorPackage();
            if (creator != null && !BuildInfo.PACKAGE.equals(creator)) {
                env.w("status: ignored request from " + creator);
                return;
            }
            Intent fill = new Intent().putExtra(Keys.EXTRA_STATUS, env.status.toBundle(version, code));
            reply.send(context, 0, fill);
            env.i("status: sent report");
        } catch (Throwable t) {
            env.e("status: could not reply", t);
        }
    }

    /** One toast per Telegram version, only when something didn't attach. */
    private void warnIfBroken(Context context, String version, long code) {
        String broken = env.status.broken();
        if (!broken.isEmpty()) env.w("status: problems: " + env.status.problemText());
        File marker = new File(env.dir, "warned_version");
        try {
            String last = marker.isFile() ? new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8) : "";
            if (broken.isEmpty()) {
                if (!last.isEmpty()) marker.delete(); // working again: warn afresh next time it breaks
                return;
            }
            if (last.equals(Long.toString(code))) return;
            Files.write(marker.toPath(), Long.toString(code).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            env.w("status: marker: " + e);
        }
        String names = translateFeatures(context, broken);
        env.w("status: not working on Telegram " + version + ": " + names);
        new Handler(Looper.getMainLooper()).postDelayed(() -> Toast.makeText(context,
                moduleString(context, R.string.toast_broken, names, version),
                Toast.LENGTH_LONG).show(), 3000);
    }

    /** Feature keys from {@link Status#broken()} rendered in this module's own strings. */
    private String translateFeatures(Context ctx, String keys) {
        if (keys.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String key : keys.split(", ")) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(featureName(ctx, key));
        }
        return sb.toString();
    }

    private String featureName(Context ctx, String key) {
        switch (key) {
            case Keys.F_ANTI_DELETE: return moduleString(ctx, R.string.feature_anti_delete);
            case Keys.F_GHOST: return moduleString(ctx, R.string.feature_ghost);
            case Keys.F_EDIT_HISTORY: return moduleString(ctx, R.string.feature_edit_history);
            case Keys.F_SECONDS: return moduleString(ctx, R.string.feature_seconds);
            case Keys.F_ADS: return moduleString(ctx, R.string.feature_ads);
            case Keys.F_UNLOCK: return moduleString(ctx, R.string.feature_unlock);
            case Keys.F_TIMED_MEDIA: return moduleString(ctx, R.string.feature_timed_media);
            case Keys.F_SCREENSHOTS: return moduleString(ctx, R.string.feature_screenshots);
            case Keys.F_SAVE_STORIES: return moduleString(ctx, R.string.feature_save_stories);
            case Keys.F_IDS: return moduleString(ctx, R.string.feature_show_ids);
            case Keys.F_CHANNEL_SWITCH: return moduleString(ctx, R.string.feature_no_channel_switch);
            default: return key;
        }
    }

    /** Reads a string from this module's own APK, which runs inside Telegram here. */
    private String moduleString(Context ctx, int resId, Object... args) {
        try {
            Context module = ctx.createPackageContext(BuildInfo.PACKAGE, Context.CONTEXT_IGNORE_SECURITY);
            return args.length == 0 ? module.getString(resId) : module.getString(resId, args);
        } catch (Throwable t) {
            env.w("status: module context: " + t);
            return String.valueOf(resId); // unreachable in practice; never crash a toast
        }
    }
}
