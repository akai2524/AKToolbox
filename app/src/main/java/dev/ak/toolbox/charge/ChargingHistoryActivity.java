package dev.ak.toolbox.charge;

import android.app.Activity;
import android.os.Bundle;

import java.util.Locale;

import dev.ak.toolbox.battery.BatteryStatsActivity;

public final class ChargingHistoryActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        startActivity(BatteryStatsActivity.createIntent(this, BatteryStatsActivity.TAB_CHARGING));
        finish();
    }

    static String elapsed(long seconds) {
        long hours = seconds / 3600;
        long minutes = seconds / 60 % 60;
        if (hours > 0) {
            return String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds % 60);
        }
        return String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds % 60);
    }
}
