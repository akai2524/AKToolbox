package dev.ak.toolbox.charge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.HashSet;
import java.util.Set;

public final class CableReceiver extends BroadcastReceiver {
    // Both event transports invoke the notification and Activity callbacks on the main thread.
    private static final Set<Listener> listeners = new HashSet<>();

    interface Listener {
        void onCableChanged(String session, boolean connected);
    }

    static void addListener(Listener listener) {
        listeners.add(listener);
    }

    static void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String session = intent.getStringExtra(ChargeNotifications.SESSION_EXTRA);
        if (!ModuleControl.validSession(session)) {
            return;
        }
        String action = intent.getAction();
        int receipt;
        if ("dev.ak.toolbox.charge.CABLE_CONNECTED".equals(action)) {
            receipt = connected(context, session, intent.getBooleanExtra("supports_stock", false),
                    ChargeMode.fromKey(intent.getStringExtra("mode")), intent.getStringExtra("selection_source"),
                    intent.getLongExtra("mode_sequence", 0));
        } else if ("dev.ak.toolbox.charge.CABLE_DISCONNECTED".equals(action)) {
            receipt = disconnected(context, session);
        } else {
            return;
        }
        if (isOrderedBroadcast()) {
            setResultCode(receipt);
        }
    }

    static int connected(Context context, String session, boolean supportsStock, ChargeMode mode,
                         String source, long sequence) {
        boolean known = ChargeNotifications.matches(context, session)
                || ChargeNotifications.wasDisconnected(context, session);
        int receipt = ChargeNotifications.connected(context, session, supportsStock, mode, source, sequence);
        if (!known) {
            notifyListeners(session, true);
        }
        return receipt;
    }

    static int disconnected(Context context, String session) {
        ChargeNotifications.disconnected(context, session);
        notifyListeners(session, false);
        return ChargeNotifications.DELIVERED;
    }

    private static void notifyListeners(String session, boolean connected) {
        for (Listener listener : listeners) {
            listener.onCableChanged(session, connected);
        }
    }
}
