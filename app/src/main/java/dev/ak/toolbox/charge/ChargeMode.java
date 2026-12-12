package dev.ak.toolbox.charge;

import dev.ak.toolbox.R;

enum ChargeMode {
    SLOW("slow", "夜间慢充", R.drawable.ic_mode_night),
    STOCK("stock", "原厂驱动", R.drawable.ic_mode_stock),
    FAST("fast", "急速充电", R.drawable.ic_mode_fast);

    final String key;
    final String label;
    final int icon;

    ChargeMode(String key, String label, int icon) {
        this.key = key;
        this.label = label;
        this.icon = icon;
    }

    static ChargeMode fromKey(String key) {
        for (ChargeMode mode : values()) {
            if (mode.key.equals(key)) {
                return mode;
            }
        }
        return null;
    }
}
