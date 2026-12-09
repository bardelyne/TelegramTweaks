package io.github.bardelyne.telegramtweaks;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ghost mode: stops the requests that tell other people what you are doing.
 *
 * <ul>
 *   <li>read receipts (private chats, groups, channels, secret chats, comment threads)</li>
 *   <li>"listened"/"watched" receipts for voice and video messages</li>
 *   <li>typing / recording / choosing-a-sticker indicators</li>
 *   <li>going "online" (going offline is still sent, so you drop off sooner)</li>
 *   <li>story views</li>
 * </ul>
 *
 * <p><b>Read on reply:</b> when you send something into a chat (a message, media, an album, a forward
 * or an inline-bot result), that chat is marked read for the other side too. Replying while their
 * messages still show as unread would look odd, and replying reveals you're there anyway.
 *
 * <p>Every request Telegram sends passes through {@code ConnectionsManager.sendRequest} or
 * {@code sendRequestSync}, which keep their names in release builds. Requests are recognised by their
 * MTProto constructor ID, so it doesn't matter which Java class or package Telegram puts them in.
 * Messages still show as read on <i>your</i> screen; only the server is not told.
 */
final class Ghost {

    // blocked
    private static final int MESSAGES_READ_HISTORY = 0x0e306d3a;
    private static final int CHANNELS_READ_HISTORY = 0xcc104937;
    private static final int MESSAGES_READ_ENCRYPTED_HISTORY = 0x7f4b690a;
    private static final int MESSAGES_READ_DISCUSSION = 0xf731a9f4;
    private static final int MESSAGES_READ_MESSAGE_CONTENTS = 0x36a73f77;
    private static final int CHANNELS_READ_MESSAGE_CONTENTS = 0xeab5dc38;
    private static final int MESSAGES_SET_TYPING = 0x58943ee2;
    private static final int MESSAGES_SET_ENCRYPTED_TYPING = 0x791451ed;
    private static final int ACCOUNT_UPDATE_STATUS = 0x6628562c;
    private static final int STORIES_READ_STORIES = 0xa556dac8;
    private static final int STORIES_INCREMENT_VIEWS = 0xb2028afb;
    // sending into a chat
    private static final int MESSAGES_SEND_MESSAGE = 0xfef48f62;
    private static final int MESSAGES_SEND_MEDIA = 0x0330e77f;
    private static final int MESSAGES_SEND_MULTI_MEDIA = 0x1bf89d74;
    private static final int MESSAGES_FORWARD_MESSAGES = 0x13704a7c;
    private static final int MESSAGES_SEND_INLINE_BOT_RESULT = 0xc0cf7646;
    // sending into a secret chat (text, and media); not service messages, which Telegram sends on its own
    private static final int MESSAGES_SEND_ENCRYPTED = 0x44fa7a15;
    private static final int MESSAGES_SEND_ENCRYPTED_FILE = 0x5559481d;
    // peers
    // Ads: sponsored messages in channels (and under videos), the newer feed variant, and sponsored
    // chats in search results. Not asking for them means Telegram has none to show.
    private static final int MESSAGES_GET_SPONSORED_MESSAGES = 0x3d6ce850;
    private static final int FEED_GET_SPONSORED_MESSAGES = -2018568492;
    private static final int CONTACTS_GET_SPONSORED_PEERS = -1228356717;
    // "X took a screenshot" in private chats with timed media; Telegram 13 doesn't send it, but older
    // code paths still could.
    private static final int MESSAGES_SEND_SCREENSHOT_NOTIFICATION = -1589618665;

    private static final int INPUT_PEER_CHANNEL = 0x27bcbbfc;
    private static final int INPUT_CHANNEL = 0xf35aec28;

    /** What to do with a request class, decided once per class. */
    private enum Rule { ALLOW, READ, READ_SECRET, TYPING, STORIES, ONLINE, SEND, SEND_SECRET, FORWARD, ADS, SCREENSHOT }

    private final Env env;
    private final Map<Class<?>, Rule> rules = new ConcurrentHashMap<>();
    /** Read receipts we create ourselves; these must get through. */
    private final Set<Object> ours = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    private Method send;               // sendRequest(TLObject, RequestDelegate)
    private Object noReply;            // a RequestDelegate that ignores the answer
    private Class<?> readHistory, channelsReadHistory, inputChannel, readEncryptedHistory;

