package io.github.bardelyne.telegramtweaks;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.widget.ImageView;
import android.widget.FrameLayout;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.service.HookedTarget;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * Settings and status screen. Switches are written to LSPosed's remote preferences, which Telegram
 * reads live. Status comes from Telegram itself, on request, and the last report is kept for when
 * Telegram isn't running.
 */
public final class MainActivity extends Activity {

    /** Telegram's own day and night settings colours. */
    private static final class Palette {
        final int header, headerText, headerSub, gray, block, title, sub, section, divider, accent, red, green, orange;

        Palette(int header, int headerText, int headerSub, int gray, int block, int title, int sub, int section,
                int divider, int accent, int red, int green, int orange) {
            this.header = header; this.headerText = headerText; this.headerSub = headerSub; this.gray = gray;
            this.block = block; this.title = title; this.sub = sub; this.section = section; this.divider = divider;
            this.accent = accent; this.red = red; this.green = green; this.orange = orange;
        }

        static final Palette LIGHT = new Palette(0xFF527DA3, 0xFFFFFFFF, 0xFFD5E4F1, 0xFFF0F0F0, 0xFFFFFFFF,
                0xFF222222, 0xFF8A8A8A, 0xFF3A8BD2, 0xFFE8E8E8, 0xFF3390EC, 0xFFE53935, 0xFF34A853, 0xFFEF8A1A);
        static final Palette DARK = new Palette(0xFF212D3B, 0xFFFFFFFF, 0xFF8FA5BA, 0xFF151E27, 0xFF1D2733,
                0xFFF5F5F5, 0xFF7F8B98, 0xFF64B5EF, 0xFF111A24, 0xFF5EB5F7, 0xFFEF5350, 0xFF4CC269, 0xFFF0A040);
    }

    private Palette c;

    private final Handler main = new Handler(Looper.getMainLooper());
    private XposedService service;
    private SharedPreferences remote;     // switches, shared with Telegram through LSPosed
    private SharedPreferences reports;    // last status report per Telegram package, local to this app

    private LinearLayout root;
    private float dp;
    private boolean dark;

    private final BroadcastReceiver replies = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Bundle status = intent.getBundleExtra(Keys.EXTRA_STATUS);
            String pkg = intent.getStringExtra("pkg");
            if (status == null || pkg == null) return;
            saveReport(pkg, status);
            render();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dp = getResources().getDisplayMetrics().density;
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        reports = getSharedPreferences("reports", MODE_PRIVATE);
        if (getActionBar() != null) getActionBar().hide();

        c = dark ? Palette.DARK : Palette.LIGHT;
        getWindow().setStatusBarColor(c.header);
        getWindow().setNavigationBarColor(c.gray);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(c.gray);
        scroll.addView(root);
        setContentView(scroll);

