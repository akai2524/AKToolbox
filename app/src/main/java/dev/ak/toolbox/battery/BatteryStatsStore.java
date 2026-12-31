package dev.ak.toolbox.battery;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;

public final class BatteryStatsStore extends SQLiteOpenHelper {
    private static final String DB_NAME = "ak_battery_stats.db";
    private static final int DB_VERSION = 1;
    private static final int MAX_CYCLES = 20;
    private static final int MAX_SAMPLES_PER_CYCLE = 1800;

    private static volatile BatteryStatsStore instance;

    public static BatteryStatsStore get(Context context) {
        if (instance == null) {
            synchronized (BatteryStatsStore.class) {
                if (instance == null) {
                    instance = new BatteryStatsStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    public static final class Cycle {
        public final long id;
        public final long startedAtMs;
        public final long endedAtMs;
        public final int startLevel;
        public final int endLevel;
        public final long screenOnMs;
        public final long screenOffMs;
        public final double screenOnMah;
        public final double screenOffMah;
        public final double screenOnMwh;
        public final double screenOffMwh;
        public final double screenOnDrop;
        public final double screenOffDrop;
        public final int maxTempDeci;
        public final boolean active;

        public Cycle(long id, long startedAtMs, long endedAtMs, int startLevel, int endLevel,
                     long screenOnMs, long screenOffMs, double screenOnMah, double screenOffMah,
                     double screenOnMwh, double screenOffMwh, double screenOnDrop, double screenOffDrop,
                     int maxTempDeci, boolean active) {
            this.id = id;
            this.startedAtMs = startedAtMs;
            this.endedAtMs = endedAtMs;
            this.startLevel = startLevel;
            this.endLevel = endLevel;
            this.screenOnMs = screenOnMs;
            this.screenOffMs = screenOffMs;
            this.screenOnMah = screenOnMah;
            this.screenOffMah = screenOffMah;
            this.screenOnMwh = screenOnMwh;
            this.screenOffMwh = screenOffMwh;
            this.screenOnDrop = screenOnDrop;
            this.screenOffDrop = screenOffDrop;
            this.maxTempDeci = maxTempDeci;
            this.active = active;
        }

        public long durationMs(long nowMs) {
            long end = active ? nowMs : (endedAtMs > 0 ? endedAtMs : nowMs);
            return Math.max(0, end - startedAtMs);
        }

        public double avgScreenOnMa() {
            return screenOnMs > 1000 ? (screenOnMah * 3_600_000.0 / screenOnMs) : 0.0;
        }

        public double avgScreenOffMa() {
            return screenOffMs > 1000 ? (screenOffMah * 3_600_000.0 / screenOffMs) : 0.0;
        }

        public double avgScreenOnW() {
            return screenOnMs > 1000 ? (screenOnMwh * 3_600.0 / screenOnMs) : 0.0;
        }

        public double avgScreenOffW() {
            return screenOffMs > 1000 ? (screenOffMwh * 3_600.0 / screenOffMs) : 0.0;
        }
    }

    public static final class Sample {
        public final long timestampMs;
        public final int level;
        public final int tempDeci;
        public final int currentMa;
        public final int voltageMv;
        public final boolean screenOn;
        public final boolean charging;
        public final String packageName;

        public Sample(long timestampMs, int level, int tempDeci, int currentMa, int voltageMv,
                      boolean screenOn, boolean charging, String packageName) {
            this.timestampMs = timestampMs;
            this.level = level;
            this.tempDeci = tempDeci;
            this.currentMa = currentMa;
            this.voltageMv = voltageMv;
            this.screenOn = screenOn;
            this.charging = charging;
            this.packageName = packageName == null ? "" : packageName;
        }

        public double powerW() {
            return voltageMv > 0 ? (currentMa / 1000.0) * (voltageMv / 1000.0) : 0.0;
        }
    }

    public static final class AppStat {
        public final String packageName;
        public final String appLabel;
        public final long foregroundMs;
        public final double mahUsed;
        public final double mwhUsed;
        public final double avgTempDeci;
        public final int maxTempDeci;

        public AppStat(String packageName, String appLabel, long foregroundMs,
                       double mahUsed, double mwhUsed, double avgTempDeci, int maxTempDeci) {
            this.packageName = packageName;
            this.appLabel = appLabel;
            this.foregroundMs = foregroundMs;
            this.mahUsed = mahUsed;
            this.mwhUsed = mwhUsed;
            this.avgTempDeci = avgTempDeci;
            this.maxTempDeci = maxTempDeci;
        }

        public double avgCurrentMa() {
            return foregroundMs > 1000 ? (mahUsed * 3_600_000.0 / foregroundMs) : 0.0;
        }

        public double avgPowerW() {
            return foregroundMs > 1000 ? (mwhUsed * 3_600.0 / foregroundMs) : 0.0;
        }
    }

    private BatteryStatsStore(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE cycles ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "started_at INTEGER NOT NULL,"
                + "ended_at INTEGER NOT NULL DEFAULT 0,"
                + "start_level INTEGER NOT NULL,"
                + "end_level INTEGER NOT NULL,"
                + "screen_on_ms INTEGER NOT NULL DEFAULT 0,"
                + "screen_off_ms INTEGER NOT NULL DEFAULT 0,"
                + "screen_on_mah REAL NOT NULL DEFAULT 0,"
                + "screen_off_mah REAL NOT NULL DEFAULT 0,"
                + "screen_on_mwh REAL NOT NULL DEFAULT 0,"
                + "screen_off_mwh REAL NOT NULL DEFAULT 0,"
                + "screen_on_drop REAL NOT NULL DEFAULT 0,"
                + "screen_off_drop REAL NOT NULL DEFAULT 0,"
                + "max_temp_deci INTEGER NOT NULL DEFAULT 0,"
                + "active INTEGER NOT NULL DEFAULT 1)");

        db.execSQL("CREATE TABLE samples ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "cycle_id INTEGER NOT NULL,"
                + "ts INTEGER NOT NULL,"
                + "level INTEGER NOT NULL,"
                + "temp_deci INTEGER NOT NULL,"
                + "current_ma INTEGER NOT NULL,"
                + "voltage_mv INTEGER NOT NULL,"
                + "screen_on INTEGER NOT NULL,"
                + "charging INTEGER NOT NULL,"
                + "pkg TEXT NOT NULL DEFAULT '')");
        db.execSQL("CREATE INDEX idx_samples_cycle_ts ON samples(cycle_id, ts)");

        db.execSQL("CREATE TABLE app_usage ("
                + "cycle_id INTEGER NOT NULL,"
                + "pkg TEXT NOT NULL,"
                + "label TEXT NOT NULL,"
                + "fg_ms INTEGER NOT NULL DEFAULT 0,"
                + "mah REAL NOT NULL DEFAULT 0,"
                + "mwh REAL NOT NULL DEFAULT 0,"
                + "temp_wsum REAL NOT NULL DEFAULT 0,"
                + "max_temp_deci INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY (cycle_id, pkg))");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    public synchronized long ensureActiveCycle(int currentLevel, int tempDeci, long nowMs) {
        SQLiteDatabase db = getWritableDatabase();
        try (Cursor c = db.rawQuery("SELECT id FROM cycles WHERE active = 1 ORDER BY id DESC LIMIT 1", null)) {
            if (c.moveToFirst()) {
                return c.getLong(0);
            }
        }
        return startNewCycleInternal(db, currentLevel, tempDeci, nowMs);
    }

    public synchronized long startNewCycle(int currentLevel, int tempDeci, long nowMs) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long id = startNewCycleInternal(db, currentLevel, tempDeci, nowMs);
            db.setTransactionSuccessful();
            return id;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized long resetCurrentCycle(int currentLevel, int tempDeci, long nowMs) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long activeId = -1;
            try (Cursor c = db.rawQuery("SELECT id FROM cycles WHERE active = 1 ORDER BY id DESC LIMIT 1", null)) {
                if (c.moveToFirst()) {
                    activeId = c.getLong(0);
                }
            }
            if (activeId > 0) {
                db.delete("samples", "cycle_id = ?", new String[]{String.valueOf(activeId)});
                db.delete("app_usage", "cycle_id = ?", new String[]{String.valueOf(activeId)});
                db.delete("cycles", "id = ?", new String[]{String.valueOf(activeId)});
            }
            long newId = startNewCycleInternal(db, currentLevel, tempDeci, nowMs);
            db.setTransactionSuccessful();
            return newId;
        } finally {
            db.endTransaction();
        }
    }

    private long startNewCycleInternal(SQLiteDatabase db, int currentLevel, int tempDeci, long nowMs) {
        ContentValues close = new ContentValues();
        close.put("active", 0);
        close.put("ended_at", nowMs);
        db.update("cycles", close, "active = 1", null);

        ContentValues values = new ContentValues();
        values.put("started_at", nowMs);
        values.put("ended_at", 0);
        values.put("start_level", Math.max(0, currentLevel));
        values.put("end_level", Math.max(0, currentLevel));
        values.put("max_temp_deci", tempDeci == Integer.MIN_VALUE ? 0 : tempDeci);
        values.put("active", 1);
        long id = db.insert("cycles", null, values);
        pruneOldCyclesInternal(db);
        return id;
    }

    private void pruneOldCyclesInternal(SQLiteDatabase db) {
        List<Long> ids = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT id FROM cycles ORDER BY id DESC", null)) {
            while (c.moveToNext()) {
                ids.add(c.getLong(0));
            }
        }
        if (ids.size() <= MAX_CYCLES) {
            return;
        }
        for (int i = MAX_CYCLES; i < ids.size(); i++) {
            String arg = String.valueOf(ids.get(i));
            db.delete("samples", "cycle_id = ?", new String[]{arg});
            db.delete("app_usage", "cycle_id = ?", new String[]{arg});
            db.delete("cycles", "id = ?", new String[]{arg});
        }
    }

    public synchronized void recordInterval(long cycleId, long dtMs, boolean screenOn, boolean discharging,
                                            double mahDelta, double mwhDelta, double levelDrop,
                                            int currentLevel, int tempDeci, String pkg, String appLabel) {
        if (cycleId <= 0) {
            return;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long addScreenOnMs = (discharging && screenOn) ? dtMs : 0;
            long addScreenOffMs = (discharging && !screenOn) ? dtMs : 0;
            double addOnMah = (discharging && screenOn) ? Math.max(0, mahDelta) : 0;
            double addOffMah = (discharging && !screenOn) ? Math.max(0, mahDelta) : 0;
            double addOnMwh = (discharging && screenOn) ? Math.max(0, mwhDelta) : 0;
            double addOffMwh = (discharging && !screenOn) ? Math.max(0, mwhDelta) : 0;
            double addOnDrop = (discharging && screenOn) ? Math.max(0, levelDrop) : 0;
            double addOffDrop = (discharging && !screenOn) ? Math.max(0, levelDrop) : 0;
            int validTemp = tempDeci == Integer.MIN_VALUE ? 0 : tempDeci;

            db.execSQL("UPDATE cycles SET "
                            + "end_level = ?,"
                            + "screen_on_ms = screen_on_ms + ?,"
                            + "screen_off_ms = screen_off_ms + ?,"
                            + "screen_on_mah = screen_on_mah + ?,"
                            + "screen_off_mah = screen_off_mah + ?,"
                            + "screen_on_mwh = screen_on_mwh + ?,"
                            + "screen_off_mwh = screen_off_mwh + ?,"
                            + "screen_on_drop = screen_on_drop + ?,"
                            + "screen_off_drop = screen_off_drop + ?,"
                            + "max_temp_deci = MAX(max_temp_deci, ?) "
                            + "WHERE id = ?",
                    new Object[]{
                            Math.max(0, currentLevel),
                            addScreenOnMs, addScreenOffMs,
                            addOnMah, addOffMah,
                            addOnMwh, addOffMwh,
                            addOnDrop, addOffDrop,
                            validTemp, cycleId
                    });

            if (discharging && screenOn && dtMs > 0 && !TextUtils.isEmpty(pkg)) {
                String safeLabel = TextUtils.isEmpty(appLabel) ? pkg : appLabel;
                double tempWeighted = validTemp > 0 ? validTemp * (double) dtMs : 0.0;
                db.execSQL("INSERT INTO app_usage(cycle_id, pkg, label, fg_ms, mah, mwh, temp_wsum, max_temp_deci) "
                                + "VALUES(?, ?, ?, ?, ?, ?, ?, ?) "
                                + "ON CONFLICT(cycle_id, pkg) DO UPDATE SET "
                                + "label = excluded.label,"
                                + "fg_ms = fg_ms + excluded.fg_ms,"
                                + "mah = mah + excluded.mah,"
                                + "mwh = mwh + excluded.mwh,"
                                + "temp_wsum = temp_wsum + excluded.temp_wsum,"
                                + "max_temp_deci = MAX(max_temp_deci, excluded.max_temp_deci)",
                        new Object[]{
                                cycleId, pkg, safeLabel, dtMs,
                                Math.max(0, mahDelta), Math.max(0, mwhDelta),
                                tempWeighted, validTemp
                        });
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void appendSample(long cycleId, BatteryMetrics.Reading reading,
                                          boolean screenOn, String pkg) {
        if (cycleId <= 0 || reading == null || reading.level < 0) {
            return;
        }
        SQLiteDatabase db = getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("cycle_id", cycleId);
        values.put("ts", reading.timestampMs);
        values.put("level", reading.level);
        values.put("temp_deci", reading.temperatureDeciC == Integer.MIN_VALUE ? 0 : reading.temperatureDeciC);
        values.put("current_ma", reading.currentMa);
        values.put("voltage_mv", reading.voltageMv);
        values.put("screen_on", screenOn ? 1 : 0);
        values.put("charging", reading.charging ? 1 : 0);
        values.put("pkg", pkg == null ? "" : pkg);
        db.insert("samples", null, values);

        // Keep per-cycle sample table bounded.
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM samples WHERE cycle_id = ?",
                new String[]{String.valueOf(cycleId)})) {
            if (c.moveToFirst() && c.getInt(0) > MAX_SAMPLES_PER_CYCLE + 120) {
                db.execSQL("DELETE FROM samples WHERE id IN ("
                        + "SELECT id FROM samples WHERE cycle_id = ? AND id % 2 = 1 ORDER BY ts ASC LIMIT 400)",
                        new Object[]{cycleId});
            }
        }
    }

    public synchronized List<Cycle> listCycles() {
        List<Cycle> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT id, started_at, ended_at, start_level, end_level, "
                        + "screen_on_ms, screen_off_ms, screen_on_mah, screen_off_mah, "
                        + "screen_on_mwh, screen_off_mwh, screen_on_drop, screen_off_drop, "
                        + "max_temp_deci, active FROM cycles ORDER BY id DESC", null)) {
            while (c.moveToNext()) {
                list.add(new Cycle(
                        c.getLong(0), c.getLong(1), c.getLong(2),
                        c.getInt(3), c.getInt(4),
                        c.getLong(5), c.getLong(6),
                        c.getDouble(7), c.getDouble(8),
                        c.getDouble(9), c.getDouble(10),
                        c.getDouble(11), c.getDouble(12),
                        c.getInt(13), c.getInt(14) == 1
                ));
            }
        }
        return list;
    }