    /** The running instance, for {@link SecretChats}' timer button. */
    static volatile Ghost instance;

    Ghost(Env env) {
        this.env = env;
        instance = this;
    }

    void install() {
        Class<?> cm;
        try {
            cm = Class.forName("org.telegram.tgnet.ConnectionsManager", false, env.classLoader);
        } catch (ClassNotFoundException e) {
            env.w("ghost: ConnectionsManager not found");
            env.status.hook(Keys.F_GHOST, "ConnectionsManager not found");
            env.status.hook(Keys.F_ADS, "ConnectionsManager not found");
            return;
        }
        int hooked = 0;
        for (Method m : cm.getDeclaredMethods()) {
            if (!isEntryPoint(m)) continue;
            try {
                env.module.hook(m).intercept(chain -> {
                    Object request = chain.getArg(0);
                    if (request == null || ours.remove(request)) return chain.proceed();
                    Rule rule = rules.computeIfAbsent(request.getClass(), Ghost::ruleFor);
                    switch (rule) {
                        case READ:
                            return decide(chain, request, Keys.GHOST_READ);
                        case READ_SECRET:
                            return decide(chain, request, Keys.GHOST_READ_SECRET);
                        case TYPING:
                            return decide(chain, request, Keys.GHOST_TYPING);
                        case STORIES:
                            return decide(chain, request, Keys.GHOST_STORIES);
                        case SCREENSHOT:
                            if (!env.settings.on(Keys.SCREENSHOTS)) return chain.proceed();
                            note("blocked", request);
                            return 0;
                        case ADS:
                            if (!env.settings.on(Keys.HIDE_ADS)) return chain.proceed();
                            env.status.adsBlocked.incrementAndGet();
                            note("blocked", request);
                            return 0;
                        case ONLINE:
                            if (isOffline(request)) break; // going offline is always fine
                            return decide(chain, request, Keys.GHOST_ONLINE);
                        case SEND_SECRET: {
                            Object token = chain.proceed();
                            if (env.settings.on(Keys.GHOST_READ_SECRET)) markSecretReadAfterSending(chain.getThisObject(), request);
                            return token;
                        }
                        case SEND:
                        case FORWARD: {
                            Object token = chain.proceed();
                            // Only needed while read receipts are hidden; otherwise Telegram sends them itself.
                            if (env.settings.on(Keys.GHOST_READ)) {
                                markReadAfterSending(chain.getThisObject(), request, rule == Rule.FORWARD ? "to_peer" : "peer");
                            }
                            return token;
                        }
                        default:
                            break;
                    }
                    return chain.proceed();
                });
                hooked++;
                env.status.hook(Keys.F_GHOST, null);
                env.status.hook(Keys.F_ADS, null);
            } catch (Throwable t) {
                env.e("ghost: could not hook " + m, t);
                env.status.hook(Keys.F_GHOST, m.getName() + ": " + t);
            }
        }
        if (hooked == 0) {
            env.status.hook(Keys.F_GHOST, "No sendRequest entry point found");
            env.status.hook(Keys.F_ADS, "No sendRequest entry point found");
        }
        boolean readOnReply = hooked > 0 && prepareReadOnReply(cm);
        // Part of hiding read receipts: replying in a chat marks it read, as if you had read it.
        env.status.hook(Keys.F_GHOST, readOnReply ? null : "Marking a chat read when you reply: could not prepare");
        env.i("ghost mode: " + (hooked > 0 ? "on" : "NOT active") + " (" + hooked + " entry points), read on reply: "
                + (readOnReply ? "on" : "off"));
    }

    /**
     * The two methods every request ends up in: the 9-argument {@code sendRequest} that the other
     * overloads delegate to, and {@code sendRequestSync}.
     */
    private static boolean isEntryPoint(Method m) {
        Class<?>[] p = m.getParameterTypes();
        if (p.length < 8 || m.getReturnType() != int.class) return false;
        if (!p[0].getName().equals("org.telegram.tgnet.TLObject")) return false;
        return m.getName().equals("sendRequest") || m.getName().equals("sendRequestSync");
    }

    private Object decide(io.github.libxposed.api.XposedInterface.Chain chain, Object request, String key) throws Throwable {
        if (env.settings.on(key)) {
            env.status.blocked.incrementAndGet();
            note("blocked", request);
            return 0; // a request token nobody will ever see answered
        }
        note("let through (" + key + " off)", request);
        return chain.proceed();
    }

