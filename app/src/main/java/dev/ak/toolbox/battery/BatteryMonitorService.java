package dev.ak.toolbox.battery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.RemoteViews;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.ak.toolbox.R;
import dev.ak.toolbox.charge.ChargeNotifications;

public final class BatteryMonitorService extends Service {
    private static final String TAG = "AKBatteryMonitor";
    public static final String CHANNEL_ID = "battery_live_monitor";
    public static final int NOTIFICATION_ID = 108;

    public static final String ACTION_START = "dev.ak.toolbox.battery.START";
    public static final String ACTION_STOP = "dev.ak.toolbox.battery.STOP";
    public static final String ACTION_REFRESH_UNIT = "dev.ak.toolbox.battery.REFRESH_UNIT";
    public static final String ACTION_RESET_CYCLE = "dev.ak.toolbox.battery.RESET_CYCLE";

    private static final long SCREEN_ON_POLL_MS = 2_000L;
    private static final long FALLBACK_FLUSH_MS = 30_000L;
    private static final long SAMPLE_RECORD_MIN_MS = 30_000L;
    private static final long UNPLUG_NEW_CYCLE_MIN_CHARGE_MS = 60_000L;

    public static final class LiveSnapshot {
        public final BatteryMetrics.Reading reading;
        public final ForegroundAppDetector.ForegroundApp foregroundApp;
        public final long activeCycleId;

        LiveSnapshot(BatteryMetrics.Reading reading,
                     ForegroundAppDetector.ForegroundApp foregroundApp,
                     long activeCycleId) {
            this.reading = reading;
            this.foregroundApp = foregroundApp;
            this.activeCycleId = activeCycleId;
        }
    }

    public interface Listener {
        void onLiveUpdate(LiveSnapshot snapshot);
    }

