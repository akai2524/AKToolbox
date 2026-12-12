package dev.ak.toolbox.charge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntSupplier;

/** Accepts cable-session events from the toolbox's root backend. */
public final class CableEventProvider extends ContentProvider {
    private static final String TAG = "AKToolboxCharge";
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Bundle call(String method, String session, Bundle extras) {
        if (Binder.getCallingUid() != Process.ROOT_UID
                || !Process.myUserHandle().equals(UserHandle.getUserHandleForUid(Process.ROOT_UID))) {
            throw new SecurityException("Cable events require root in the system user");
        }
        Context context = getContext();
        if (context == null || !ModuleControl.validSession(session)) {
            return receipt(ChargeNotifications.DELIVERY_FAILED);
        }
        if ("DISCONNECTED".equals(method)) {
            return receipt(deliver(() -> CableReceiver.disconnected(context, session)));
        }
        if (!"CONNECTED".equals(method) || extras == null) {
            return receipt(ChargeNotifications.DELIVERY_FAILED);
        }
        ChargeMode mode = ChargeMode.fromKey(extras.getString("mode"));
        String source = extras.getString("selection_source");
        long sequence = extras.getLong("mode_sequence", 0);
        if (mode == null || sequence <= 0 || (!"auto".equals(source) && !"manual".equals(source))
                || !(extras.get("supports_stock") instanceof Boolean supportsStock)) {
            return receipt(ChargeNotifications.DELIVERY_FAILED);
        }
        return receipt(deliver(() -> CableReceiver.connected(context, session, supportsStock, mode,
                source, sequence)));
    }

    private int deliver(IntSupplier action) {
        FutureTask<Integer> task = new FutureTask<>(action::getAsInt);
        if (Looper.myLooper() == main.getLooper()) {
            task.run();
        } else if (!main.post(task)) {
            return ChargeNotifications.DELIVERY_FAILED;
        }
        try {
            return task.get(2, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException error) {
            Log.w(TAG, "Could not deliver cable event", error);
        }
        task.cancel(false);
        return ChargeNotifications.DELIVERY_FAILED;
    }

    private static Bundle receipt(int value) {
        Bundle result = new Bundle();
        result.putInt("receipt", value);
        return result;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        throw new UnsupportedOperationException();
    }

    @Override public String getType(Uri uri) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
