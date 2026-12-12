package dev.ak.toolbox.charge;

import dev.ak.toolbox.R;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import android.service.notification.StatusBarNotification;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

final class ChargeNotifications {
    private static final String CHANNEL = "wired_charging_mode";
    private static final int NOTIFICATION = 28;
    // Returned through the module's ordered broadcast. An undelivered broadcast has result 0.
    static final int DELIVERED = 1;
    private static final int NOTIFICATIONS_BLOCKED = 2;
    static final int DELIVERY_FAILED = 3;
    private static final int RECENT_DISCONNECTION_LIMIT = 8;
    private static final Deque<String> recentlyDisconnected = new ArrayDeque<>();
    static final String SESSION_EXTRA = "session";
    private static final String ACTION_PREFIX = "dev.ak.toolbox.charge.MODE_";
    static final String CHOOSE_SLOW = ACTION_PREFIX + "SLOW";
    static final String CHOOSE_STOCK = ACTION_PREFIX + "STOCK";
    static final String CHOOSE_FAST = ACTION_PREFIX + "FAST";
    private static long revision;

    private ChargeNotifications() {}

    static long revision() {
        return revision;
    }

    static boolean matches(Context context, String session) {
        return ModuleControl.validSession(session)
                && session.equals(currentSession(context));
    }

    static String currentSession(Context context) {
        return preferences(context).getString("session", "");
    }

    static ChargeMode selectedMode(Context context, String session) {
        if (!matches(context, session) || wasDisconnected(context, session)) {
            return null;
        }
        SharedPreferences store = preferences(context);
        ChargeMode mode = ChargeMode.fromKey(store.getString("mode", null));
        if (mode != null) {
            return mode;
        }
        return store.getBoolean("fast", false) ? ChargeMode.FAST : ChargeMode.SLOW;
    }

    static boolean supportsStock(Context context, String session) {
        return matches(context, session) && !wasDisconnected(context, session)
                && preferences(context).getBoolean("supports_stock", false);
    }

    static boolean hasModeSequence(Context context, String session) {
        return matches(context, session) && preferences(context).getLong("mode_sequence", 0) > 0;
    }

    static void refreshNotification(Context context) {
        String session = currentSession(context);
        ChargeMode mode = selectedMode(context, session);
        if (mode != null) {
            post(context, session, mode, supportsStock(context, session), null);
        }
    }

