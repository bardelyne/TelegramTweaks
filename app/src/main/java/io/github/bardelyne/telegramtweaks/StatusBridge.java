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
        env.w("status: not working on Telegram " + version + ": " + broken);
        new Handler(Looper.getMainLooper()).postDelayed(() -> Toast.makeText(context,
                "Telegram Tweaks: " + broken + " not working on Telegram " + version + ". Open Telegram Tweaks for details.",
                Toast.LENGTH_LONG).show(), 3000);
    }
}