    private final Map<String, Long> lastNote = new ConcurrentHashMap<>();

    /** Logs a decision, at most once every 10 s per request type and outcome. */
    private void note(String what, Object request) {
        String name = request.getClass().getSimpleName();
        String k = what + name;
        long now = System.currentTimeMillis();
        Long last = lastNote.get(k);
        if (last != null && now - last < 10_000) return;
        lastNote.put(k, now);
        env.i("ghost: " + what + " " + name);
    }

    private static Rule ruleFor(Class<?> cls) {
        switch (constructorOf(cls)) {
            case MESSAGES_READ_ENCRYPTED_HISTORY:
                return Rule.READ_SECRET;
            case MESSAGES_READ_HISTORY:
            case CHANNELS_READ_HISTORY:
            case MESSAGES_READ_DISCUSSION:
            case MESSAGES_READ_MESSAGE_CONTENTS:
            case CHANNELS_READ_MESSAGE_CONTENTS:
                return Rule.READ;
            case MESSAGES_SET_TYPING:
            case MESSAGES_SET_ENCRYPTED_TYPING:
                return Rule.TYPING;
            case STORIES_READ_STORIES:
            case STORIES_INCREMENT_VIEWS:
                return Rule.STORIES;
            case ACCOUNT_UPDATE_STATUS:
                return Rule.ONLINE;
            case MESSAGES_SEND_MESSAGE:
            case MESSAGES_SEND_MEDIA:
            case MESSAGES_SEND_MULTI_MEDIA:
            case MESSAGES_SEND_INLINE_BOT_RESULT:
                return Rule.SEND;
            case MESSAGES_SEND_ENCRYPTED:
            case MESSAGES_SEND_ENCRYPTED_FILE:
                return Rule.SEND_SECRET;
            case MESSAGES_FORWARD_MESSAGES:
                return Rule.FORWARD;
            case MESSAGES_GET_SPONSORED_MESSAGES:
            case FEED_GET_SPONSORED_MESSAGES:
            case CONTACTS_GET_SPONSORED_PEERS:
                return Rule.ADS;
            case MESSAGES_SEND_SCREENSHOT_NOTIFICATION:
                return Rule.SCREENSHOT;
            default:
                return Rule.ALLOW;
        }
    }