    static void addSelectionListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences(context).registerOnSharedPreferenceChangeListener(listener);
    }

    static void removeSelectionListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences(context).unregisterOnSharedPreferenceChangeListener(listener);
    }

    static int connected(Context context, String session, boolean supportsStock, ChargeMode mode,
                         String source, long sequence) {
        if (!ModuleControl.validSession(session) || wasDisconnected(context, session)) {
            return DELIVERED;
        }
        if (mode != null && sequence > 0) {
            SharedPreferences store = preferences(context);
            if (matches(context, session) && (sequence <= store.getLong("mode_sequence", 0)
                    || ("auto".equals(source) && store.getBoolean("manual_selection", false)))) {
                return restoreMissing(context, session);
            }
            return update(context, session, mode, supportsStock, sequence, "manual".equals(source));
        }
        if (matches(context, session)) {
            if (supportsStock && !supportsStock(context, session)) {
                return update(context, session, selectedMode(context, session), true, 0, false);
            }
            return restoreMissing(context, session);
        }
        return update(context, session, ChargeMode.SLOW, supportsStock, 0, false);
    }

    static int restoreMissing(Context context, String session) {
        ChargeMode mode = selectedMode(context, session);
        if (mode == null) {
            return DELIVERED;
        }
        try {
            Notification active = findActiveCard(context, session, mode);
            if (active != null && active.extras.getBoolean(Notification.EXTRA_SHOW_WHEN)) {
                return DELIVERED;
            }
        } catch (RuntimeException ignored) {
            // Posting with the same ID also updates an existing card.
        }
        return post(context, session, mode, supportsStock(context, session), null);
    }

    private static Notification findActiveCard(Context context, String session, ChargeMode mode) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        for (StatusBarNotification card : manager.getActiveNotifications()) {
            if (card.getId() == NOTIFICATION && card.getTag() == null
                    && (session == null || session.equals(card.getNotification().extras.getString(SESSION_EXTRA)))
                    && (mode == null || mode.key.equals(card.getNotification().extras.getString("mode")))) {
                return card.getNotification();
            }
        }
        return null;
    }

    static String activeCardStatus(Context context) {
        try {
            return findActiveCard(context, null, null) != null ? "系统活动列表中有记录" : "系统活动列表中无记录";
        } catch (RuntimeException error) {
            return "无法查询系统活动列表";
        }
    }

    static void disconnected(Context context, String session) {
        if (!ModuleControl.validSession(session)) {
            return;
        }
        // The root broadcasts can arrive out of order even if the connection was never displayed.
        if (!recentlyDisconnected.contains(session)) {
            recentlyDisconnected.addLast(session);
            if (recentlyDisconnected.size() > RECENT_DISCONNECTION_LIMIT) {
                recentlyDisconnected.removeFirst();
            }
        }
        preferences(context).edit().putString("last_disconnected", session).apply();
        if (matches(context, session)) {
            clear(context);
        } else {
            revision++;
        }
    }

    static void synchronize(Context context, String session, ChargeMode mode,
                            boolean supportsStock, long expectedRevision, String source, String sequenceText) {
        if (revision != expectedRevision) {
            return;
        }
        if (ModuleControl.validSession(session) && !wasDisconnected(context, session)) {
            if (sequenceText != null && !sequenceText.isEmpty()) {
                try {
                    long sequence = Long.parseLong(sequenceText);
                    if (mode != null && sequence > 0) {
                        connected(context, session, supportsStock, mode, source, sequence);
                    }
                } catch (NumberFormatException ignored) {
                    // Wait for a complete status snapshot or the next cable broadcast.
                }
            } else {
                update(context, session, mode != null ? mode : selectedMode(context, session),
                        supportsStock, 0, false);
            }
        } else {
            clear(context);
        }
    }

    static void modeChanged(Context context, String session, ChargeMode mode, long expectedRevision) {
        if (matches(context, session) && !wasDisconnected(context, session)) {
            long sequence = preferences(context).getLong("mode_sequence", 0);
            if (sequence > 0 && revision != expectedRevision) {
                // The daemon can acknowledge this or a newer choice before the command returns.
                return;
            }
            update(context, session, mode, supportsStock(context, session), sequence, true);
        }
    }

    static void confirmChoice(Context context, String session, ChargeMode mode, Map<String, String> status) {
        if (!matches(context, session) || wasDisconnected(context, session)) return;
        long sequence;
        try {
            sequence = Long.parseLong(status.get("mode_sequence"));
        } catch (NumberFormatException ignored) {
            return;
        }
        if (sequence > 0 && sequence >= preferences(context).getLong("mode_sequence", 0)) {
            // A same-mode tap must also clear the temporary stock handover message.
            update(context, session, mode, "1".equals(status.get("supports_stock")), sequence, true);
        }
    }

    static void modeFailed(Context context, String session) {
        postStatus(context, session, "切换失败，点此查看温控状态。");
    }

    static void stockNotConfirmed(Context context, String session) {
        postStatus(context, session, "暂未确认原厂驱动接管，点此查看温控状态。");
    }

    static void stockSwitching(Context context, String session) {
        postStatus(context, session, "正在切换到原厂驱动…");
    }

    private static void postStatus(Context context, String session, String message) {
        ChargeMode mode = selectedMode(context, session);
        if (mode != null) {
            post(context, session, mode, supportsStock(context, session), message);
        }
    }

    static boolean canNotify(Context context) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled()
                && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    private static int update(Context context, String session, ChargeMode mode, boolean supportsStock,
                              long sequence, boolean manual) {
        ChargeMode selected = mode == null || (mode == ChargeMode.STOCK && !supportsStock)
                ? ChargeMode.SLOW : mode;
        revision++;
        SharedPreferences store = preferences(context);
        SharedPreferences.Editor editor = store.edit();
        if (!session.equals(store.getString("session", ""))) {
            editor.putLong("card_time", System.currentTimeMillis());
        }
        editor.putString("session", session).putString("mode", selected.key)
                .putLong("mode_sequence", sequence).putBoolean("manual_selection", manual)
                .putBoolean("supports_stock", supportsStock).remove("fast").apply();
        return post(context, session, selected, supportsStock, null);
    }

    private static void clear(Context context) {
        revision++;
        preferences(context).edit().remove("session").remove("mode").remove("supports_stock")
                .remove("mode_sequence").remove("manual_selection").remove("card_time").remove("fast").apply();
        context.getSystemService(NotificationManager.class).cancel(NOTIFICATION);
    }

    static boolean wasDisconnected(Context context, String session) {
        return session != null && (recentlyDisconnected.contains(session)
                || session.equals(preferences(context).getString("last_disconnected", "")));
    }

    private static SharedPreferences preferences(Context context) {
        return context.createDeviceProtectedStorageContext()
                .getSharedPreferences("charging_session", Context.MODE_PRIVATE);
    }

    private static long cardTime(Context context, String session) {
        SharedPreferences store = preferences(context);
        long time = store.getLong("card_time", 0);
        if (time > 0) return time;
        // An in-progress session from an older app has no saved timestamp.
        // Keep the notification's existing time when Android still has its card.
        Notification previous = null;
        try {
            previous = findActiveCard(context, session, null);
        } catch (RuntimeException ignored) {
            // Some system builds temporarily deny access to active notifications.
        }
        time = previous != null && previous.when > 0 ? previous.when : System.currentTimeMillis();
        store.edit().putLong("card_time", time).apply();
        return time;
    }

    private static Notification.Builder standardCard(Context context, String session, String detail) {
        Intent settings = new Intent(context, SettingsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openSettings = PendingIntent.getActivity(
                context, 0, settings, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_charge)
                .setContentTitle("本次充电模式")
                .setContentText(detail)
                .setContentIntent(openSettings)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setWhen(cardTime(context, session))
                .setShowWhen(true);
        builder.getExtras().putString(SESSION_EXTRA, session);
        return builder;
    }

    private static int post(Context context, String session, ChargeMode selected,
                            boolean supportsStock, String error) {
        try {
            if (!canNotify(context)) {
                return NOTIFICATIONS_BLOCKED;
            }
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, "选择充电模式", NotificationManager.IMPORTANCE_HIGH);
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            manager.createNotificationChannel(channel);

            String detail = error != null ? error : "已选择" + selected.label;
            Notification.Builder builder = standardCard(context, session, detail);
            builder.getExtras().putString("mode", selected.key);
            ChargeNotificationCard.apply(context, builder, session, selected, supportsStock, error);
            manager.notify(NOTIFICATION, builder.build());
            return DELIVERED;
        } catch (RuntimeException failure) {
            Log.w("AKToolboxCharge", "Could not post the charging notification", failure);
            return DELIVERY_FAILED;
        }
    }

    static PendingIntent actionIntent(Context context, String session, ChargeMode mode) {
        Intent choice = new Intent(context, ModeReceiver.class)
                .setAction(ACTION_PREFIX + mode.name())
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .setData(Uri.parse("charge-mode://" + session + "/" + mode.key))
                .putExtra(SESSION_EXTRA, session);
        return PendingIntent.getBroadcast(context, 0, choice, PendingIntent.FLAG_IMMUTABLE);
    }
}
