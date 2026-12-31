package dev.ak.toolbox.charge;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayDeque;
import java.util.Deque;

public final class ChargeNotifications {
    private static final String LEGACY_CHANNEL = "wired_charging_mode";
    private static final int LEGACY_NOTIFICATION = 28;
    // Returned through the module's ordered broadcast. An undelivered broadcast has result 0.
    static final int DELIVERED = 1;
    static final int DELIVERY_FAILED = 3;
    private static final int RECENT_DISCONNECTION_LIMIT = 8;
    private static final Deque<String> recentlyDisconnected = new ArrayDeque<>();
    static final String SESSION_EXTRA = "session";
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

    static void addSelectionListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences(context).registerOnSharedPreferenceChangeListener(listener);
    }

    static void removeSelectionListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences(context).unregisterOnSharedPreferenceChangeListener(listener);
    }

    static int connected(Context context, String session, boolean supportsStock, ChargeMode mode,
                         String source, long sequence) {
        cancelLegacyNotification(context);
        if (!ModuleControl.validSession(session) || wasDisconnected(context, session)) {
            return DELIVERED;
        }
        if (mode != null && sequence > 0) {
            SharedPreferences store = preferences(context);
            if (matches(context, session) && (sequence <= store.getLong("mode_sequence", 0)
                    || ("auto".equals(source) && store.getBoolean("manual_selection", false)))) {
                return DELIVERED;
            }
            return update(context, session, mode, supportsStock, sequence, "manual".equals(source));
        }
        if (matches(context, session)) {
            if (supportsStock && !supportsStock(context, session)) {
                return update(context, session, selectedMode(context, session), true, 0, false);
            }
            return DELIVERED;
        }
        return update(context, session, ChargeMode.SLOW, supportsStock, 0, false);
    }

    static void disconnected(Context context, String session) {
        cancelLegacyNotification(context);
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

    private static int update(Context context, String session, ChargeMode mode, boolean supportsStock,
                              long sequence, boolean manual) {
        ChargeMode selected = mode == null || (mode == ChargeMode.STOCK && !supportsStock)
                ? ChargeMode.SLOW : mode;
        revision++;
        SharedPreferences store = preferences(context);
        store.edit()
                .putString("session", session)
                .putString("mode", selected.key)
                .putLong("mode_sequence", sequence)
                .putBoolean("manual_selection", manual)
                .putBoolean("supports_stock", supportsStock)
                .remove("card_time")
                .remove("fast")
                .apply();
        cancelLegacyNotification(context);
        return DELIVERED;
    }

    private static void clear(Context context) {
        revision++;
        preferences(context).edit().remove("session").remove("mode").remove("supports_stock")
                .remove("mode_sequence").remove("manual_selection").remove("card_time").remove("fast").apply();
        cancelLegacyNotification(context);
    }

    public static void cancelLegacyNotification(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.cancel(LEGACY_NOTIFICATION);
                manager.deleteNotificationChannel(LEGACY_CHANNEL);
            }
        } catch (RuntimeException ignored) {
        }
    }

    static boolean wasDisconnected(Context context, String session) {
        return session != null && (recentlyDisconnected.contains(session)
                || session.equals(preferences(context).getString("last_disconnected", "")));
    }

    private static SharedPreferences preferences(Context context) {
        return context.createDeviceProtectedStorageContext()
                .getSharedPreferences("charging_session", Context.MODE_PRIVATE);
    }
}