    private static int constructorOf(Class<?> cls) {
        try {
            return cls.getField("constructor").getInt(null);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean isOffline(Object updateStatus) {
        try {
            return updateStatus.getClass().getField("offline").getBoolean(updateStatus);
        } catch (Throwable t) {
            return false; // unknown shape: treat as "going online" and block it
        }
    }

    // ---- read on reply --------------------------------------------------------------------------

    private boolean prepareReadOnReply(Class<?> cm) {
        try {
            Class<?> tlObject = Class.forName("org.telegram.tgnet.TLObject", false, env.classLoader);
            Class<?> delegate = Class.forName("org.telegram.tgnet.RequestDelegate", false, env.classLoader);
            send = cm.getMethod("sendRequest", tlObject, delegate);
            noReply = Proxy.newProxyInstance(env.classLoader, new Class<?>[]{delegate}, (proxy, m, args) -> {
                if (m.getDeclaringClass() == Object.class) {
                    switch (m.getName()) {
                        case "equals": return proxy == args[0];
                        case "hashCode": return System.identityHashCode(proxy);
                        default: return "TelegramTweaks.noReply";
                    }
                }
                return null;
            });
            readHistory = tlClass("TL_messages_readHistory", MESSAGES_READ_HISTORY);
            channelsReadHistory = tlClass("TL_channels_readHistory", CHANNELS_READ_HISTORY);
            inputChannel = tlClass("TL_inputChannel", INPUT_CHANNEL);
            readEncryptedHistory = tlClass("TL_messages_readEncryptedHistory", MESSAGES_READ_ENCRYPTED_HISTORY);
            return true;
        } catch (Throwable t) {
            env.e("ghost: read on reply unavailable", t);
            return false;
        }
    }

    /** After you send into a chat, tell the server you've read it, the way Telegram normally would. */
    private void markReadAfterSending(Object connectionsManager, Object sendRequest, String peerField) {
        if (send == null) return;
        try {
            Class<?> rc = sendRequest.getClass();
            if (rc.getField("schedule_date").getInt(sendRequest) != 0) return; // scheduled, not sent now
            Object peer = rc.getField(peerField).get(sendRequest);
            if (peer == null) return;

            Class<?> pc = peer.getClass();
            Object read;
            if (constructorOf(pc) == INPUT_PEER_CHANNEL) {
                Object channel = inputChannel.getDeclaredConstructor().newInstance();
                inputChannel.getField("channel_id").setLong(channel, pc.getField("channel_id").getLong(peer));
                inputChannel.getField("access_hash").setLong(channel, pc.getField("access_hash").getLong(peer));
                read = channelsReadHistory.getDeclaredConstructor().newInstance();
                channelsReadHistory.getField("channel").set(read, channel);
            } else if (pc.getField("user_id").getLong(peer) != 0 || pc.getField("chat_id").getLong(peer) != 0) {
                read = readHistory.getDeclaredConstructor().newInstance();
                readHistory.getField("peer").set(read, peer);
            } else {
                return; // Saved Messages, or a peer we don't understand
            }
            read.getClass().getField("max_id").setInt(read, 0); // 0 = everything up to now

            ours.add(read);
            send.invoke(connectionsManager, read, noReply);
            env.status.readOnReply.incrementAndGet();
            env.i("ghost: marked chat read after sending (" + read.getClass().getSimpleName() + ")");
        } catch (Throwable t) {
            env.e("ghost: could not mark chat read after sending", t);
        }
    }

    /**
     * The same for secret chats. Here it matters more: the other person's self-destruct timer only starts
     * once their phone hears you've read their messages, so without this their copies never expire.
     */
    private void markSecretReadAfterSending(Object connectionsManager, Object sendRequest) {
        if (send == null || readEncryptedHistory == null) return;
        try {
            Object peer = sendRequest.getClass().getField("peer").get(sendRequest);
            if (peer == null) return;
            int now = (int) connectionsManager.getClass().getMethod("getCurrentTime").invoke(connectionsManager);
            Object read = readEncryptedHistory.getDeclaredConstructor().newInstance();
            readEncryptedHistory.getField("peer").set(read, peer);
            readEncryptedHistory.getField("max_date").setInt(read, now);
            SecretChats.markedRead(peer.getClass().getField("chat_id").getInt(peer), now);
            ours.add(read);
            send.invoke(connectionsManager, read, noReply);
            env.status.readOnReply.incrementAndGet();
            env.i("ghost: marked secret chat read after sending");
        } catch (Throwable t) {
            env.e("ghost: could not mark secret chat read after sending", t);
        }
    }

    /**
     * Marks a secret chat read up to {@code maxDate} on the other phone (getting past our own block).
     * Secret chats can only mark read "up to a date", never a single message.
     */
    boolean markSecretRead(Object connectionsManager, Object encryptedChat, int maxDate) {
        if (send == null || readEncryptedHistory == null) return false;
        try {
            Class<?> ec = encryptedChat.getClass();
            int chatId = ec.getField("id").getInt(encryptedChat);
            Class<?> inputClass = readEncryptedHistory.getField("peer").getType();
            Object peer = inputClass.getDeclaredConstructor().newInstance();
            inputClass.getField("chat_id").setInt(peer, chatId);
            inputClass.getField("access_hash").setLong(peer, ec.getField("access_hash").getLong(encryptedChat));
            Object read = readEncryptedHistory.getDeclaredConstructor().newInstance();
            readEncryptedHistory.getField("peer").set(read, peer);
            readEncryptedHistory.getField("max_date").setInt(read, maxDate);
            ours.add(read);
            send.invoke(connectionsManager, read, noReply);
            SecretChats.markedRead(chatId, maxDate);
            return true;
        } catch (Throwable t) {
            env.e("ghost: could not mark secret chat read", t);
            return false;
        }
    }

    private Class<?> tlClass(String simpleName, int constructorId) throws ClassNotFoundException {
        for (String pkg : new String[]{"org.telegram.tgnet.TLRPC$", "org.telegram.tgnet.tl.TL_messages$",
                "org.telegram.tgnet.tl.TL_channels$"}) {
            try {
                Class<?> c = Class.forName(pkg + simpleName, false, env.classLoader);
                if (constructorOf(c) == constructorId) return c;
            } catch (ClassNotFoundException ignored) {
            }
        }
        throw new ClassNotFoundException(simpleName + " #" + Integer.toHexString(constructorId));
    }
}