    public synchronized List<Sample> loadSamples(long cycleId) {
        List<Sample> list = new ArrayList<>();
        if (cycleId <= 0) {
            return list;
        }
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT ts, level, temp_deci, current_ma, voltage_mv, screen_on, charging, pkg "
                        + "FROM samples WHERE cycle_id = ? ORDER BY ts ASC",
                new String[]{String.valueOf(cycleId)})) {
            while (c.moveToNext()) {
                list.add(new Sample(
                        c.getLong(0), c.getInt(1), c.getInt(2),
                        c.getInt(3), c.getInt(4),
                        c.getInt(5) == 1, c.getInt(6) == 1, c.getString(7)
                ));
            }
        }
        return list;
    }

    public synchronized List<AppStat> loadAppStats(long cycleId) {
        List<AppStat> list = new ArrayList<>();
        if (cycleId <= 0) {
            return list;
        }
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT pkg, label, fg_ms, mah, mwh, temp_wsum, max_temp_deci "
                        + "FROM app_usage WHERE cycle_id = ? ORDER BY mah DESC, fg_ms DESC",
                new String[]{String.valueOf(cycleId)})) {
            while (c.moveToNext()) {
                long fgMs = c.getLong(2);
                double tempWsum = c.getDouble(5);
                double avgTemp = fgMs > 0 ? tempWsum / fgMs : 0.0;
                list.add(new AppStat(
                        c.getString(0), c.getString(1), fgMs,
                        c.getDouble(3), c.getDouble(4),
                        avgTemp, c.getInt(6)
                ));
            }
        }
        return list;
    }
}
