package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class StealthPrefs {

    private static final String PREFS_NAME = "stealth_prefs";

    public static final String KEY_CAMOUFLAGE_SECRET_NOTIF = "camouflage_secret_notif";
    public static final String KEY_CAMOUFLAGE_SOURCE_DIALOG_IDS = "camouflage_source_dialog_ids";
    public static final String KEY_LAST_CAMOUFLAGE_TIMESTAMP = "last_camouflage_timestamp";
    public static final String KEY_LAST_CAMOUFLAGE_METHOD = "last_camouflage_method";
    public static final String KEY_LAST_CAMOUFLAGE_MESSAGE_KEY = "last_camouflage_message_key";
    public static final String KEY_REPLAYED_MESSAGE_IDS = "replayed_message_ids";
    public static final String KEY_CAMOUFLAGE_SESSION_COUNT = "camouflage_session_count";
    public static final String KEY_LAST_PIGGYBACKED_SBN_KEY = "last_piggybacked_sbn_key";

    private static final int MAX_REPLAYED_HISTORY = 100;

    private static SharedPreferences getPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isCamouflageSecretNotifEnabled() {
        try {
            return getPrefs().getBoolean(KEY_CAMOUFLAGE_SECRET_NOTIF, false);
        } catch (Throwable ignore) {
            return false;
        }
    }

    public static void setCamouflageSecretNotifEnabled(boolean enabled) {
        try {
            getPrefs().edit().putBoolean(KEY_CAMOUFLAGE_SECRET_NOTIF, enabled).apply();
        } catch (Throwable ignore) {
        }
    }

    public static Set<Long> getCamouflageSourceDialogIds() {
        Set<Long> result = new LinkedHashSet<>();
        try {
            String raw = getPrefs().getString(KEY_CAMOUFLAGE_SOURCE_DIALOG_IDS, "");
            if (!TextUtils.isEmpty(raw)) {
                String[] parts = raw.split(",");
                for (String part : parts) {
                    String trimmed = part.trim();
                    if (!TextUtils.isEmpty(trimmed)) {
                        try {
                            result.add(Long.parseLong(trimmed));
                        } catch (NumberFormatException ignore) {
                        }
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return result;
    }

    public static void setCamouflageSourceDialogIds(Set<Long> dialogIds) {
        try {
            if (dialogIds == null || dialogIds.isEmpty()) {
                getPrefs().edit().remove(KEY_CAMOUFLAGE_SOURCE_DIALOG_IDS).apply();
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (Long id : dialogIds) {
                if (id == null || id == 0) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(id);
            }
            getPrefs().edit().putString(KEY_CAMOUFLAGE_SOURCE_DIALOG_IDS, sb.toString()).apply();
        } catch (Throwable ignore) {
        }
    }

    public static void toggleCamouflageSourceDialogId(long dialogId) {
        Set<Long> ids = getCamouflageSourceDialogIds();
        if (ids.contains(dialogId)) {
            ids.remove(dialogId);
        } else {
            ids.add(dialogId);
        }
        setCamouflageSourceDialogIds(ids);
    }

    public static long getLastCamouflageTimestamp() {
        try {
            return getPrefs().getLong(KEY_LAST_CAMOUFLAGE_TIMESTAMP, 0L);
        } catch (Throwable ignore) {
            return 0L;
        }
    }

    public static int getLastCamouflageMethod() {
        try {
            return getPrefs().getInt(KEY_LAST_CAMOUFLAGE_METHOD, -1);
        } catch (Throwable ignore) {
            return -1;
        }
    }

    public static String getLastCamouflageMessageKey() {
        try {
            return getPrefs().getString(KEY_LAST_CAMOUFLAGE_MESSAGE_KEY, "");
        } catch (Throwable ignore) {
            return "";
        }
    }

    public static int getCamouflageSessionCount() {
        try {
            return getPrefs().getInt(KEY_CAMOUFLAGE_SESSION_COUNT, 0);
        } catch (Throwable ignore) {
            return 0;
        }
    }

    public static String getLastPiggybackedSbnKey() {
        try {
            return getPrefs().getString(KEY_LAST_PIGGYBACKED_SBN_KEY, "");
        } catch (Throwable ignore) {
            return "";
        }
    }

    public static void setLastPiggybackedSbnKey(String key) {
        try {
            getPrefs().edit().putString(KEY_LAST_PIGGYBACKED_SBN_KEY, key != null ? key : "").apply();
        } catch (Throwable ignore) {
        }
    }

    public static boolean isCamouflageSessionActive() {
        return getCamouflageSessionCount() > 0 || getLastCamouflageTimestamp() > 0L;
    }

    public static void resetCamouflageSession() {
        try {
            getPrefs().edit()
                    .putLong(KEY_LAST_CAMOUFLAGE_TIMESTAMP, 0L)
                    .putInt(KEY_CAMOUFLAGE_SESSION_COUNT, 0)
                    .putString(KEY_LAST_PIGGYBACKED_SBN_KEY, "")
                    .apply();
        } catch (Throwable ignore) {
        }
    }

    public static void clearReplayedMessageIds() {
        try {
            getPrefs().edit().remove(KEY_REPLAYED_MESSAGE_IDS).apply();
        } catch (Throwable ignore) {
        }
    }

    public static Set<String> getReplayedMessageIds() {
        Set<String> result = new LinkedHashSet<>();
        try {
            String raw = getPrefs().getString(KEY_REPLAYED_MESSAGE_IDS, "");
            if (!TextUtils.isEmpty(raw)) {
                String[] parts = raw.split(",");
                for (String part : parts) {
                    String trimmed = part.trim();
                    if (!TextUtils.isEmpty(trimmed)) {
                        result.add(trimmed);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return result;
    }

    public static void recordCamouflageEvent(int method, long timestamp, String messageKey) {
        try {
            SharedPreferences prefs = getPrefs();
            int nextCount = prefs.getInt(KEY_CAMOUFLAGE_SESSION_COUNT, 0) + 1;
            SharedPreferences.Editor editor = prefs.edit();
            editor.putInt(KEY_LAST_CAMOUFLAGE_METHOD, method);
            editor.putLong(KEY_LAST_CAMOUFLAGE_TIMESTAMP, timestamp);
            editor.putInt(KEY_CAMOUFLAGE_SESSION_COUNT, nextCount);
            if (!TextUtils.isEmpty(messageKey)) {
                editor.putString(KEY_LAST_CAMOUFLAGE_MESSAGE_KEY, messageKey);
                List<String> history = new ArrayList<>(getReplayedMessageIds());
                history.remove(messageKey);
                history.add(messageKey);
                while (history.size() > MAX_REPLAYED_HISTORY) {
                    history.remove(0);
                }
                editor.putString(KEY_REPLAYED_MESSAGE_IDS, TextUtils.join(",", history));
            }
            editor.apply();
        } catch (Throwable ignore) {
        }
    }
}
