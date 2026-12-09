# Telegram Tweaks

An LSPosed module for the official Telegram app that keeps deleted and edited messages, hides what you're doing from others, unlocks protected content and removes ads.

## Features

**Messages**

- **Anti-delete:** messages other people delete stay in the chat, marked with a red bin, in normal and secret chats. Whole chats stay too: private and secret chats the other person deletes, and groups and channels that are deleted or remove you, with everything you'd already loaded. If a message is deleted while Telegram is closed, its notification stays too. Turning anti-delete off only hides kept messages; turn it back on and they return. *Delete kept messages* removes them for good.
- **Edit history:** every version of an edited message is saved. Tap the blue clock next to the message to see each version with its time. Long-press a version to copy it.
- **Seconds in message time:** message times show seconds, like 1:14:07 PM.
- **Hide ads:** no sponsored messages in channels or with videos, and no sponsored chats in search.

**Protected content**

- **Unlock protected chats:** copy and save in channels, groups and private chats that turned saving off. Forwarding from them may still be blocked by Telegram's server.
- **Keep view-once and timed media:** photos, videos and voice messages set to self-destruct open like normal ones and stay.
- **Allow screenshots:** screenshots and screen recording work everywhere in Telegram, including secret chats. Nobody is told.
- **Save stories:** *Save to gallery* in the ⋮ menu of anyone's story, including protected ones.

**Interface**

- **Show IDs:** the user, group or channel ID in every profile's ⋮ menu. Tap it to copy.
- **No accidental channel switch:** pulling up at the end of a channel no longer jumps to the next unread one.

**Ghost mode**

- **Hide read receipts:** others don't see that you've read their messages, or listened to their voice and video messages. When you send a message in a chat, that chat is marked read.
- **Hide read receipts in secret chats:** the same for secret chats. Nothing self-destructs on your phone, while their copies still follow the timer. When you send a message, the chat is marked read and their timers start. Tap the orange hourglass next to a message to mark it seen and start its timer on their phone (earlier messages too).
- **Hide typing:** no "typing…", "recording…" or "choosing a sticker…".
- **Stay offline:** you don't appear online. Sending a message may still show you briefly.
- **Hide story views:** watch stories without appearing in the viewer list.

Every feature has its own switch in the Telegram Tweaks app. Switches take effect right away, with no Telegram restart.

## Requirements

- Android 10 or newer, arm64
- LSPosed with API 101 or newer (tested on LSPosed 2.2.2, API 102)
- Official Telegram from Google Play or telegram.org (`org.telegram.messenger`, `org.telegram.messenger.web` or `org.telegram.messenger.beta`). Tested on Telegram 13.4.6.

## Setup

1. Install the APK and enable **Telegram Tweaks** in LSPosed. Telegram is already in its scope.
2. Force-stop Telegram and open it again.
3. Open Telegram Tweaks. The Status section shows whether the module is active, and each feature says whether it's working on your Telegram version.

## After a Telegram update

Telegram renames its internal code with every release. Telegram Tweaks finds what it needs again by itself each time Telegram updates. Check the Status section after an update: a feature that couldn't find what it needs says so, and the rest keep working.

## Privacy

Everything stays on your phone. Kept messages, edit history and secret chat timers are stored inside Telegram's own private storage and are removed if you uninstall Telegram. The module has no internet permission and sends nothing anywhere.

## Download

Install from LSPosed Manager's Repository tab, or get the APK from [the module's releases](https://github.com/Xposed-Modules-Repo/io.github.bardelyne.telegramtweaks/releases).

## Building

Requirements: JDK 17 or newer and the Android SDK (compileSdk 37).

```
./gradlew assembleRelease
```

The APK is written to `app/build/outputs/apk/release/`. Without a `signing/keystore.properties` file, release builds are signed with your debug key. Such an APK can't update the official release; uninstall the official one first.

## How it works

Telegram's code is obfuscated and renamed with every release, so the module doesn't hard-code names. On first launch after an install or update it uses [DexKit](https://github.com/LuckyPray/DexKit) to find the methods it needs by their shape, and caches the results for that Telegram build. Telegram's own network objects (`TL_*` classes) keep their names and constructor IDs, so ghost mode and hidden ads filter requests by constructor ID.

| File | What it does |
|---|---|
| `Entry.java` | Module entry point; sets everything up inside Telegram |
| `AntiDelete.java`, `KeptStore.java` | Keep deleted messages and their notifications |
| `EditHistory.java`, `EditStore.java`, `HistorySheet.java` | Save edited versions and show them |
| `Marks.java` | Red bin and blue clock on messages; seconds in message times |
| `SecretChats.java` | Anti-delete, no self-destruct and the timer button in secret chats |
| `KeptChats.java` | Keep groups and channels that are deleted or remove you |
| `Protected.java` | Unlock protected chats, timed media, screenshots, story saving data |
| `Tweaks.java` | Story save menu, channel switch, IDs in profiles |
| `Ghost.java` | Read receipts, typing, online status, story views, ads |
| `Lookup.java` | DexKit searches and their cache |
| `MainActivity.java`, `StatusBridge.java`, `Settings.java` | The settings app and its link to Telegram |

## License

Telegram Tweaks is free software, licensed under the [GNU General Public License v3.0](LICENSE).

It uses:

- [libxposed API and service](https://github.com/libxposed) (Apache License 2.0)
- [DexKit](https://github.com/LuckyPray/DexKit) (GNU LGPL v3.0)

Telegram Tweaks isn't affiliated with Telegram. The app icon is based on Telegram's logo.
