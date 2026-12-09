package io.github.bardelyne.telegramtweaks;

/** Names shared by the settings app and the code running inside Telegram. */
final class Keys {

    private Keys() {}

    /** LSPosed remote-preferences group the app writes and Telegram reads. */
    static final String PREFS = "settings";

    // switches (all default to on)
    static final String ANTI_DELETE = "anti_delete";
    static final String GHOST_READ = "ghost_read";
    static final String GHOST_READ_SECRET = "ghost_read_secret";
    static final String GHOST_TYPING = "ghost_typing";
    static final String GHOST_ONLINE = "ghost_online";
    static final String GHOST_STORIES = "ghost_stories";
    static final String EDIT_HISTORY = "edit_history";
    static final String SECONDS = "show_seconds";
    static final String HIDE_ADS = "hide_ads";
    static final String UNLOCK = "unlock_protected";
    static final String TIMED_MEDIA = "keep_timed_media";
    static final String SCREENSHOTS = "allow_screenshots";
    static final String SAVE_STORIES = "save_stories";
    static final String SHOW_IDS = "show_ids";
    static final String NO_CHANNEL_SWITCH = "no_channel_switch";

    /** Not a switch: a timestamp the app sets to ask Telegram to delete every kept message. */
    static final String DELETE_KEPT_AT = "delete_kept_at";

    // features that report a status (one or more hooks each)
    static final String F_ANTI_DELETE = "anti_delete";
    static final String F_GHOST = "ghost";
    static final String F_EDIT_HISTORY = "edit_history";
    static final String F_SECONDS = "show_seconds";
    static final String F_ADS = "hide_ads";
    static final String F_UNLOCK = "unlock_protected";
    static final String F_TIMED_MEDIA = "keep_timed_media";
    static final String F_SCREENSHOTS = "allow_screenshots";
    static final String F_SAVE_STORIES = "save_stories";
    static final String F_IDS = "show_ids";
    static final String F_CHANNEL_SWITCH = "no_channel_switch";
    static final String[] FEATURES = {F_ANTI_DELETE, F_EDIT_HISTORY, F_SECONDS, F_ADS, F_UNLOCK, F_TIMED_MEDIA,
            F_SCREENSHOTS, F_SAVE_STORIES, F_IDS, F_CHANNEL_SWITCH, F_GHOST};

    // status request / reply
    static final String ACTION_STATUS_REQUEST = "io.github.bardelyne.telegramtweaks.STATUS_REQUEST";
    static final String ACTION_STATUS_REPLY = "io.github.bardelyne.telegramtweaks.STATUS_REPLY";
    static final String EXTRA_REPLY = "reply";
    static final String EXTRA_STATUS = "status";

    static final String[] TELEGRAM_PACKAGES = {
            "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.messenger.beta",
    };
}
