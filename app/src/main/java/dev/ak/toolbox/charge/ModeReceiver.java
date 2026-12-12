package dev.ak.toolbox.charge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ModeReceiver extends BroadcastReceiver {
    private static final ExecutorService CHOICES = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long MODE_CONFIRM_MILLIS = 3_000;

    @Override
    public void onReceive(Context context, Intent intent) {
        ChargeMode mode = modeForAction(intent.getAction());
        if (mode == null) {
            return;
        }
        String session = intent.getStringExtra(ChargeNotifications.SESSION_EXTRA);
        if (!ChargeNotifications.matches(context, session)) {
            return;
        }
        if (mode == ChargeMode.STOCK && !ChargeNotifications.supportsStock(context, session)) {
            return;
        }
        Context app = context.getApplicationContext();
        long notificationRevision = ChargeNotifications.revision();
        boolean sequenced = ChargeNotifications.hasModeSequence(app, session);
        PendingResult pending = goAsync();
        if (mode == ChargeMode.STOCK) {
            ChargeNotifications.stockSwitching(app, session);
        }
        CHOICES.execute(() -> {
            try {
                ModuleControl.Result result = ModuleControl.selectMode(app, session, mode);
                boolean needsConfirmation = sequenced || mode == ChargeMode.STOCK;
                Map<String, String> status = result.success && needsConfirmation
                        ? awaitMode(app, session, mode, ModuleControl.modeRevision(result)) : null;
                MAIN.post(() -> {
                    try {
                        if (status != null && sequenced) {
                            ChargeNotifications.confirmChoice(app, session, mode, status);
                        } else if (result.success && (!needsConfirmation || status != null)) {
                            ChargeNotifications.modeChanged(app, session, mode, notificationRevision);
                        } else if (mode == ChargeMode.STOCK && result.success) {
                            ChargeNotifications.stockNotConfirmed(app, session);
                        } else {
                            ChargeNotifications.modeFailed(app, session);
                        }
                    } finally {
                        pending.finish();
                    }
                });
            } catch (RuntimeException error) {
                pending.finish();
                throw error;
            }
        });
    }

    private static ChargeMode modeForAction(String action) {
        if (ChargeNotifications.CHOOSE_SLOW.equals(action)) {
            return ChargeMode.SLOW;
        }
        if (ChargeNotifications.CHOOSE_STOCK.equals(action)) {
            return ChargeMode.STOCK;
        }
        return ChargeNotifications.CHOOSE_FAST.equals(action) ? ChargeMode.FAST : null;
    }

    private static Map<String, String> awaitMode(Context context, String session, ChargeMode mode,
                                                 String revision) {
        if (revision.isEmpty()) {
            return null;
        }
        long deadline = SystemClock.elapsedRealtime() + MODE_CONFIRM_MILLIS;
        while (true) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                return null;
            }
            ModuleControl.Result status = ModuleControl.confirmationStatus(context, Math.min(1_000, remaining));
            if (status.success) {
                Map<String, String> values = status.values();
                if (!session.equals(values.get("session"))) {
                    return null;
                }
                if (ModuleControl.isModeConfirmed(values, session, mode, revision)) {
                    return values;
                }
            }
            remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining > 0) {
                SystemClock.sleep(Math.min(150, remaining));
            }
        }
    }
}
