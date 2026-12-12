package dev.ak.toolbox.charge;

enum ChargingHistoryStage {
    SLOW("慢充", "夜间慢充", ChargeMode.SLOW, 0xff147665, 0xff79cdbb),
    LOW_GEAR("低档", "厂商低档", null, 0xff4f765c, 0xff97bd9f),
    STOCK("原厂", "原厂驱动", ChargeMode.STOCK, 0xff596d88, 0xffa7b9d2),
    FAST("急速", "急速充电", ChargeMode.FAST, 0xff2455a1, 0xffa5c7ff),
    REDUCED("降速", "温控降速", null, 0xff9a5a18, 0xffeab378),
    OVER_TARGET("超目标", "电流持续超目标", null, 0xffad4741, 0xfff3a5a0),
    PAUSED("暂停", "暂停充电", null, 0xff934d78, 0xffe8a5cc),
    FULL("充满", "已充满", null, 0xff678129, 0xffbad478),
    UNKNOWN("未知", "实际模式未知", null, 0xff6b7280, 0xff9b9da4);

    final String label;
    private final String title;
    private final ChargeMode matchingMode;
    private final int lightColor;
    private final int darkColor;

    ChargingHistoryStage(String label, String title, ChargeMode matchingMode, int lightColor, int darkColor) {
        this.label = label;
        this.title = title;
        this.matchingMode = matchingMode;
        this.lightColor = lightColor;
        this.darkColor = darkColor;
    }

    static ChargingHistoryStage from(ChargingHistory.Sample sample) {
        if (("slow".equals(sample.state) || "reduced".equals(sample.state))
                && "slow_current_above_target".equals(sample.reason)) {
            return OVER_TARGET;
        }
        switch (sample.state) {
            case "slow":
                return "slow_gear_fallback".equals(sample.reason) ? LOW_GEAR : SLOW;
            case "stock": return STOCK;
            case "fast": return FAST;
            case "reduced": return REDUCED;
            case "paused": return PAUSED;
            case "full": return FULL;
            default: return UNKNOWN;
        }
    }

    String describe(ChargingHistory.Sample sample) {
        ChargeMode chosen = ChargeMode.fromKey(sample.mode);
        String actual = this == STOCK && chosen != null && chosen != ChargeMode.STOCK ? "原厂接管" : title;
        String detail;
        switch (sample.reason) {
            case "slow_gear_fallback": detail = "电流上限未确认"; break;
            case "slow_current_above_target": detail = this == OVER_TARGET ? "" : "电流持续超目标"; break;
            case "charge_limit": detail = this == PAUSED ? "已达电量上限" : ""; break;
            case "driver_changed": detail = "驱动改档"; break;
            case "current_limit_unconfirmed": detail = "限流未确认"; break;
            default: detail = "conflict".equals(sample.state) ? "充电模块冲突" : "";
        }
        String result = detail.isEmpty() ? actual : actual + " · " + detail;
        if (chosen == null || chosen == matchingMode) {
            return result;
        }
        String selected = chosen == ChargeMode.SLOW ? "慢充"
                : chosen == ChargeMode.FAST ? "急速" : "原厂";
        return result + " · 已选" + selected;
    }

    int color(boolean dark) {
        return dark ? darkColor : lightColor;
    }
}
