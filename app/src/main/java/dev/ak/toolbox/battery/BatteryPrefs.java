package dev.ak.toolbox.battery;

import android.content.Context;
import android.content.SharedPreferences;

public final class BatteryPrefs {
    private static final String PREFS_NAME = "ak_battery_stats_prefs";
    private static final String KEY_MONITOR_ENABLED = "monitor_enabled";
    private static final String KEY_DISPLAY_UNIT = "display_unit";

    public static final String UNIT_CURRENT = "current";
    public static final String UNIT_POWER = "power";

    private BatteryPrefs() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isMonitorEnabled(Context context) {
        return prefs(context).getBoolean(KEY_MONITOR_ENABLED, false);
    }

    public static void setMonitorEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_MONITOR_ENABLED, enabled).apply();
    }

    public static String getDisplayUnit(Context context) {
        String value = prefs(context).getString(KEY_DISPLAY_UNIT, UNIT_CURRENT);
        return UNIT_POWER.equals(value) ? UNIT_POWER : UNIT_CURRENT;
    }

    public static boolean isPowerMode(Context context) {
        return UNIT_POWER.equals(getDisplayUnit(context));
    }

    public static void setDisplayUnit(Context context, String unit) {
        String normalized = UNIT_POWER.equals(unit) ? UNIT_POWER : UNIT_CURRENT;
        prefs(context).edit().putString(KEY_DISPLAY_UNIT, normalized).apply();
    }
}
