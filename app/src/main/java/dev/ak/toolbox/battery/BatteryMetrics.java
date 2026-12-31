package dev.ak.toolbox.battery;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;

import java.util.Locale;

public final class BatteryMetrics {
    public static final class Reading {
        public final long timestampMs;
        public final int level;
        public final int temperatureDeciC;
        public final int voltageMv;
        public final int currentMa;
        public final double powerW;
        public final int chargeCounterUah;
        public final boolean charging;
        public final boolean full;
        public final int plugged;
        public final boolean hasCurrent;

        public Reading(long timestampMs, int level, int temperatureDeciC, int voltageMv,
                       int currentMa, double powerW, int chargeCounterUah,
                       boolean charging, boolean full, int plugged, boolean hasCurrent) {
            this.timestampMs = timestampMs;
            this.level = level;
            this.temperatureDeciC = temperatureDeciC;
            this.voltageMv = voltageMv;
            this.currentMa = currentMa;
            this.powerW = powerW;
            this.chargeCounterUah = chargeCounterUah;
            this.charging = charging;
            this.full = full;
            this.plugged = plugged;
            this.hasCurrent = hasCurrent;
        }
    }

    private BatteryMetrics() {}

    public static Intent readStickyBattery(Context context) {
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        return Build.VERSION.SDK_INT >= 33
                ? context.registerReceiver(null, filter, Context.RECEIVER_EXPORTED)
                : context.registerReceiver(null, filter);
    }

    public static Reading read(Context context, Intent batteryIntent) {
        Intent intent = batteryIntent != null ? batteryIntent : readStickyBattery(context);
        long now = System.currentTimeMillis();
        int level = -1;
        int tempDeci = Integer.MIN_VALUE;
        int voltageMv = 0;
        int plugged = 0;
        int status = BatteryManager.BATTERY_STATUS_UNKNOWN;

        if (intent != null) {
            int rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (rawLevel >= 0 && scale > 0) {
                level = Math.max(0, Math.min(100, Math.round(rawLevel * 100f / scale)));
            }
            tempDeci = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            int rawVoltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
            voltageMv = rawVoltage > 100_000 ? rawVoltage / 1000 : rawVoltage;
            plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        }

        boolean charging = plugged != 0 && (status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL);
        boolean full = status == BatteryManager.BATTERY_STATUS_FULL || (plugged != 0 && level >= 100);

        BatteryManager manager = context.getSystemService(BatteryManager.class);
        int rawCurrentUa = Integer.MIN_VALUE;
        int chargeCounterUah = -1;
        if (manager != null) {
            rawCurrentUa = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            int cc = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
            if (cc > 0) {
                chargeCounterUah = cc;
            }
        }

        boolean hasCurrent = rawCurrentUa != Integer.MIN_VALUE;
        int currentMa = 0;
        if (hasCurrent) {
            int direction = Integer.signum(rawCurrentUa);
            if (plugged == 0 || status == BatteryManager.BATTERY_STATUS_DISCHARGING
                    || status == BatteryManager.BATTERY_STATUS_NOT_CHARGING) {
                direction = -1;
            } else if (status == BatteryManager.BATTERY_STATUS_CHARGING) {
                direction = 1;
            }
            long magnitudeMa = Math.round(Math.abs((double) rawCurrentUa) / 1000.0);
            currentMa = (int) (magnitudeMa == 0 ? 0 : direction * magnitudeMa);
        }

        double powerW = hasCurrent && voltageMv > 0
                ? (currentMa / 1000.0) * (voltageMv / 1000.0)
                : 0.0;

        return new Reading(now, level, tempDeci, voltageMv, currentMa, powerW,
                chargeCounterUah, charging, full, plugged, hasCurrent);
    }

    public static String formatCurrent(int currentMa) {
        if (currentMa > 0) {
            return String.format(Locale.SIMPLIFIED_CHINESE, "+%,d mA", currentMa);
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%,d mA", currentMa);
    }

    public static String formatCurrentNumber(int currentMa) {
        if (currentMa > 0) {
            return String.format(Locale.SIMPLIFIED_CHINESE, "+%,d", currentMa);
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%,d", currentMa);
    }

    public static String formatPower(double powerW) {
        if (Math.abs(powerW) < 0.05) {
            return "0.0 W";
        }
        if (powerW > 0) {
            return String.format(Locale.SIMPLIFIED_CHINESE, "+%.1f W", powerW);
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%.1f W", powerW);
    }

    public static String formatPowerNumber(double powerW) {
        if (Math.abs(powerW) < 0.05) {
            return "0.0";
        }
        if (powerW > 0) {
            return String.format(Locale.SIMPLIFIED_CHINESE, "+%.1f", powerW);
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%.1f", powerW);
    }

    public static String formatTemp(int tempDeciC) {
        if (tempDeciC == Integer.MIN_VALUE) {
            return "—";
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%.1f°C", tempDeciC / 10.0);
    }

    public static String formatTempNumber(int tempDeciC) {
        if (tempDeciC == Integer.MIN_VALUE) {
            return "—";
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%.1f", tempDeciC / 10.0);
    }

    public static String formatVoltageNumber(int voltageMv) {
        if (voltageMv <= 0) {
            return "—";
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%.3f", voltageMv / 1000.0);
    }

    public static String formatDuration(long durationMs) {
        if (durationMs < 1000) {
            return "0秒";
        }
        long totalSeconds = durationMs / 1000;
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format(Locale.SIMPLIFIED_CHINESE, "%d小时%d分", hours, minutes);
        }
        if (minutes > 0) {
            return String.format(Locale.SIMPLIFIED_CHINESE, "%d分%d秒", minutes, seconds);
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "%d秒", seconds);
    }

    public static String formatShortDuration(long durationMs) {
        long totalMinutes = Math.max(0, durationMs / 60_000);
        long hours = totalMinutes / 60;
        long minutes = totalMinutes % 60;
        if (hours > 0) {
            return hours + "h " + minutes + "m";
        }
        if (minutes > 0) {
            return minutes + "m";
        }
        long seconds = Math.max(0, durationMs / 1000);
        return seconds + "s";
    }
}