    private static final Set<Listener> LISTENERS = new CopyOnWriteArraySet<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService LIFECYCLE_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AK-battery-lifecycle");
        t.setDaemon(true);
        return t;
    });
    private static volatile LiveSnapshot latestSnapshot;
    private static volatile boolean running;
    private static volatile boolean daemonManaged;

    private HandlerThread workerThread;
    private Handler worker;
    private ForegroundAppDetector detector;
    private BatteryStatsStore fallbackStore;

    private Intent lastBatteryIntent;
    private boolean lastScreenOn = true;
    private String lastNotifKey = "";

    // Fallback in-process stats state (only used if Root daemon is unavailable)
    private long activeCycleId = -1;
    private long lastTickElapsedMs = -1;
    private int lastLevel = -1;
    private int lastChargeCounterUah = -1;
    private boolean wasPlugged;
    private long pluggedSinceElapsedMs = -1;
    private int pluggedStartLevel = -1;
    private long lastSampleRecordedElapsedMs = -1;
    private int lastSampleLevel = -1;
    private boolean lastSampleCharging;
    private String lastSamplePkg = "";

    // RAM batching for fallback mode
    private long pendingDtMs;
    private boolean pendingScreenOn = true;
    private boolean pendingDischarging;
    private double pendingMah;
    private double pendingMwh;
    private double pendingDrop;
    private int pendingLevel = -1;
    private int pendingMaxTemp = Integer.MIN_VALUE;
    private String pendingPkg = "";
    private String pendingLabel = "";
    private long lastFallbackFlushMs;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            sampleOnce(false);
            if (lastScreenOn) {
                worker.postDelayed(this, SCREEN_ON_POLL_MS);
            }
        }
    };

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || worker == null) {
                return;
            }
            String action = intent.getAction();
            if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                lastBatteryIntent = intent;
                if (lastScreenOn || !daemonManaged) {
                    worker.post(() -> sampleOnce(false));
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                worker.post(() -> {
                    worker.removeCallbacks(pollTask);
                    sampleOnce(true);
                    worker.postDelayed(pollTask, SCREEN_ON_POLL_MS);
                });
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                worker.post(() -> {
                    worker.removeCallbacks(pollTask);
                    sampleOnce(true);
                    flushFallbackAccumulator();
                });
            } else if (Intent.ACTION_POWER_CONNECTED.equals(action)
                    || Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                worker.post(() -> {
                    sampleOnce(true);
                    flushFallbackAccumulator();
                });
            }
        }
    };

    public static void addListener(Listener listener) {
        LISTENERS.add(listener);
        LiveSnapshot snap = latestSnapshot;
        if (snap != null) {
            MAIN.post(() -> listener.onLiveUpdate(snap));
        }
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    public static LiveSnapshot latest() {
        return latestSnapshot;
    }

    public static boolean isRunning() {
        return running;
    }

    public static boolean isDaemonManaged() {
        return daemonManaged;
    }

    public static void start(Context context) {
        Context app = context.getApplicationContext();
        BatteryPrefs.setMonitorEnabled(app, true);
        Intent intent = new Intent(app, BatteryMonitorService.class).setAction(ACTION_START);
        try {
            app.startForegroundService(intent);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to start BatteryMonitorService", error);
        }
        LIFECYCLE_WORKER.execute(() -> {
            BatteryBackend.Result res = BatteryBackend.ensureReady(app);
            daemonManaged = res == BatteryBackend.Result.READY;
            BatteryKeepAlive.apply(app, true);
        });
    }

    public static void stop(Context context) {
        Context app = context.getApplicationContext();
        BatteryPrefs.setMonitorEnabled(app, false);
        app.stopService(new Intent(app, BatteryMonitorService.class));
        LIFECYCLE_WORKER.execute(() -> {
            BatteryBackend.disable(app);
            daemonManaged = false;
            BatteryKeepAlive.apply(app, false);
        });
    }

    public static void notifyUnitChanged(Context context) {
        if (!running) {
            return;
        }
        Context app = context.getApplicationContext();
        try {
            app.startService(new Intent(app, BatteryMonitorService.class).setAction(ACTION_REFRESH_UNIT));
        } catch (RuntimeException ignored) {
        }
    }

    public static void requestResetCycle(Context context, Runnable onDone) {
        Context app = context.getApplicationContext();
        LIFECYCLE_WORKER.execute(() -> {
            boolean resetByDaemon = BatteryBackend.resetCurrentCycle();
            if (!resetByDaemon) {
                BatteryMetrics.Reading reading = BatteryMetrics.read(app, null);
                BatteryStatsStore.get(app).resetCurrentCycle(
                        reading.level, reading.temperatureDeciC, reading.timestampMs);
            }
            if (onDone != null) {
                MAIN.post(onDone);
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ChargeNotifications.cancelLegacyNotification(this);
        ensureChannel();
        startForegroundCompat(buildNotification("等待前台进程", "", "—", "放电", "—"));

        running = true;
        detector = new ForegroundAppDetector(this);
        fallbackStore = BatteryStatsStore.get(this);

        workerThread = new HandlerThread("AK-battery-monitor");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
        lastBatteryIntent = Build.VERSION.SDK_INT >= 33
                ? registerReceiver(systemReceiver, filter, Context.RECEIVER_EXPORTED)
                : registerReceiver(systemReceiver, filter);

        worker.post(() -> {
            detector.ensureUsagePermissionWithRoot();
            sampleOnce(true);
            if (lastScreenOn) {
                worker.postDelayed(pollTask, SCREEN_ON_POLL_MS);
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!BatteryPrefs.isMonitorEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_REFRESH_UNIT.equals(action) && worker != null) {
            worker.post(() -> {
                lastNotifKey = "";
                sampleOnce(false);
            });
        } else if (worker != null) {
            worker.post(() -> {
                detector.resetPermissionAttempt();
                sampleOnce(false);
            });
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            unregisterReceiver(systemReceiver);
        } catch (RuntimeException ignored) {
        }
        if (worker != null) {
            worker.post(this::flushFallbackAccumulator);
            worker.removeCallbacksAndMessages(null);
        }
        if (workerThread != null) {
            workerThread.quitSafely();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.cancel(NOTIFICATION_ID);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void sampleOnce(boolean forceSamplePoint) {
        BatteryMetrics.Reading reading = BatteryMetrics.read(this, lastBatteryIntent);
        ForegroundAppDetector.ForegroundApp fg = detector.detect();
        lastScreenOn = fg.screenOn;

        // When the KernelSU Root daemon is active, it owns all statistics persistence
        // so this service stays ultra-lightweight (zero SQLite disk writes).
        if (!daemonManaged) {
            recordFallbackStats(reading, fg, forceSamplePoint);
        }

        updateNotification(reading, fg);
        dispatchLiveUpdate(reading, fg);
    }

    private void recordFallbackStats(BatteryMetrics.Reading reading,
                                     ForegroundAppDetector.ForegroundApp fg,
                                     boolean forceSamplePoint) {
        long elapsedNow = SystemClock.elapsedRealtime();
        if (activeCycleId <= 0) {
            activeCycleId = fallbackStore.ensureActiveCycle(
                    reading.level, reading.temperatureDeciC, reading.timestampMs);
            lastFallbackFlushMs = elapsedNow;
        }

        boolean nowPlugged = reading.plugged != 0;
        if (nowPlugged && !wasPlugged) {
            pluggedSinceElapsedMs = elapsedNow;
            pluggedStartLevel = reading.level;
        } else if (!nowPlugged && wasPlugged) {
            long chargedMs = pluggedSinceElapsedMs > 0 ? elapsedNow - pluggedSinceElapsedMs : 0;
            int gained = pluggedStartLevel >= 0 && reading.level >= 0 ? reading.level - pluggedStartLevel : 0;
            if (reading.level >= 90 || gained >= 2 || chargedMs >= UNPLUG_NEW_CYCLE_MIN_CHARGE_MS) {
                flushFallbackAccumulator();
                activeCycleId = fallbackStore.startNewCycle(
                        reading.level, reading.temperatureDeciC, reading.timestampMs);
                lastSampleRecordedElapsedMs = -1;
                forceSamplePoint = true;
            }
            pluggedSinceElapsedMs = -1;
            pluggedStartLevel = -1;
        }
        wasPlugged = nowPlugged;

        if (lastTickElapsedMs > 0) {
            long dtMs = elapsedNow - lastTickElapsedMs;
            if (dtMs > 0 && dtMs < 4 * 3_600_000L) {
                boolean discharging = !nowPlugged && !reading.charging;
                double levelDrop = (discharging && lastLevel >= 0 && reading.level >= 0 && lastLevel > reading.level)
                        ? (lastLevel - reading.level) : 0.0;
                double mahDelta = 0.0;
                double mwhDelta = 0.0;
                if (discharging) {
                    boolean useChargeCounter = !pendingScreenOn
                            && dtMs > 15_000L
                            && lastChargeCounterUah > 0
                            && reading.chargeCounterUah > 0
                            && lastChargeCounterUah > reading.chargeCounterUah;
                    if (useChargeCounter) {
                        mahDelta = (lastChargeCounterUah - reading.chargeCounterUah) / 1000.0;
                        double avgV = reading.voltageMv > 0 ? reading.voltageMv / 1000.0 : 3.85;
                        mwhDelta = mahDelta * avgV;
                    } else if (reading.hasCurrent) {
                        mahDelta = Math.abs(reading.currentMa) * dtMs / 3_600_000.0;
                        mwhDelta = Math.abs(reading.powerW) * dtMs / 3_600.0;
                    }
                }
                boolean stateChanged = pendingDtMs > 0
                        && (pendingScreenOn != fg.screenOn
                        || pendingDischarging != discharging
                        || !pendingPkg.equals(fg.packageName));
                if (stateChanged) {
                    flushFallbackAccumulator();
                }
                pendingDtMs += dtMs;
                pendingScreenOn = fg.screenOn;
                pendingDischarging = discharging;
                pendingMah += mahDelta;
                pendingMwh += mwhDelta;
                pendingDrop += levelDrop;
                pendingLevel = reading.level;
                if (reading.temperatureDeciC != Integer.MIN_VALUE
                        && (pendingMaxTemp == Integer.MIN_VALUE || reading.temperatureDeciC > pendingMaxTemp)) {
                    pendingMaxTemp = reading.temperatureDeciC;
                }
                pendingPkg = fg.packageName;
                pendingLabel = fg.appName;
            }
        }

        if (elapsedNow - lastFallbackFlushMs >= FALLBACK_FLUSH_MS) {
            flushFallbackAccumulator();
            lastFallbackFlushMs = elapsedNow;
        }

        lastTickElapsedMs = elapsedNow;
        lastLevel = reading.level;
        if (reading.chargeCounterUah > 0) {
            lastChargeCounterUah = reading.chargeCounterUah;
        }

        boolean shouldRecordSample = forceSamplePoint
                || lastSampleRecordedElapsedMs < 0
                || (elapsedNow - lastSampleRecordedElapsedMs >= SAMPLE_RECORD_MIN_MS)
                || reading.level != lastSampleLevel
                || reading.charging != lastSampleCharging
                || (!fg.packageName.isEmpty() && !fg.packageName.equals(lastSamplePkg));
        if (shouldRecordSample) {
            fallbackStore.appendSample(activeCycleId, reading, fg.screenOn, fg.packageName);
            lastSampleRecordedElapsedMs = elapsedNow;
            lastSampleLevel = reading.level;
            lastSampleCharging = reading.charging;
            lastSamplePkg = fg.packageName;
        }
    }

    private void flushFallbackAccumulator() {
        if (activeCycleId <= 0 || pendingDtMs <= 0) {
            return;
        }
        fallbackStore.recordInterval(activeCycleId, pendingDtMs, pendingScreenOn, pendingDischarging,
                pendingMah, pendingMwh, pendingDrop,
                pendingLevel, pendingMaxTemp, pendingPkg, pendingLabel);
        pendingDtMs = 0;
        pendingMah = 0;
        pendingMwh = 0;
        pendingDrop = 0;
        pendingMaxTemp = Integer.MIN_VALUE;
    }

    private void dispatchLiveUpdate(BatteryMetrics.Reading reading,
                                    ForegroundAppDetector.ForegroundApp fg) {
        LiveSnapshot snap = new LiveSnapshot(reading, fg, activeCycleId);
        latestSnapshot = snap;
        if (!LISTENERS.isEmpty()) {
            MAIN.post(() -> {
                for (Listener listener : LISTENERS) {
                    listener.onLiveUpdate(snap);
                }
            });
        }
    }

    private void updateNotification(BatteryMetrics.Reading reading,
                                    ForegroundAppDetector.ForegroundApp fg) {
        boolean powerMode = BatteryPrefs.isPowerMode(this);
        String electrical = !reading.hasCurrent
                ? "—"
                : (powerMode ? BatteryMetrics.formatPower(reading.powerW)
                        : BatteryMetrics.formatCurrent(reading.currentMa));
        String temp = BatteryMetrics.formatTemp(reading.temperatureDeciC);
        String state = reading.full ? "充满" : (reading.charging ? "充电" : "放电");

        String appName;
        String pkgName;
        if (!fg.screenOn) {
            appName = "息屏待机";
            pkgName = "";
        } else if (TextUtils.isEmpty(fg.packageName)) {
            appName = "等待前台进程";
            pkgName = "";
        } else {
            appName = TextUtils.isEmpty(fg.appName) ? fg.packageName : fg.appName;
            pkgName = appName.equals(fg.packageName) ? "" : fg.packageName;
        }

        String key = appName + "\n" + pkgName + "\n" + electrical + "\n" + state + "\n" + temp;
        if (key.equals(lastNotifKey)) {
            return;
        }
        lastNotifKey = key;

        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(appName, pkgName, electrical, state, temp));
        }
    }

    private Notification buildNotification(String appName, String pkgName,
                                           String electrical, String state, String temp) {
        Intent openIntent = BatteryStatsActivity.createIntent(this, BatteryStatsActivity.TAB_DISCHARGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 108, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        RemoteViews views = new RemoteViews(getPackageName(), R.layout.battery_monitor_notification);
        views.setTextViewText(R.id.battery_notif_electrical, electrical);
        views.setTextViewText(R.id.battery_notif_state, state);
        views.setTextViewText(R.id.battery_notif_temp, temp);
        views.setTextViewText(R.id.battery_notif_app_name, appName);
        if (TextUtils.isEmpty(pkgName)) {
            views.setViewVisibility(R.id.battery_notif_package, View.GONE);
        } else {
            views.setViewVisibility(R.id.battery_notif_package, View.VISIBLE);
            views.setTextViewText(R.id.battery_notif_package, pkgName);
        }

        String fallbackTitle = electrical + " " + state + "  ·  " + temp;
        String fallbackText = TextUtils.isEmpty(pkgName) ? appName : appName + "  " + pkgName;

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_charge)
                .setContentTitle(fallbackTitle)
                .setContentText(fallbackText)
                .setStyle(new Notification.DecoratedCustomViewStyle())
                .setCustomContentView(views)
                .setCustomBigContentView(views)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build();
    }

    private void ensureChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "电量与功耗监控", NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        manager.createNotificationChannel(channel);
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }
}
