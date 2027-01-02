package org.telegram.messenger;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.os.Build;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.TLGen_Chat;
import org.telegram.tlgen.TLGen_Dialog;
import org.telegram.tlgen.TLGen_User;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class CamouflageNotificationManager {

    public static final int METHOD_PIGGYBACK = 1;
    public static final int METHOD_CHANNEL_REPLAY = 2;
    public static final int METHOD_GROUP_REPLAY = 3;
    public static final int METHOD_UNREAD_MUTED_FALLBACK = 4;
    public static final int METHOD_TELEGRAM_PROMO = 5;

    public static final int CAMOUFLAGE_SUMMARY_ID = 740000;
    public static final int CAMOUFLAGE_NOTIF_ID = 740001;
    public static final int MAX_STACK_NOTIFICATIONS = 5;
    public static final int MIN_STACK_NOTIFICATIONS = 3;

    private static final String CAMOUFLAGE_GROUP_KEY = "tg_camouflage_stack";
    private static final int MAX_TEXT_LENGTH = 160;
    private static final int MAX_INBOX_LINES = 4;
    private static final long TELEGRAM_SERVICE_USER_ID = 777000L;

    private static final Object SESSION_LOCK = new Object();
    private static final List<ReplayCandidate> activeSessionCandidates = new ArrayList<>();
    private static int activeSessionAccount = -1;
    private static volatile boolean sessionActive = false;

    private static class ReplayCandidate {
        long dialogId;
        int messageId;
        int date;
        String title;
        String text;
        List<String> recentLines;
        TLGen_Chat chat;
        TLGen_User user;
        int chatType;
        int method;
        Bitmap cachedLargeIcon;
    }

    public static boolean isSessionActive() {
        return sessionActive || StealthPrefs.isCamouflageSessionActive();
    }

    public static void cancelCamouflageNotification(Context context) {
        try {
            synchronized (SESSION_LOCK) {
                activeSessionCandidates.clear();
                activeSessionAccount = -1;
                sessionActive = false;
            }
            Context ctx = context != null ? context : ApplicationLoader.applicationContext;
            if (ctx != null) {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.cancel(CAMOUFLAGE_SUMMARY_ID);
                    for (int i = 0; i < MAX_STACK_NOTIFICATIONS; i++) {
                        nm.cancel(CAMOUFLAGE_NOTIF_ID + i);
                    }
                }
            }
        } catch (Throwable ignore) {
        } finally {
            StealthPrefs.resetCamouflageSession();
        }
    }

    public static void onSecretChatMessageReceived(final int currentAccount) {
        if (!StealthPrefs.isCamouflageSecretNotifEnabled()) {
            return;
        }
        DispatchQueue2 storageQueue = MessagesStorage.getInstance(currentAccount).getStorageQueue();
        storageQueue.postRunnable(() -> {
            try {
                handleSecretChatIncomingInternal(currentAccount);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    public static void onActiveGroupOrChannelUpdated(final int currentAccount, final long dialogId) {
        if (!StealthPrefs.isCamouflageSecretNotifEnabled() || !isSessionActive()) {
            return;
        }
        if (dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)) {
            return;
        }
        DispatchQueue2 storageQueue = MessagesStorage.getInstance(currentAccount).getStorageQueue();
        storageQueue.postRunnable(() -> {
            try {
                handleActiveGroupOrChannelUpdatedInternal(currentAccount, dialogId);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void handleSecretChatIncomingInternal(int currentAccount) {
        if (!StealthPrefs.isCamouflageSecretNotifEnabled()) {
            return;
        }
        Context context = ApplicationLoader.applicationContext;
        if (context == null) {
            return;
        }
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }

        long now = System.currentTimeMillis();
        boolean hadActiveSession = isSessionActive();

        List<ReplayCandidate> currentStack;
        int currentStackAccount;
        synchronized (SESSION_LOCK) {
            currentStack = new ArrayList<>(activeSessionCandidates);
            currentStackAccount = activeSessionAccount;
        }

        // Subsequent bubbles in the same session: keep stack fresh silently (battery-efficient)
        if (hadActiveSession && !currentStack.isEmpty() && currentStackAccount == currentAccount) {
            if (currentStack.size() < MAX_STACK_NOTIFICATIONS) {
                Set<Long> usedDialogs = new HashSet<>();
                for (ReplayCandidate c : currentStack) {
                    usedDialogs.add(c.dialogId);
                }
                List<ReplayCandidate> extra = collectStackCandidates(currentAccount, 1, usedDialogs);
                if (!extra.isEmpty()) {
                    currentStack.add(0, extra.get(0));
                    synchronized (SESSION_LOCK) {
                        activeSessionCandidates.clear();
                        activeSessionCandidates.addAll(currentStack);
                        activeSessionAccount = currentAccount;
                        sessionActive = true;
                    }
                }
            }
            postCamouflageStack(context, nm, currentAccount, currentStack, now, true);
            return;
        }

        // First bubble in session (or process restarted): build a 3-5 notification stack
        List<ReplayCandidate> stack = collectStackCandidates(currentAccount, MAX_STACK_NOTIFICATIONS, null);

        // If all replayable messages were exhausted, reset history and retry
        if (stack.isEmpty() && !StealthPrefs.getReplayedMessageIds().isEmpty()) {
            StealthPrefs.clearReplayedMessageIds();
            stack = collectStackCandidates(currentAccount, MAX_STACK_NOTIFICATIONS, null);
        }

        // Zero-leak guarantee: if no real safe source exists, silent drop
        if (stack.isEmpty()) {
            return;
        }

        synchronized (SESSION_LOCK) {
            activeSessionCandidates.clear();
            activeSessionCandidates.addAll(stack);
            activeSessionAccount = currentAccount;
            sessionActive = true;
        }
        postCamouflageStack(context, nm, currentAccount, stack, now, hadActiveSession);
    }

    private static void handleActiveGroupOrChannelUpdatedInternal(int currentAccount, long dialogId) {
        if (!StealthPrefs.isCamouflageSecretNotifEnabled() || !isSessionActive()) {
            return;
        }
        Context context = ApplicationLoader.applicationContext;
        if (context == null) {
            return;
        }
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        // Respect user swipe-dismissal: only update if our camouflage stack is still visible
        if (!hasActiveCamouflageNotification(context, nm)) {
            return;
        }

        MessagesController mc = MessagesController.getInstance(currentAccount);
        ReplayCandidate refreshed = inspectSafeDialogById(currentAccount, mc, dialogId);
        if (refreshed == null) {
            return;
        }

        List<ReplayCandidate> updatedStack;
        synchronized (SESSION_LOCK) {
            if (activeSessionAccount != -1 && activeSessionAccount != currentAccount) {
                return;
            }
            int existingIdx = -1;
            for (int i = 0; i < activeSessionCandidates.size(); i++) {
                if (activeSessionCandidates.get(i).dialogId == dialogId) {
                    existingIdx = i;
                    break;
                }
            }
            if (existingIdx >= 0) {
                ReplayCandidate old = activeSessionCandidates.remove(existingIdx);
                refreshed.cachedLargeIcon = old.cachedLargeIcon;
            } else if (activeSessionCandidates.size() >= MAX_STACK_NOTIFICATIONS) {
                activeSessionCandidates.remove(activeSessionCandidates.size() - 1);
            }
            activeSessionCandidates.add(0, refreshed);
            activeSessionAccount = currentAccount;
            sessionActive = true;
            updatedStack = new ArrayList<>(activeSessionCandidates);
        }

        postCamouflageStack(context, nm, currentAccount, updatedStack, System.currentTimeMillis(), true);
    }

    private static boolean hasActiveCamouflageNotification(Context context, NotificationManager nm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            StatusBarNotification[] active = nm.getActiveNotifications();
            if (active == null || active.length == 0) {
                return false;
            }
            String pkg = context.getPackageName();
            for (StatusBarNotification sbn : active) {
                if (sbn == null || !TextUtils.equals(pkg, sbn.getPackageName())) {
                    continue;
                }
                int id = sbn.getId();
                if (id == CAMOUFLAGE_SUMMARY_ID || (id >= CAMOUFLAGE_NOTIF_ID && id < CAMOUFLAGE_NOTIF_ID + MAX_STACK_NOTIFICATIONS)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignore) {
            return true;
        }
    }

    private static List<ReplayCandidate> collectStackCandidates(int currentAccount, int targetCount, Set<Long> excludeDialogs) {
        List<ReplayCandidate> result = new ArrayList<>();
        Set<Long> usedDialogs = new HashSet<>();
        if (excludeDialogs != null) {
            usedDialogs.addAll(excludeDialogs);
        }

        MessagesController mc = MessagesController.getInstance(currentAccount);
        ArrayList<TLGen_Dialog> dialogs = new ArrayList<>(mc.getAllDialogs());
        Collections.sort(dialogs, Comparator.comparingInt((TLGen_Dialog d) -> d.last_message_date).reversed());

        Set<Long> explicitSourceIds = StealthPrefs.getCamouflageSourceDialogIds();
        Set<String> replayedIds = StealthPrefs.getReplayedMessageIds();
        String lastMessageKey = StealthPrefs.getLastCamouflageMessageKey();

        // Pass 1: Explicit user-selected camouflage sources
        if (explicitSourceIds != null && !explicitSourceIds.isEmpty()) {
            for (TLGen_Dialog dialog : dialogs) {
                if (result.size() >= targetCount) break;
                if (dialog == null || usedDialogs.contains(dialog.id) || !explicitSourceIds.contains(dialog.id)) {
                    continue;
                }
                ReplayCandidate c = inspectDialogAnySafe(currentAccount, mc, dialog, false, false, replayedIds, lastMessageKey);
                if (c != null) {
                    usedDialogs.add(dialog.id);
                    result.add(c);
                }
            }
        }

        // Pass 2: Interleave muted public channels, muted groups, and Telegram/promo bots for realistic variety
        List<ReplayCandidate> channelPool = new ArrayList<>();
        List<ReplayCandidate> groupPool = new ArrayList<>();
        List<ReplayCandidate> promoPool = new ArrayList<>();

        for (TLGen_Dialog dialog : dialogs) {
            if (dialog == null || usedDialogs.contains(dialog.id) || DialogObject.isEncryptedDialog(dialog.id)) {
                continue;
            }
            if (dialog.id > 0) {
                TLGen_User user = mc.getUser(dialog.id);
                if (isSafePromoOrTelegramUser(mc, dialog.id, user)) {
                    ReplayCandidate c = queryLatestUserMessage(currentAccount, dialog.id, user, replayedIds, lastMessageKey, false);
                    if (c != null) {
                        promoPool.add(c);
                    }
                }
                continue;
            }
            TLGen_Chat chat = mc.getChat(-dialog.id);
            if (chat == null || chat.left || chat.kicked || TextUtils.isEmpty(chat.title)) {
                continue;
            }
            if (!mc.isDialogMuted(dialog.id, 0)) {
                continue;
            }
            boolean isChannel = ChatObject.isChannelAndNotMegaGroup(chat);
            boolean isPublic = !TextUtils.isEmpty(ChatObject.getPublicUsername(chat));
            if (isChannel && isPublic) {
                ReplayCandidate c = queryLatestUnreplayedMessage(currentAccount, mc, dialog.id, chat, true, replayedIds, lastMessageKey, METHOD_CHANNEL_REPLAY, false);
                if (c != null) {
                    channelPool.add(c);
                }
            } else if (!isChannel && isPublic) {
                ReplayCandidate c = queryLatestUnreplayedMessage(currentAccount, mc, dialog.id, chat, false, replayedIds, lastMessageKey, METHOD_GROUP_REPLAY, false);
                if (c != null) {
                    groupPool.add(c);
                }
            }
        }

        int idxCh = 0, idxGr = 0, idxPr = 0;
        while (result.size() < targetCount && (idxCh < channelPool.size() || idxGr < groupPool.size() || idxPr < promoPool.size())) {
            if (idxCh < channelPool.size() && result.size() < targetCount) {
                ReplayCandidate c = channelPool.get(idxCh++);
                if (usedDialogs.add(c.dialogId)) result.add(c);
            }
            if (idxGr < groupPool.size() && result.size() < targetCount) {
                ReplayCandidate c = groupPool.get(idxGr++);
                if (usedDialogs.add(c.dialogId)) result.add(c);
            }
            if (idxPr < promoPool.size() && result.size() < targetCount) {
                ReplayCandidate c = promoPool.get(idxPr++);
                if (usedDialogs.add(c.dialogId)) result.add(c);
            }
        }

        // Pass 3: Fallback to any muted group/channel (allowing already-replayed if needed to reach 3-5 stack)
        if (result.size() < targetCount) {
            for (int pass = 0; pass < 2 && result.size() < targetCount; pass++) {
                boolean allowAlreadyReplayed = (pass == 1);
                for (TLGen_Dialog dialog : dialogs) {
                    if (result.size() >= targetCount) break;
                    if (dialog == null || usedDialogs.contains(dialog.id) || DialogObject.isEncryptedDialog(dialog.id)) {
                        continue;
                    }
                    if (dialog.id > 0) {
                        TLGen_User user = mc.getUser(dialog.id);
                        if (isSafePromoOrTelegramUser(mc, dialog.id, user)) {
                            ReplayCandidate c = queryLatestUserMessage(currentAccount, dialog.id, user, replayedIds, lastMessageKey, allowAlreadyReplayed);
                            if (c != null) {
                                usedDialogs.add(dialog.id);
                                result.add(c);
                            }
                        }
                        continue;
                    }
                    TLGen_Chat chat = mc.getChat(-dialog.id);
                    if (chat == null || chat.left || chat.kicked || TextUtils.isEmpty(chat.title)) {
                        continue;
                    }
                    if (!mc.isDialogMuted(dialog.id, 0)) {
                        continue;
                    }
                    boolean isChannel = ChatObject.isChannelAndNotMegaGroup(chat);
                    ReplayCandidate c = queryLatestUnreplayedMessage(currentAccount, mc, dialog.id, chat, isChannel, replayedIds, lastMessageKey, METHOD_UNREAD_MUTED_FALLBACK, allowAlreadyReplayed);
                    if (c != null) {
                        usedDialogs.add(dialog.id);
                        result.add(c);
                    }
                }
            }
        }

        return result;
    }

    private static boolean isSafePromoOrTelegramUser(MessagesController mc, long dialogId, TLGen_User user) {
        if (dialogId == TELEGRAM_SERVICE_USER_ID) {
            return true;
        }
        return user != null && user.bot && mc.isDialogMuted(dialogId, 0);
    }

    private static ReplayCandidate inspectSafeDialogById(int currentAccount, MessagesController mc, long dialogId) {
        if (dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)) {
            return null;
        }
        Set<String> replayedIds = Collections.emptySet();
        if (dialogId > 0) {
            TLGen_User user = mc.getUser(dialogId);
            if (!isSafePromoOrTelegramUser(mc, dialogId, user)) {
                return null;
            }
            return queryLatestUserMessage(currentAccount, dialogId, user, replayedIds, "", true);
        }
        TLGen_Chat chat = mc.getChat(-dialogId);
        if (chat == null || chat.left || chat.kicked || TextUtils.isEmpty(chat.title)) {
            return null;
        }
        boolean isChannel = ChatObject.isChannelAndNotMegaGroup(chat);
        int method = isChannel ? METHOD_CHANNEL_REPLAY : METHOD_GROUP_REPLAY;
        return queryLatestUnreplayedMessage(currentAccount, mc, dialogId, chat, isChannel, replayedIds, "", method, true);
    }

    private static ReplayCandidate inspectDialogAnySafe(
            int currentAccount,
            MessagesController mc,
            TLGen_Dialog dialog,
            boolean requireMuted,
            boolean requirePublic,
            Set<String> replayedIds,
            String lastMessageKey
    ) {
        if (dialog.id == 0 || DialogObject.isEncryptedDialog(dialog.id)) {
            return null;
        }
        if (dialog.id > 0) {
            TLGen_User user = mc.getUser(dialog.id);
            if (!isSafePromoOrTelegramUser(mc, dialog.id, user)) {
                return null;
            }
            return queryLatestUserMessage(currentAccount, dialog.id, user, replayedIds, lastMessageKey, false);
        }
        TLGen_Chat chat = mc.getChat(-dialog.id);
        if (chat == null || chat.left || chat.kicked || TextUtils.isEmpty(chat.title)) {
            return null;
        }
        if (requireMuted && !mc.isDialogMuted(dialog.id, 0)) {
            return null;
        }
        if (requirePublic && TextUtils.isEmpty(ChatObject.getPublicUsername(chat))) {
            return null;
        }
        boolean isChannel = ChatObject.isChannelAndNotMegaGroup(chat);
        int method = isChannel ? METHOD_CHANNEL_REPLAY : METHOD_GROUP_REPLAY;
        return queryLatestUnreplayedMessage(currentAccount, mc, dialog.id, chat, isChannel, replayedIds, lastMessageKey, method, false);
    }

    private static ReplayCandidate queryLatestUserMessage(
            int currentAccount,
            long dialogId,
            TLGen_User user,
            Set<String> replayedIds,
            String lastMessageKey,
            boolean allowAlreadyReplayed
    ) {
        SQLiteDatabase db = MessagesStorage.getInstance(currentAccount).getDatabase();
        if (db == null) {
            return null;
        }
        SQLiteCursor cursor = null;
        try {
            cursor = db.queryFinalized("SELECT mid, data FROM messages_v2 WHERE uid = ? AND out = 0 ORDER BY mid DESC LIMIT 10", dialogId);
            while (cursor.next()) {
                int mid = cursor.intValue(0);
                NativeByteBuffer data = cursor.byteBufferValue(1);
                if (data == null) {
                    continue;
                }
                TLRPC.Message message = null;
                try {
                    message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                    if (message != null) {
                        message.readAttachPath(data, UserConfig.getInstance(currentAccount).clientUserId);
                    }
                } finally {
                    data.reuse();
                }
                if (message == null || message instanceof TLRPC.TL_messageService) {
                    continue;
                }
                String text = extractRealMessageText(message);
                if (TextUtils.isEmpty(text)) {
                    continue;
                }
                String msgKey = dialogId + ":" + mid;
                if (!allowAlreadyReplayed && (TextUtils.equals(msgKey, lastMessageKey) || replayedIds.contains(msgKey))) {
                    continue;
                }
                String title = user != null ? UserObject.getUserName(user) : "Telegram";
                if (TextUtils.isEmpty(title)) {
                    title = "Telegram";
                }
                ReplayCandidate c = new ReplayCandidate();
                c.dialogId = dialogId;
                c.messageId = mid;
                c.date = message.date;
                c.title = title;
                c.text = text;
                c.user = user;
                c.chatType = NotificationsController.TYPE_PRIVATE;
                c.method = METHOD_TELEGRAM_PROMO;
                return c;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
        return null;
    }

    private static ReplayCandidate queryLatestUnreplayedMessage(
            int currentAccount,
            MessagesController mc,
            long dialogId,
            TLGen_Chat chat,
            boolean isChannel,
            Set<String> replayedIds,
            String lastMessageKey,
            int method,
            boolean allowAlreadyReplayed
    ) {
        SQLiteDatabase db = MessagesStorage.getInstance(currentAccount).getDatabase();
        if (db == null) {
            return null;
        }
        SQLiteCursor cursor = null;
        try {
            cursor = db.queryFinalized("SELECT mid, data FROM messages_v2 WHERE uid = ? AND out = 0 ORDER BY mid DESC LIMIT 20", dialogId);
            ReplayCandidate selected = null;
            List<String> recentLines = new ArrayList<>();

            while (cursor.next()) {
                int mid = cursor.intValue(0);
                NativeByteBuffer data = cursor.byteBufferValue(1);
                if (data == null) {
                    continue;
                }
                TLRPC.Message message = null;
                try {
                    message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                    if (message != null) {
                        message.readAttachPath(data, UserConfig.getInstance(currentAccount).clientUserId);
                    }
                } finally {
                    data.reuse();
                }
                if (message == null || message instanceof TLRPC.TL_messageService) {
                    continue;
                }

                String text = extractRealMessageText(message);
                if (TextUtils.isEmpty(text)) {
                    continue;
                }

                String senderName = !isChannel ? resolveSenderName(mc, message) : null;
                if (!isChannel && recentLines.size() < MAX_INBOX_LINES) {
                    String line = (!TextUtils.isEmpty(senderName) && !TextUtils.equals(senderName, chat.title))
                            ? (senderName + ": " + text)
                            : text;
                    recentLines.add(line);
                }

                if (selected == null) {
                    String msgKey = dialogId + ":" + mid;
                    if (!allowAlreadyReplayed && (TextUtils.equals(msgKey, lastMessageKey) || replayedIds.contains(msgKey))) {
                        continue;
                    }

                    String title = chat.title;
                    if (!isChannel && !TextUtils.isEmpty(senderName) && !TextUtils.equals(senderName, chat.title)) {
                        title = chat.title + " (" + senderName + ")";
                    }

                    selected = new ReplayCandidate();
                    selected.dialogId = dialogId;
                    selected.messageId = mid;
                    selected.date = message.date;
                    selected.title = title;
                    selected.text = text;
                    selected.chat = chat;
                    selected.chatType = isChannel ? NotificationsController.TYPE_CHANNEL : NotificationsController.TYPE_GROUP;
                    selected.method = method;
                }
                if (selected != null && (isChannel || recentLines.size() >= MAX_INBOX_LINES)) {
                    break;
                }
            }
            if (selected != null && !isChannel && recentLines.size() > 1) {
                Collections.reverse(recentLines);
                selected.recentLines = recentLines;
                selected.title = chat.title;
            }
            return selected;
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
        return null;
    }

    private static String resolveSenderName(MessagesController mc, TLRPC.Message message) {
        long fromId = MessageObject.getFromChatId(message);
        if (fromId > 0) {
            TLGen_User user = mc.getUser(fromId);
            if (user != null) {
                return UserObject.getUserName(user);
            }
        } else if (fromId < 0) {
            TLGen_Chat fromChat = mc.getChat(-fromId);
            if (fromChat != null && !TextUtils.isEmpty(fromChat.title)) {
                return fromChat.title;
            }
        }
        return null;
    }

    private static String extractRealMessageText(TLRPC.Message message) {
        if (!TextUtils.isEmpty(message.message)) {
            String trimmed = message.message.trim();
            if (trimmed.length() > MAX_TEXT_LENGTH) {
                return trimmed.substring(0, MAX_TEXT_LENGTH - 1) + "…";
            }
            return trimmed;
        }
        if (message.media instanceof TLRPC.TL_messageMediaPhoto) {
            return LocaleController.getString(R.string.AttachPhoto);
        } else if (message.media instanceof TLRPC.TL_messageMediaDocument) {
            TLRPC.Document doc = message.media.document;
            if (doc != null) {
                if (MessageObject.isStickerDocument(doc) || MessageObject.isAnimatedStickerDocument(doc, true)) {
                    return LocaleController.getString(R.string.AttachSticker);
                } else if (MessageObject.isVideoDocument(doc)) {
                    return LocaleController.getString(R.string.AttachVideo);
                } else if (MessageObject.isVoiceDocument(doc)) {
                    return LocaleController.getString(R.string.AttachAudio);
                } else if (MessageObject.isRoundVideoDocument(doc)) {
                    return LocaleController.getString(R.string.AttachRound);
                } else if (MessageObject.isMusicDocument(doc)) {
                    return LocaleController.getString(R.string.AttachMusic);
                } else if (MessageObject.isGifDocument(doc)) {
                    return LocaleController.getString(R.string.AttachGif);
                }
            }
            return LocaleController.getString(R.string.AttachDocument);
        } else if (message.media instanceof TLRPC.TL_messageMediaGeo || message.media instanceof TLRPC.TL_messageMediaVenue) {
            return LocaleController.getString(R.string.AttachLocation);
        } else if (message.media instanceof TLRPC.TL_messageMediaGeoLive) {
            return LocaleController.getString(R.string.AttachLiveLocation);
        } else if (message.media instanceof TLRPC.TL_messageMediaContact) {
            return LocaleController.getString(R.string.AttachContact);
        } else if (message.media instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.TL_messageMediaPoll poll = (TLRPC.TL_messageMediaPoll) message.media;
            if (poll.poll != null && poll.poll.question != null && !TextUtils.isEmpty(poll.poll.question.text)) {
                return poll.poll.question.text;
            }
            return LocaleController.getString(R.string.Poll);
        } else if (message.media instanceof TLRPC.TL_messageMediaGame) {
            TLRPC.TL_messageMediaGame game = (TLRPC.TL_messageMediaGame) message.media;
            if (game.game != null && !TextUtils.isEmpty(game.game.title)) {
                return game.game.title;
            }
        }
        return null;
    }

    private static void postCamouflageStack(
            Context context,
            NotificationManager nm,
            int currentAccount,
            List<ReplayCandidate> stack,
            long now,
            boolean isSilentUpdate
    ) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean isScreenOn = pm != null && pm.isInteractive();
        boolean silent = isSilentUpdate || isScreenOn;
        String groupKey = CAMOUFLAGE_GROUP_KEY + "_" + currentAccount;

        int count = Math.min(stack.size(), MAX_STACK_NOTIFICATIONS);
        for (int i = 0; i < count; i++) {
            ReplayCandidate candidate = stack.get(i);
            long slotTime = now - (i * 1000L);
            PendingIntent contentIntent = buildSafeContentIntent(context, currentAccount, candidate.dialogId);
            String channelId = NotificationsController.getInstance(currentAccount).getNativeNotificationChannelId(candidate.chatType, true);

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, channelId != null ? channelId : NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                    .setContentTitle(candidate.title)
                    .setContentText(candidate.text)
                    .setSmallIcon(R.drawable.notification)
                    .setContentIntent(contentIntent)
                    .setAutoCancel(true)
                    .setShowWhen(true)
                    .setWhen(slotTime)
                    .setSortKey(String.valueOf(Long.MAX_VALUE - slotTime))
                    .setColor(0xff11acfa)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setGroup(groupKey)
                    .setGroupSummary(false)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .setLocalOnly(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW);

            if (candidate.method == METHOD_GROUP_REPLAY && candidate.recentLines != null && candidate.recentLines.size() > 1) {
                NotificationCompat.InboxStyle inboxStyle = new NotificationCompat.InboxStyle()
                        .setBigContentTitle(candidate.title);
                for (String line : candidate.recentLines) {
                    inboxStyle.addLine(line);
                }
                builder.setStyle(inboxStyle);
            } else {
                builder.setStyle(new NotificationCompat.BigTextStyle().bigText(candidate.text));
            }

            if (candidate.cachedLargeIcon == null) {
                candidate.cachedLargeIcon = loadCandidateLargeIcon(currentAccount, candidate);
            }
            if (candidate.cachedLargeIcon != null) {
                builder.setLargeIcon(candidate.cachedLargeIcon);
            }

            nm.notify(CAMOUFLAGE_NOTIF_ID + i, builder.build());
        }

        // Cancel any leftover slots if stack shrunk
        for (int i = count; i < MAX_STACK_NOTIFICATIONS; i++) {
            nm.cancel(CAMOUFLAGE_NOTIF_ID + i);
        }

        // Post group summary so Samsung One UI stacks all 3-5 notifications cleanly
        ReplayCandidate primary = stack.get(0);
        String summaryChannelId = NotificationsController.getInstance(currentAccount).getNativeNotificationChannelId(primary.chatType, silent);
        PendingIntent summaryIntent = buildSafeContentIntent(context, currentAccount, primary.dialogId);

        NotificationCompat.InboxStyle summaryStyle = new NotificationCompat.InboxStyle()
                .setBigContentTitle("Telegram");
        for (int i = 0; i < count; i++) {
            ReplayCandidate c = stack.get(i);
            summaryStyle.addLine(c.title + ": " + c.text);
        }

        NotificationCompat.Builder summaryBuilder = new NotificationCompat.Builder(context, summaryChannelId != null ? summaryChannelId : NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                .setContentTitle("Telegram")
                .setContentText(primary.title + ": " + primary.text)
                .setSmallIcon(R.drawable.notification)
                .setContentIntent(summaryIntent)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setWhen(now)
                .setColor(0xff11acfa)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setGroup(groupKey)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
                .setStyle(summaryStyle)
                .setLocalOnly(true)
                .setNumber(count);

        if (silent) {
            summaryBuilder.setOnlyAlertOnce(true);
            summaryBuilder.setSilent(true);
            summaryBuilder.setPriority(NotificationCompat.PRIORITY_LOW);
        } else {
            summaryBuilder.setOnlyAlertOnce(false);
            summaryBuilder.setPriority(NotificationCompat.PRIORITY_DEFAULT);
        }

        nm.notify(CAMOUFLAGE_SUMMARY_ID, summaryBuilder.build());

        StealthPrefs.recordCamouflageEvent(primary.method, now, primary.dialogId + ":" + primary.messageId);
    }

    private static PendingIntent buildSafeContentIntent(Context context, int currentAccount, long dialogId) {
        // PendingIntent MUST point to the real replay channel/group/bot, NEVER to Secret Chat
        Intent intent = new Intent(context, LaunchActivity.class);
        intent.setAction("com.tmessages.openchat" + Math.abs(dialogId));
        intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
        if (dialogId > 0) {
            intent.putExtra("userId", dialogId);
        } else {
            intent.putExtra("chatId", -dialogId);
        }
        intent.putExtra("currentAccount", currentAccount);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        int requestCode = (int) (Math.abs(dialogId) & 0x7FFFFFFF);
        return PendingIntent.getActivity(context, requestCode, intent, flags);
    }

    private static Bitmap loadCandidateLargeIcon(int currentAccount, ReplayCandidate candidate) {
        if (candidate.chat != null) {
            return loadChatLargeIcon(currentAccount, candidate.chat);
        }
        if (candidate.user != null) {
            return loadUserLargeIcon(currentAccount, candidate.user);
        }
        return null;
    }

    private static Bitmap loadUserLargeIcon(int currentAccount, TLGen_User user) {
        if (user == null) {
            return null;
        }
        try {
            if (user.photo != null && user.photo.photo_small != null && user.photo.photo_small.volume_id != 0 && user.photo.photo_small.local_id != 0) {
                BitmapDrawable mem = ImageLoader.getInstance().getImageFromMemory(user.photo.photo_small, null, "50_50");
                if (mem != null && mem.getBitmap() != null) {
                    return createCircularBitmap(mem.getBitmap());
                }
                File file = FileLoader.getInstance(currentAccount).getPathToAttach(user.photo.photo_small, true);
                if (file != null && file.exists()) {
                    Bitmap decoded = BitmapFactory.decodeFile(file.getAbsolutePath());
                    if (decoded != null) {
                        return createCircularBitmap(decoded);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        try {
            int size = AndroidUtilities.dp(48);
            if (size <= 0) {
                size = 128;
            }
            Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            AvatarDrawable avatarDrawable = new AvatarDrawable(user);
            avatarDrawable.setBounds(0, 0, size, size);
            avatarDrawable.draw(canvas);
            return createCircularBitmap(bitmap);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Bitmap loadChatLargeIcon(int currentAccount, TLGen_Chat chat) {
        if (chat == null) {
            return null;
        }
        try {
            if (chat.photo != null && chat.photo.photo_small != null && chat.photo.photo_small.volume_id != 0 && chat.photo.photo_small.local_id != 0) {
                BitmapDrawable mem = ImageLoader.getInstance().getImageFromMemory(chat.photo.photo_small, null, "50_50");
                if (mem != null && mem.getBitmap() != null) {
                    return createCircularBitmap(mem.getBitmap());
                }
                File file = FileLoader.getInstance(currentAccount).getPathToAttach(chat.photo.photo_small, true);
                if (file != null && file.exists()) {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = 1;
                    Bitmap decoded = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
                    if (decoded != null) {
                        return createCircularBitmap(decoded);
                    }
                }
            }
        } catch (Throwable ignore) {
        }

        try {
            int size = AndroidUtilities.dp(48);
            if (size <= 0) {
                size = 128;
            }
            Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            AvatarDrawable avatarDrawable = new AvatarDrawable(chat);
            avatarDrawable.setBounds(0, 0, size, size);
            avatarDrawable.draw(canvas);
            return createCircularBitmap(bitmap);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Bitmap createCircularBitmap(Bitmap source) {
        if (source == null) {
            return null;
        }
        int size = Math.min(source.getWidth(), source.getHeight());
        if (size <= 0) {
            return source;
        }
        Bitmap output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Rect rect = new Rect(0, 0, size, size);
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
        canvas.drawBitmap(source, rect, rect, paint);
        return output;
    }
}
