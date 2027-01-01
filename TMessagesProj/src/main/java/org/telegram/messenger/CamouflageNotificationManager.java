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
import java.util.List;
import java.util.Set;

public class CamouflageNotificationManager {

    public static final int METHOD_PIGGYBACK = 1;
    public static final int METHOD_CHANNEL_REPLAY = 2;
    public static final int METHOD_GROUP_REPLAY = 3;
    public static final int METHOD_UNREAD_MUTED_FALLBACK = 4;

    public static final int CAMOUFLAGE_NOTIF_ID = 740001;
    private static final long BURST_THROTTLE_MS = 4000L;
    private static final int MAX_TEXT_LENGTH = 160;
    private static final int MAX_INBOX_LINES = 4;

    private static final Object BURST_LOCK = new Object();
    private static boolean burstScheduled = false;
    private static Runnable pendingBurstRunnable = null;
    private static int pendingBurstAccount = -1;

    private static class ReplayCandidate {
        long dialogId;
        int messageId;
        int date;
        String title;
        String text;
        List<String> recentLines;
        TLGen_Chat chat;
        int chatType;
        int method;
    }

    public static void cancelCamouflageNotification(Context context) {
        try {
            synchronized (BURST_LOCK) {
                if (pendingBurstRunnable != null && pendingBurstAccount >= 0) {
                    MessagesStorage.getInstance(pendingBurstAccount).getStorageQueue().cancelRunnable(pendingBurstRunnable);
                }
                pendingBurstRunnable = null;
                pendingBurstAccount = -1;
                burstScheduled = false;
            }
            Context ctx = context != null ? context : ApplicationLoader.applicationContext;
            if (ctx != null) {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.cancel(CAMOUFLAGE_NOTIF_ID);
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
        long now = System.currentTimeMillis();
        long lastTs = StealthPrefs.getLastCamouflageTimestamp();
        long elapsed = now - lastTs;

        if (lastTs > 0 && elapsed >= 0 && elapsed < BURST_THROTTLE_MS) {
            synchronized (BURST_LOCK) {
                if (burstScheduled) {
                    return;
                }
                burstScheduled = true;
                pendingBurstAccount = currentAccount;
                pendingBurstRunnable = () -> {
                    synchronized (BURST_LOCK) {
                        burstScheduled = false;
                        pendingBurstRunnable = null;
                        pendingBurstAccount = -1;
                    }
                    try {
                        handleSecretChatIncomingInternal(currentAccount);
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                };
                storageQueue.postRunnable(pendingBurstRunnable, BURST_THROTTLE_MS - elapsed);
            }
            return;
        }

        storageQueue.postRunnable(() -> {
            try {
                handleSecretChatIncomingInternal(currentAccount);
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

        // Method 1: Real Notification Piggyback (only if a non-camouflage active notification exists and wasn't already piggybacked this session)
        if (tryPiggybackActiveNotification(context, nm, now)) {
            StealthPrefs.recordCamouflageEvent(METHOD_PIGGYBACK, now, null);
            return;
        }

        Set<Long> explicitSourceIds = StealthPrefs.getCamouflageSourceDialogIds();
        Set<String> replayedIds = StealthPrefs.getReplayedMessageIds();
        String lastMessageKey = StealthPrefs.getLastCamouflageMessageKey();
        int lastMethod = StealthPrefs.getLastCamouflageMethod();

        ReplayCandidate candidate = selectNextCandidate(currentAccount, explicitSourceIds, replayedIds, lastMessageKey, lastMethod);

        // If all replayable messages were exhausted, reset replayed_message_ids and retry from newest
        if (candidate == null && !replayedIds.isEmpty()) {
            StealthPrefs.clearReplayedMessageIds();
            replayedIds = Collections.emptySet();
            candidate = selectNextCandidate(currentAccount, explicitSourceIds, replayedIds, lastMessageKey, lastMethod);
        }

        // Zero-leak guarantee: if no real muted source exists, silent drop
        if (candidate == null) {
            return;
        }

        showCamouflageNotification(context, nm, currentAccount, candidate, now);
    }

    private static ReplayCandidate selectNextCandidate(
            int currentAccount,
            Set<Long> explicitSourceIds,
            Set<String> replayedIds,
            String lastMessageKey,
            int lastMethod
    ) {
        ReplayCandidate candidate;
        if (lastMethod == METHOD_CHANNEL_REPLAY) {
            candidate = findReplayCandidate(currentAccount, false, true, explicitSourceIds, replayedIds, lastMessageKey, METHOD_GROUP_REPLAY);
            if (candidate == null) {
                candidate = findReplayCandidate(currentAccount, true, true, explicitSourceIds, replayedIds, lastMessageKey, METHOD_CHANNEL_REPLAY);
            }
        } else {
            candidate = findReplayCandidate(currentAccount, true, true, explicitSourceIds, replayedIds, lastMessageKey, METHOD_CHANNEL_REPLAY);
            if (candidate == null) {
                candidate = findReplayCandidate(currentAccount, false, true, explicitSourceIds, replayedIds, lastMessageKey, METHOD_GROUP_REPLAY);
            }
        }

        if (candidate == null) {
            candidate = findFallbackMutedCandidate(currentAccount, replayedIds, lastMessageKey);
        }
        return candidate;
    }

    private static boolean tryPiggybackActiveNotification(Context context, NotificationManager nm, long now) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return false;
        }
        try {
            StatusBarNotification[] active = nm.getActiveNotifications();
            if (active == null || active.length == 0) {
                return false;
            }
            String pkg = context.getPackageName();
            StatusBarNotification target = null;
            for (StatusBarNotification sbn : active) {
                if (sbn == null || !TextUtils.equals(pkg, sbn.getPackageName())) {
                    continue;
                }
                if (sbn.getId() == CAMOUFLAGE_NOTIF_ID) {
                    continue;
                }
                Notification n = sbn.getNotification();
                if (n == null) {
                    continue;
                }
                if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0 || (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) {
                    continue;
                }
                if ((n.flags & Notification.FLAG_GROUP_SUMMARY) == 0) {
                    target = sbn;
                    break;
                }
                if (target == null) {
                    target = sbn;
                }
            }
            if (target == null) {
                return false;
            }
            String sbnKey = target.getId() + ":" + target.getPostTime();
            if (StealthPrefs.getCamouflageSessionCount() > 0 && TextUtils.equals(sbnKey, StealthPrefs.getLastPiggybackedSbnKey())) {
                // Avoid repeating the exact same active notification during a burst; rotate to Method 2/3/4
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    Notification.Builder recovered = Notification.Builder.recoverBuilder(context, target.getNotification());
                    recovered.setOnlyAlertOnce(true);
                    recovered.setWhen(now);
                    nm.notify(target.getTag(), target.getId(), recovered.build());
                } catch (Throwable ignore) {
                }
            }
            StealthPrefs.setLastPiggybackedSbnKey(sbnKey);
            return true;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static ReplayCandidate findReplayCandidate(
            int currentAccount,
            boolean wantChannel,
            boolean requirePublic,
            Set<Long> explicitSourceIds,
            Set<String> replayedIds,
            String lastMessageKey,
            int method
    ) {
        MessagesController mc = MessagesController.getInstance(currentAccount);
        ArrayList<TLGen_Dialog> dialogs = new ArrayList<>(mc.getAllDialogs());
        Collections.sort(dialogs, Comparator.comparingInt((TLGen_Dialog d) -> d.last_message_date).reversed());

        if (explicitSourceIds != null && !explicitSourceIds.isEmpty()) {
            for (TLGen_Dialog dialog : dialogs) {
                if (dialog == null || !explicitSourceIds.contains(dialog.id)) {
                    continue;
                }
                ReplayCandidate c = inspectDialogForCandidate(currentAccount, mc, dialog, wantChannel, false, replayedIds, lastMessageKey, method);
                if (c != null) {
                    return c;
                }
            }
        }

        for (TLGen_Dialog dialog : dialogs) {
            if (dialog == null) {
                continue;
            }
            ReplayCandidate c = inspectDialogForCandidate(currentAccount, mc, dialog, wantChannel, requirePublic, replayedIds, lastMessageKey, method);
            if (c != null) {
                return c;
            }
        }
        return null;
    }

    private static ReplayCandidate findFallbackMutedCandidate(
            int currentAccount,
            Set<String> replayedIds,
            String lastMessageKey
    ) {
        MessagesController mc = MessagesController.getInstance(currentAccount);
        ArrayList<TLGen_Dialog> dialogs = new ArrayList<>(mc.getAllDialogs());
        Collections.sort(dialogs, (a, b) -> {
            int unreadCmp = Integer.compare(b.unread_count > 0 ? 1 : 0, a.unread_count > 0 ? 1 : 0);
            if (unreadCmp != 0) {
                return unreadCmp;
            }
            return Integer.compare(b.last_message_date, a.last_message_date);
        });

        for (TLGen_Dialog dialog : dialogs) {
            if (dialog == null || dialog.id >= 0 || DialogObject.isEncryptedDialog(dialog.id)) {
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
            ReplayCandidate c = queryLatestUnreplayedMessage(currentAccount, mc, dialog.id, chat, isChannel, replayedIds, lastMessageKey, METHOD_UNREAD_MUTED_FALLBACK, false);
            if (c != null) {
                return c;
            }
        }

        for (TLGen_Dialog dialog : dialogs) {
            if (dialog == null || dialog.id >= 0 || DialogObject.isEncryptedDialog(dialog.id)) {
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
            ReplayCandidate c = queryLatestUnreplayedMessage(currentAccount, mc, dialog.id, chat, isChannel, replayedIds, lastMessageKey, METHOD_UNREAD_MUTED_FALLBACK, true);
            if (c != null) {
                return c;
            }
        }
        return null;
    }

    private static ReplayCandidate inspectDialogForCandidate(
            int currentAccount,
            MessagesController mc,
            TLGen_Dialog dialog,
            boolean wantChannel,
            boolean requirePublic,
            Set<String> replayedIds,
            String lastMessageKey,
            int method
    ) {
        if (dialog.id >= 0 || DialogObject.isEncryptedDialog(dialog.id)) {
            return null;
        }
        TLGen_Chat chat = mc.getChat(-dialog.id);
        if (chat == null || chat.left || chat.kicked || TextUtils.isEmpty(chat.title)) {
            return null;
        }
        boolean isChannel = ChatObject.isChannelAndNotMegaGroup(chat);
        boolean isGroup = ChatObject.isMegagroup(chat) || !ChatObject.isChannel(chat);
        if (wantChannel && !isChannel) {
            return null;
        }
        if (!wantChannel && !isGroup) {
            return null;
        }
        if (!mc.isDialogMuted(dialog.id, 0)) {
            return null;
        }
        if (requirePublic && TextUtils.isEmpty(ChatObject.getPublicUsername(chat))) {
            return null;
        }
        return queryLatestUnreplayedMessage(currentAccount, mc, dialog.id, chat, isChannel, replayedIds, lastMessageKey, method, false);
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
                    if (TextUtils.equals(msgKey, lastMessageKey)) {
                        continue;
                    }
                    if (!allowAlreadyReplayed && replayedIds.contains(msgKey)) {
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

    private static void showCamouflageNotification(
            Context context,
            NotificationManager nm,
            int currentAccount,
            ReplayCandidate candidate,
            long now
    ) {
        int sessionCount = StealthPrefs.getCamouflageSessionCount();
        boolean isBurstUpdate = sessionCount > 0;

        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean isScreenOn = pm != null && pm.isInteractive();
        boolean silent = isBurstUpdate || isScreenOn;

        // PendingIntent MUST point to the real replay channel/group, NEVER to Secret Chat
        Intent intent = new Intent(context, LaunchActivity.class);
        intent.setAction("com.tmessages.openchat" + Math.abs(candidate.dialogId));
        intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
        intent.putExtra("chatId", -candidate.dialogId);
        intent.putExtra("currentAccount", currentAccount);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        int requestCode = (int) (Math.abs(candidate.dialogId) & 0x7FFFFFFF);
        PendingIntent contentIntent = PendingIntent.getActivity(context, requestCode, intent, flags);

        String channelId = NotificationsController.getInstance(currentAccount).getNativeNotificationChannelId(candidate.chatType, silent);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, channelId != null ? channelId : NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                .setContentTitle(candidate.title)
                .setContentText(candidate.text)
                .setSmallIcon(R.drawable.notification)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setWhen(candidate.date > 0 ? ((long) candidate.date) * 1000L : now)
                .setColor(0xff11acfa)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE);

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

        if (isBurstUpdate) {
            builder.setOnlyAlertOnce(true);
            builder.setSilent(true);
            builder.setPriority(NotificationCompat.PRIORITY_LOW);
        } else if (isScreenOn) {
            builder.setSilent(true);
            builder.setPriority(NotificationCompat.PRIORITY_LOW);
        } else {
            builder.setOnlyAlertOnce(false);
            builder.setPriority(NotificationCompat.PRIORITY_DEFAULT);
        }

        Bitmap largeIcon = loadChatLargeIcon(currentAccount, candidate.chat);
        if (largeIcon != null) {
            builder.setLargeIcon(largeIcon);
        }

        nm.notify(CAMOUFLAGE_NOTIF_ID, builder.build());

        StealthPrefs.recordCamouflageEvent(candidate.method, now, candidate.dialogId + ":" + candidate.messageId);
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