        render();
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService s) {
                main.post(() -> {
                    service = s;
                    try {
                        remote = s.getRemotePreferences(Keys.PREFS);
                    } catch (Throwable t) {
                        remote = null;
                    }
                    render();
                    requestStatus();
                });
            }

            @Override
            public void onServiceDied(XposedService s) {
                main.post(() -> {
                    service = null;
                    remote = null;
                    render();
                });
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(Keys.ACTION_STATUS_REPLY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(replies, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(replies, filter);
        }
        requestStatus();
    }

    @Override
    protected void onStop() {
        unregisterReceiver(replies);
        super.onStop();
    }

    // ---- talking to Telegram --------------------------------------------------------------------

    /** Ask every installed Telegram to report. Replies arrive through a PendingIntent only we can make. */
    private void requestStatus() {
        int i = 0;
        for (String pkg : installedTelegrams()) {
            Intent reply = new Intent(Keys.ACTION_STATUS_REPLY).setPackage(getPackageName()).putExtra("pkg", pkg);
            PendingIntent pi = PendingIntent.getBroadcast(this, i++, reply,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            sendBroadcast(new Intent(Keys.ACTION_STATUS_REQUEST).setPackage(pkg).putExtra(Keys.EXTRA_REPLY, pi));
        }
        // If Telegram is running but in the background, Android may hold the request until it wakes up.
        main.postDelayed(this::render, 1500);
    }

    private List<String> installedTelegrams() {
        List<String> out = new ArrayList<>();
        for (String pkg : Keys.TELEGRAM_PACKAGES) {
            try {
                getPackageManager().getPackageInfo(pkg, 0);
                out.add(pkg);
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        return out;
    }

    private void saveReport(String pkg, Bundle b) {
        SharedPreferences.Editor e = reports.edit().putBoolean(pkg + ".has", true);
        for (String key : b.keySet()) {
            Object v = b.get(key);
            if (v instanceof String) e.putString(pkg + "." + key, (String) v);
            else if (v instanceof Integer) e.putInt(pkg + "." + key, (Integer) v);
            else if (v instanceof Long) e.putLong(pkg + "." + key, (Long) v);
        }
        e.apply();
    }

    private HookedTarget runningTarget(String pkg) {
        if (service == null) return null;
        try {
            for (HookedTarget t : service.getRunningTargets()) {
                if (t.getProcessName().equals(pkg)) return t;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private long ownVersionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    private String ownVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    // ---- UI: laid out like Telegram's own settings -----------------------------------------------

    private void render() {
        root.removeAllViews();
        header();

        // Status
        List<String> telegrams = installedTelegrams();
        String reportPkg = null;
        for (String pkg : telegrams) {
            if (reportPkg == null && reports.getBoolean(pkg + ".has", false)) reportPkg = pkg;
        }
        LinearLayout status = block(getString(R.string.section_status));
        if (service == null) {
            status.addView(row(R.drawable.ic_close, c.red, getString(R.string.str_module_not_active),
                    getString(R.string.str_enable_hint), null, null, null));
        } else {
            status.addView(row(R.drawable.ic_check, c.green, getString(R.string.str_module_active),
                    service.getFrameworkName() + " " + service.getFrameworkVersion() + " · API " + service.getApiVersion(),
                    null, null, null));
        }
        if (telegrams.isEmpty()) {
            status.addView(divider(true));
            status.addView(row(R.drawable.ic_close, c.sub, getString(R.string.str_not_installed), null, null, null, null));
        }
        for (String pkg : telegrams) {
            status.addView(divider(true));
            status.addView(telegramRow(pkg));
        }
        root.addView(status);
        gap(null);

        // Messages
        LinearLayout msgs = block(getString(R.string.section_messages));
        msgs.addView(featureRow(0, 0, Keys.ANTI_DELETE, getString(R.string.feature_anti_delete),
                getString(R.string.feature_anti_delete_summary),
                reportPkg, Keys.F_ANTI_DELETE, reportPkg == null ? null
                        : getString(R.string.kept_count, reports.getInt(reportPkg + ".keptTotal", 0))));
        View del = row(0, 0, getString(R.string.action_delete_kept), null, null, null, v -> confirmDeleteKept());
        ((TextView) del.findViewWithTag("title")).setTextColor(c.red);
        del.setEnabled(remote != null);
        del.setMinimumHeight(px(48));
        msgs.addView(del);
        msgs.addView(divider(false));
        msgs.addView(featureRow(0, 0, Keys.EDIT_HISTORY, getString(R.string.feature_edit_history),
                getString(R.string.feature_edit_history_summary),
                reportPkg, Keys.F_EDIT_HISTORY, reportPkg == null ? null
                        : getString(R.string.edited_count, reports.getInt(reportPkg + ".editedTotal", 0))));
        msgs.addView(divider(false));
        msgs.addView(featureRow(0, 0, Keys.SECONDS, getString(R.string.feature_seconds),
                getString(R.string.feature_seconds_summary),
                reportPkg, Keys.F_SECONDS, null));
        msgs.addView(divider(false));
        msgs.addView(featureRow(0, 0, Keys.HIDE_ADS, getString(R.string.feature_ads),
                getString(R.string.feature_ads_summary),
                reportPkg, Keys.F_ADS, count(reportPkg, "adsBlocked")));
        root.addView(msgs);
        gap(getString(R.string.note_anti_delete));

        // Protected content
        LinearLayout prot = block(getString(R.string.section_protected));
        prot.addView(featureRow(0, 0, Keys.UNLOCK, getString(R.string.feature_unlock),
                getString(R.string.feature_unlock_summary),
                reportPkg, Keys.F_UNLOCK, null));
        prot.addView(divider(false));
        prot.addView(featureRow(0, 0, Keys.TIMED_MEDIA, getString(R.string.feature_timed_media),
                getString(R.string.feature_timed_media_summary),
                reportPkg, Keys.F_TIMED_MEDIA, reportPkg == null ? null
                        : getString(R.string.timed_count, reports.getInt(reportPkg + ".timedKept", 0))));
        prot.addView(divider(false));
        prot.addView(featureRow(0, 0, Keys.SCREENSHOTS, getString(R.string.feature_screenshots),
                getString(R.string.feature_screenshots_summary),
                reportPkg, Keys.F_SCREENSHOTS, null));
        prot.addView(divider(false));
        prot.addView(featureRow(0, 0, Keys.SAVE_STORIES, getString(R.string.feature_save_stories),
                getString(R.string.feature_save_stories_summary),
                reportPkg, Keys.F_SAVE_STORIES, null));
        root.addView(prot);
        gap(getString(R.string.note_protected));

        // Interface
        LinearLayout ui = block(getString(R.string.section_interface));
        ui.addView(featureRow(0, 0, Keys.SHOW_IDS, getString(R.string.feature_show_ids),
                getString(R.string.feature_show_ids_summary),
                reportPkg, Keys.F_IDS, null));
        ui.addView(divider(false));
        ui.addView(featureRow(0, 0, Keys.NO_CHANNEL_SWITCH, getString(R.string.feature_no_channel_switch),
                getString(R.string.feature_no_channel_switch_summary),
                reportPkg, Keys.F_CHANNEL_SWITCH, null));
        root.addView(ui);
        gap(null);

        // Ghost mode
        LinearLayout ghost = block(getString(R.string.section_ghost));
        String[] g = statusOf(reportPkg, Keys.F_GHOST, reportPkg == null ? null
                : getString(R.string.ghost_status_fmt,
                        reports.getInt(reportPkg + ".blocked", 0), reports.getInt(reportPkg + ".readOnReply", 0)));
        ghost.addView(row(0, 0, getString(R.string.feature_ghost), null, g, null, null));
        ghost.addView(divider(false));
        ghost.addView(switchRow(0, 0, Keys.GHOST_READ, getString(R.string.feature_hide_read),
                getString(R.string.feature_hide_read_summary), null));
        ghost.addView(divider(false));
        ghost.addView(switchRow(0, 0, Keys.GHOST_READ_SECRET, getString(R.string.feature_hide_read_secret),
                getString(R.string.feature_hide_read_secret_summary), null));
        ghost.addView(divider(false));
        ghost.addView(switchRow(0, 0, Keys.GHOST_TYPING, getString(R.string.feature_hide_typing),
                getString(R.string.feature_hide_typing_summary), null));
        ghost.addView(divider(false));
        ghost.addView(switchRow(0, 0, Keys.GHOST_ONLINE, getString(R.string.feature_stay_offline),
                getString(R.string.feature_stay_offline_summary), null));
        ghost.addView(divider(false));
        ghost.addView(switchRow(0, 0, Keys.GHOST_STORIES, getString(R.string.feature_hide_story_views), null, null));
        root.addView(ghost);
        gap(null);

        // Actions
        LinearLayout actions = block(null);
        actions.addView(row(0, 0, getString(R.string.action_refresh_status), null, null, null, v -> requestStatus()));
        if (!telegrams.isEmpty()) {
            String pkg = telegrams.get(0);
            actions.addView(divider(false));
            actions.addView(row(0, 0, getString(R.string.action_open_telegram), null, null, null, v -> {
                Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                if (launch != null) startActivity(launch);
            }));
        }
        root.addView(actions);
        gap(getString(R.string.note_switches));
    }

    /** Blue profile-style header with the app icon, like a Telegram profile page. */
    private void header() {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.setBackgroundColor(c.header);
        h.setPadding(px(20), px(20), px(20), px(22));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(px(64), px(64));
        ilp.setMargins(0, 0, px(16), 0);
        h.addView(icon, ilp);
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(getString(R.string.app_name), 22, c.headerText, true);
        names.addView(t);
        names.addView(text(getString(R.string.str_version) + " " + ownVersionName(), 14, c.headerSub, false));
        h.addView(names);
        root.addView(h);
    }

    private View telegramRow(String pkg) {
        String installed = "?";
        long installedCode = 0;
        android.graphics.drawable.Drawable icon = null;
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(pkg, 0);
            installed = pi.versionName;
            installedCode = pi.getLongVersionCode();
            icon = pi.applicationInfo.loadIcon(getPackageManager());
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        String name = pkg.endsWith(".web") ? getString(R.string.telegram_web) : pkg.endsWith(".beta") ? getString(R.string.telegram_beta) : getString(R.string.telegram_name);
        HookedTarget t = runningTarget(pkg);
        boolean has = reports.getBoolean(pkg + ".has", false);
        long reported = reports.getLong(pkg + ".reported", 0);
        long reportCode = reports.getLong(pkg + ".telegram.code", 0);

        int color;
        String detail;
        if (service == null) {
            color = c.sub;
            detail = getString(R.string.status_cant_tell);
        } else if (t == null) {
            color = c.sub;
            detail = getString(R.string.status_not_running)
                    + (has ? " · last report " + ago(reported) : " · " + getString(R.string.status_open_once));
        } else if (t.getState() == HookedTarget.State.STALE || t.getLoadedVersionCode() != ownVersionCode()) {
            color = c.orange;
            detail = getString(R.string.status_older_build);
        } else {
            color = c.green;
            detail = getString(R.string.status_running_build)
                    + (has ? " · report " + ago(reported) : " · " + getString(R.string.status_waiting_report));
        }
        if (has && reportCode != 0 && reportCode != installedCode) {
            color = c.orange;
            detail += "\n" + getString(R.string.report_from_version, reports.getString(pkg + ".telegram.version", "?"));
        }
        View row = row(R.drawable.ic_open, 0xFF2AABEE, name + " " + installed, null, new String[]{Integer.toString(color), detail}, null, null);
        if (icon != null) {
            FrameLayout box = row.findViewWithTag("icon");
            box.removeAllViews();
            box.setBackground(null);
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            box.addView(iv, new FrameLayout.LayoutParams(px(32), px(32), Gravity.CENTER));
        }
        return row;
    }

    /** A feature with a switch and a coloured line saying whether it works on this Telegram. */
    private View featureRow(int icon, int iconColor, String key, String title, String summary,
                            String pkg, String feature, String counter) {
        return switchRow(icon, iconColor, key, title, summary, statusOf(pkg, feature, counter));
    }

    private View switchRow(int icon, int iconColor, String key, String title, String summary, String[] status) {
        Switch sw = new Switch(this);
        sw.setChecked(remote == null || remote.getBoolean(key, true));
        sw.setEnabled(remote != null);
        int[][] states = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new ColorStateList(states, new int[]{c.accent, dark ? 0xFFB0BEC5 : 0xFFFFFFFF}));
        sw.setTrackTintList(new ColorStateList(states, new int[]{(c.accent & 0x00FFFFFF) | 0x80000000,
                dark ? 0x55FFFFFF : 0x40000000}));
        sw.setOnCheckedChangeListener((b, checked) -> {
            if (remote != null) remote.edit().putBoolean(key, checked).apply();
        });
        return row(icon, iconColor, title, summary, status, sw, v -> { if (sw.isEnabled()) sw.toggle(); });
    }

    /** {color, text} for a feature's status line, or null when there's nothing to say. */
    private String[] statusOf(String pkg, String feature, String counter) {
        if (pkg == null) return new String[]{Integer.toString(c.sub), getString(R.string.status_no_report)};
        String state = reports.getString(pkg + ".f." + feature + ".state", "");
        int ok = reports.getInt(pkg + ".f." + feature + ".ok", 0);
        int total = reports.getInt(pkg + ".f." + feature + ".total", 0);
        String version = reports.getString(pkg + ".telegram.version", "?");
        String problems = reports.getString(pkg + ".f." + feature + ".problems", "");
        if ("not started".equals(problems)) problems = getString(R.string.status_not_started);
        switch (state) {
            case "WORKING":
                return new String[]{Integer.toString(c.green),
                        getString(R.string.status_working_on, version) + (counter == null ? "" : " · " + counter)};
            case "PARTIAL":
                return new String[]{Integer.toString(c.orange),
                        getString(R.string.status_partly_on, version, ok, total) + (problems.isEmpty() ? "" : "\n" + problems)};
            default:
                return new String[]{Integer.toString(c.red),
                        getString(R.string.status_not_on, version) + (problems.isEmpty() ? "" : "\n" + problems)};
        }
    }

    /**
     * One Telegram-style list row: coloured rounded-square icon, title, optional summary, optional
     * coloured status line ({color, text}), optional widget on the right.
     */
    private View row(int icon, int iconColor, String title, String summary, String[] status, View end,
                     View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(px(56));
        row.setPadding(px(18), px(10), px(18), px(10));

        if (icon != 0) {
            FrameLayout box = new FrameLayout(this);
            box.setTag("icon");
            GradientDrawable sq = new GradientDrawable();
            sq.setColor(iconColor);
            sq.setCornerRadius(px(9));
            box.setBackground(sq);
            ImageView iv = new ImageView(this);
            iv.setImageResource(icon);
            box.addView(iv, new FrameLayout.LayoutParams(px(20), px(20), Gravity.CENTER));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(px(32), px(32));
            blp.setMargins(0, 0, px(20), 0);
            blp.gravity = Gravity.TOP;
            blp.topMargin = px(2);
            row.addView(box, blp);
        }

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(title, 16, c.title, false);
        t.setTag("title");
        texts.addView(t);
        if (summary != null) {
            TextView s = text(summary, 13, c.sub, false);
            s.setPadding(0, px(2), 0, 0);
            texts.addView(s);
        }
        if (status != null) {
            TextView s = text(status[1], 13, Integer.parseInt(status[0]), false);
            s.setPadding(0, px(3), 0, 0);
            texts.addView(s);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (end != null) {
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            elp.setMargins(px(12), 0, 0, 0);
            row.addView(end, elp);
        }
        if (click != null) {
            row.setOnClickListener(click);
            android.util.TypedValue tv = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
            row.setForeground(getDrawable(tv.resourceId));
        }
        return row;
    }

    /** A white (or night) block with an optional blue section title, like Telegram's settings groups. */
    private LinearLayout block(String title) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setBackgroundColor(c.block);
        if (title != null) {
            TextView t = text(title, 15, c.section, true);
            t.setPadding(px(18), px(14), px(18), px(2));
            b.addView(t);
        }
        return b;
    }

    /** The grey space between blocks, with an optional footnote, as in Telegram. */
    private void gap(String note) {
        if (note == null) {
            View v = new View(this);
            root.addView(v, new LinearLayout.LayoutParams(1, px(12)));
            return;
        }
        TextView t = text(note, 13, c.sub, false);
        t.setPadding(px(18), px(10), px(18), px(16));
        root.addView(t);
    }

    /** A hairline; {@code inset} lines up with text that follows an icon. */
    private View divider(boolean inset) {
        View v = new View(this);
        v.setBackgroundColor(c.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(1) / 2));
        lp.setMargins(px(inset ? 70 : 18), 0, 0, 0);
        v.setLayoutParams(lp);
        return v;
    }

    /** Really deletes every kept message, through Telegram, after asking. */
    private void confirmDeleteKept() {
        if (remote == null) return;
        int n = 0;
        for (String pkg : installedTelegrams()) n = Math.max(n, reports.getInt(pkg + ".keptTotal", 0));
        String what = n > 0 ? getString(R.string.confirm_delete_what, n) : getString(R.string.every_kept_message);
        new android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.confirm_delete_title))
                .setMessage(getString(R.string.confirm_delete_msg, what))
                .setPositiveButton(getString(R.string.btn_delete), (d, w) -> {
                    remote.edit().putLong(Keys.DELETE_KEPT_AT, System.currentTimeMillis()).apply();
                    main.postDelayed(this::requestStatus, 2000);
                })
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show();
    }

    /** A count line for a feature: "3 blocked · 2 read on reply this session" style. */
    private String count(String pkg, String key) {
        if (pkg == null) return null;
        int n = reports.getInt(pkg + "." + key, 0);
        return getString(R.string.ads_count, n);
    }

    private CharSequence ago(long when) {
        if (when == 0) return getString(R.string.ago_earlier);
        if (System.currentTimeMillis() - when < 60_000) return getString(R.string.ago_just_now);
        return DateUtils.getRelativeTimeSpanString(when, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
    }

    private TextView text(String s, int sp, int color, boolean medium) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private int px(float dps) {
        return Math.round(dps * dp);
    }
}
