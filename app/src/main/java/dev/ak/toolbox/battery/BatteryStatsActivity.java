package dev.ak.toolbox.battery;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.ak.toolbox.R;
import dev.ak.toolbox.charge.ChargingHistoryPanel;

public final class BatteryStatsActivity extends Activity {
    public static final String EXTRA_TAB = "tab";
    public static final int TAB_DISCHARGE = 0;
    public static final int TAB_CHARGING = 1;
    private static final int REQ_POST_NOTIFICATIONS = 201;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AK-battery-ui");
        t.setDaemon(true);
        return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ConcurrentHashMap<String, Drawable> iconCache = new ConcurrentHashMap<>();

    private boolean dark;
    private int bgColor, surfaceColor, inkColor, mutedColor, accentColor, onAccentColor;
    private int lineColor, dividerColor, selectionColor, selectionLineColor, rippleColor, switchOffColor;
    private int successColor;

    private int activeTab = TAB_DISCHARGE;
    private long selectedCycleId = -1;
    private List<BatteryStatsStore.Cycle> cycles = Collections.emptyList();
    private List<BatteryStatsStore.Sample> chartSamples = Collections.emptyList();
    private int selectedSampleIndex = -1;

    private boolean updatingControls;
    private boolean pendingStartAfterPermission;
    private boolean visible;

    private TextView tabDischargeBtn;
    private TextView tabChargingBtn;
    private ImageButton refreshBtn;
    private View dischargeContainer;
    private ChargingHistoryPanel chargingPanel;

    // Live meter card
    private View liveDot;
    private TextView liveStateText;
    private TextView liveFgText;
    private TextView livePrimaryLabel;
    private TextView livePrimaryValue;
    private TextView liveTempValue;
    private TextView liveVoltValue;

    // Controls card
    private Switch monitorSwitch;
    private TextView unitCurrentBtn;
    private TextView unitPowerBtn;
    private View usagePermissionRow;

    // Cycle & Screen On/Off summary
    private LinearLayout cyclePickerRow;
    private TextView cycleTitleText;
    private TextView cycleSubText;
    private ImageView cycleArrowIcon;
    private TextView screenOnDuration;
    private TextView screenOnDrain;
    private TextView screenOnAvg;
    private TextView screenOffDuration;
    private TextView screenOffDrain;
    private TextView screenOffAvg;

    // Charts
    private LinearLayout chartCard;
    private DischargeChartView levelChart;
    private DischargeChartView electricalChart;
    private DischargeChartView tempChart;
    private TextView chartReadoutText;

    // App ranking
    private LinearLayout appRankList;
    private TextView appRankEmpty;

    private ForegroundAppDetector localDetector;
    private final BatteryMonitorService.Listener liveListener = this::onLiveSnapshot;
    private final Runnable localPoll = new Runnable() {
        @Override
        public void run() {
            if (!visible || activeTab != TAB_DISCHARGE) {
                return;
            }
            if (!BatteryMonitorService.isRunning()) {
                worker.execute(() -> {
                    BatteryMetrics.Reading reading = BatteryMetrics.read(BatteryStatsActivity.this, null);
                    ForegroundAppDetector.ForegroundApp fg = localDetector.detect();
                    main.post(() -> {
                        if (visible) {
                            renderLive(reading, fg);
                        }
                    });
                });
            }
            main.postDelayed(this, 2000);
        }
    };

    public static Intent createIntent(Context context, int tab) {
        return new Intent(context, BatteryStatsActivity.class).putExtra(EXTRA_TAB, tab);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        localDetector = new ForegroundAppDetector(this);
        initPalette();
        if (savedInstanceState != null) {
            activeTab = savedInstanceState.getInt(EXTRA_TAB, TAB_DISCHARGE);
            selectedCycleId = savedInstanceState.getLong("selected_cycle_id", -1);
        } else {
            activeTab = getIntent().getIntExtra(EXTRA_TAB, TAB_DISCHARGE);
        }
        setContentView(buildRoot(savedInstanceState));
        applyTab(activeTab);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.hasExtra(EXTRA_TAB)) {
            applyTab(intent.getIntExtra(EXTRA_TAB, TAB_DISCHARGE));
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        syncControls();
        BatteryMonitorService.addListener(liveListener);
        if (activeTab == TAB_DISCHARGE) {
            loadDischargeData();
            main.post(localPoll);
        } else if (chargingPanel != null) {
            chargingPanel.setActive(true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncControls();
        updateUsagePermissionVisibility();
    }

    @Override
    protected void onStop() {
        visible = false;
        main.removeCallbacks(localPoll);
        BatteryMonitorService.removeListener(liveListener);
        if (chargingPanel != null) {
            chargingPanel.setActive(false);
        }
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(EXTRA_TAB, activeTab);
        outState.putLong("selected_cycle_id", selectedCycleId);
        if (chargingPanel != null) {
            chargingPanel.saveState(outState);
        }
    }

    @Override
    protected void onDestroy() {
        if (chargingPanel != null) {
            chargingPanel.destroy();
        }
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted && pendingStartAfterPermission) {
                pendingStartAfterPermission = false;
                startMonitorInternal();
            } else {
                pendingStartAfterPermission = false;
                syncControls();
                Toast.makeText(this, "需要通知权限才能显示常驻状态通知", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void initPalette() {
        dark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        bgColor = getColor(R.color.toolbox_background);
        surfaceColor = getColor(R.color.toolbox_surface);
        inkColor = getColor(R.color.toolbox_text);
        mutedColor = getColor(R.color.toolbox_muted);
        accentColor = getColor(R.color.toolbox_accent);
        onAccentColor = getColor(R.color.toolbox_on_accent);
        lineColor = getColor(R.color.toolbox_border);
        dividerColor = getColor(R.color.toolbox_divider);
        selectionColor = getColor(R.color.toolbox_soft);
        selectionLineColor = accentColor;
        rippleColor = dark ? 0x2691ADFF : 0x1A2253CB;
        switchOffColor = getColor(R.color.toolbox_switch_off);
        successColor = getColor(R.color.toolbox_success);
    }

    private View buildRoot(Bundle savedState) {
        LinearLayout page = col();
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        page.setBackgroundColor(bgColor);
        if (Build.VERSION.SDK_INT >= 30) {
            page.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        int pageWidth = getResources().getConfiguration().screenWidthDp >= 680 ? dp(660) : -1;

        // Header matching MainActivity / ScreenTimeFilterActivity / SettingsActivity
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(12), dp(20), dp(8));

        BackButton back = new BackButton(this);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        backLp.setMarginEnd(dp(10));
        back.setOnClickListener(v -> finish());
        header.addView(back, backLp);

        TextView title = txt("电量统计", 23, inkColor);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        refreshBtn = iconButton(R.drawable.ic_refresh, "刷新");
        refreshBtn.setOnClickListener(v -> {
            if (activeTab == TAB_DISCHARGE) {
                loadDischargeData();
            } else if (chargingPanel != null) {
                chargingPanel.reload();
            }
        });
        header.addView(refreshBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));
        page.addView(header, new LinearLayout.LayoutParams(pageWidth, -2));

        // Segmented Tabs
        LinearLayout tabsWrap = new LinearLayout(this);
        tabsWrap.setPadding(dp(20), dp(4), dp(20), dp(8));
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabs.setBackground(outlined(surfaceColor, lineColor, 15));
        tabDischargeBtn = buildTabButton("耗电统计", TAB_DISCHARGE);
        tabChargingBtn = buildTabButton("充电曲线", TAB_CHARGING);
        tabs.addView(tabDischargeBtn, new LinearLayout.LayoutParams(0, dp(36), 1));
        tabs.addView(tabChargingBtn, new LinearLayout.LayoutParams(0, dp(36), 1));
        tabsWrap.addView(tabs, new LinearLayout.LayoutParams(-1, -2));
        page.addView(tabsWrap, new LinearLayout.LayoutParams(pageWidth, -2));

        // Tab content host
        FrameLayout host = new FrameLayout(this);
        dischargeContainer = buildDischargeTab();
        host.addView(dischargeContainer, new FrameLayout.LayoutParams(-1, -1));

        chargingPanel = new ChargingHistoryPanel(this, savedState, busy -> {
            if (activeTab == TAB_CHARGING && refreshBtn != null) {
                refreshBtn.setEnabled(!busy);
            }
        });
        View chargeView = chargingPanel.getView();
        chargeView.setVisibility(View.GONE);
        host.addView(chargeView, new FrameLayout.LayoutParams(-1, -1));

        page.addView(host, new LinearLayout.LayoutParams(pageWidth, 0, 1));
        return page;
    }

    private TextView buildTabButton(String label, int tabIndex) {
        TextView btn = txt(label, 14, mutedColor);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btn.setOnClickListener(v -> applyTab(tabIndex));
        return btn;
    }

    private void applyTab(int tabIndex) {
        activeTab = tabIndex == TAB_CHARGING ? TAB_CHARGING : TAB_DISCHARGE;
        styleTabButton(tabDischargeBtn, activeTab == TAB_DISCHARGE);
        styleTabButton(tabChargingBtn, activeTab == TAB_CHARGING);
        dischargeContainer.setVisibility(activeTab == TAB_DISCHARGE ? View.VISIBLE : View.GONE);
        if (chargingPanel != null) {
            chargingPanel.getView().setVisibility(activeTab == TAB_CHARGING ? View.VISIBLE : View.GONE);
            chargingPanel.setActive(visible && activeTab == TAB_CHARGING);
        }
        main.removeCallbacks(localPoll);
        if (visible && activeTab == TAB_DISCHARGE) {
            refreshBtn.setEnabled(true);
            loadDischargeData();
            main.post(localPoll);
        }
    }

    private void styleTabButton(TextView btn, boolean selected) {
        btn.setTextColor(selected ? accentColor : mutedColor);
        btn.setBackground(selected ? outlined(selectionColor, selectionLineColor, 11) : null);
    }

    private View buildDischargeTab() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = col();
        content.setPadding(dp(20), dp(4), dp(20), dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        // 1. Live Dashboard Card (unified pure surface card matching SettingsActivity & MainActivity)
        LinearLayout meter = card();
        meter.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout stateRow = new LinearLayout(this);
        stateRow.setGravity(Gravity.CENTER_VERTICAL);
        liveDot = new View(this);
        liveDot.setBackground(rounded(successColor, 4));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.setMarginEnd(dp(7));
        stateRow.addView(liveDot, dotLp);
        liveStateText = txt("读取中", 13, successColor);
        liveStateText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        stateRow.addView(liveStateText, new LinearLayout.LayoutParams(0, -2, 1));
        meter.addView(stateRow, new LinearLayout.LayoutParams(-1, -2));

        liveFgText = txt("等待前台进程", 12, mutedColor);
        liveFgText.setSingleLine(true);
        liveFgText.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams fgLp = new LinearLayout.LayoutParams(-1, -2);
        fgLp.topMargin = dp(4);
        meter.addView(liveFgText, fgLp);

        livePrimaryLabel = txt("电池电流 (mA)", 12, mutedColor);
        LinearLayout.LayoutParams pLabelLp = new LinearLayout.LayoutParams(-1, -2);
        pLabelLp.topMargin = dp(12);
        meter.addView(livePrimaryLabel, pLabelLp);

        livePrimaryValue = txt("—", 36, inkColor);
        livePrimaryValue.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        livePrimaryValue.setFontFeatureSettings("tnum");
        livePrimaryValue.setIncludeFontPadding(false);
        meter.addView(livePrimaryValue, new LinearLayout.LayoutParams(-1, -2));

        View rule = new View(this);
        rule.setBackgroundColor(dividerColor);
        LinearLayout.LayoutParams ruleLp = new LinearLayout.LayoutParams(-1, dp(1));
        ruleLp.topMargin = dp(12);
        meter.addView(rule, ruleLp);

        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setPadding(0, dp(12), 0, 0);
        liveTempValue = meterSubMetric(subRow, "电池温度 (°C)");
        View vRule = new View(this);
        vRule.setBackgroundColor(dividerColor);
        LinearLayout.LayoutParams vRuleLp = new LinearLayout.LayoutParams(dp(1), -1);
        vRuleLp.setMarginStart(dp(12));
        vRuleLp.setMarginEnd(dp(14));
        subRow.addView(vRule, vRuleLp);
        liveVoltValue = meterSubMetric(subRow, "电池电压 (V)");
        meter.addView(subRow, new LinearLayout.LayoutParams(-1, -2));

        content.addView(meter, new LinearLayout.LayoutParams(-1, -2));

        // 2. Notification & Unit Control Card
        LinearLayout controlCard = card();
        LinearLayout monitorRow = new LinearLayout(this);
        monitorRow.setGravity(Gravity.CENTER_VERTICAL);
        monitorRow.setPadding(dp(16), dp(10), dp(16), dp(10));
        monitorRow.setMinimumHeight(dp(50));
        TextView monitorLabel = txt("常驻状态通知与统计", 15, inkColor);
        monitorLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        monitorRow.addView(monitorLabel, new LinearLayout.LayoutParams(0, -2, 1));
        monitorSwitch = buildSwitch();
        monitorSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (updatingControls) return;
            handleMonitorToggle(isChecked);
        });
        monitorRow.addView(monitorSwitch, new LinearLayout.LayoutParams(dp(48), dp(32)));
        monitorRow.setOnClickListener(v -> monitorSwitch.performClick());
        controlCard.addView(monitorRow, new LinearLayout.LayoutParams(-1, -2));

        addDivider(controlCard);

        LinearLayout unitRow = new LinearLayout(this);
        unitRow.setGravity(Gravity.CENTER_VERTICAL);
        unitRow.setPadding(dp(16), dp(10), dp(14), dp(10));
        unitRow.setMinimumHeight(dp(50));
        TextView unitLabel = txt("显示指标", 15, inkColor);
        unitLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        unitRow.addView(unitLabel, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout unitSegment = new LinearLayout(this);
        unitSegment.setPadding(dp(3), dp(3), dp(3), dp(3));
        unitSegment.setBackground(outlined(bgColor, lineColor, 10));
        unitCurrentBtn = buildUnitOption("电流 mA", BatteryPrefs.UNIT_CURRENT);
        unitPowerBtn = buildUnitOption("功率 W", BatteryPrefs.UNIT_POWER);
        unitSegment.addView(unitCurrentBtn, new LinearLayout.LayoutParams(dp(72), dp(30)));
        unitSegment.addView(unitPowerBtn, new LinearLayout.LayoutParams(dp(72), dp(30)));
        unitRow.addView(unitSegment, new LinearLayout.LayoutParams(-2, -2));
        controlCard.addView(unitRow, new LinearLayout.LayoutParams(-1, -2));

        usagePermissionRow = buildUsagePermissionRow();
        usagePermissionRow.setVisibility(View.GONE);
        controlCard.addView(usagePermissionRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(-1, -2);
        ctrlLp.topMargin = dp(14);
        content.addView(controlCard, ctrlLp);

        // 3. Cycle Picker + Reset Row (flat, zero shadow, structured 2-line hierarchy)
        LinearLayout cycleBar = new LinearLayout(this);
        cycleBar.setOrientation(LinearLayout.HORIZONTAL);
        cycleBar.setGravity(Gravity.CENTER_VERTICAL);

        cyclePickerRow = new LinearLayout(this);
        cyclePickerRow.setOrientation(LinearLayout.HORIZONTAL);
        cyclePickerRow.setGravity(Gravity.CENTER_VERTICAL);
        cyclePickerRow.setMinimumHeight(dp(54));
        cyclePickerRow.setPadding(dp(14), dp(9), dp(12), dp(9));
        cyclePickerRow.setBackground(touchCard());
        cyclePickerRow.setClickable(true);
        cyclePickerRow.setFocusable(true);
        cyclePickerRow.setOnClickListener(v -> showCyclePicker());

        LinearLayout cycleTextCol = col();
        cycleTitleText = txt("本次周期", 14, inkColor);
        cycleTitleText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        cycleTitleText.setSingleLine(true);
        cycleTitleText.setEllipsize(TextUtils.TruncateAt.END);
        cycleTitleText.setFontFeatureSettings("tnum");
        cycleTextCol.addView(cycleTitleText, new LinearLayout.LayoutParams(-1, -2));

        cycleSubText = txt("—", 12, mutedColor);
        cycleSubText.setSingleLine(true);
        cycleSubText.setEllipsize(TextUtils.TruncateAt.END);
        cycleSubText.setFontFeatureSettings("tnum");
        cycleTextCol.addView(cycleSubText, topMargin(2));
        cyclePickerRow.addView(cycleTextCol, new LinearLayout.LayoutParams(0, -2, 1));

        cycleArrowIcon = new ImageView(this);
        cycleArrowIcon.setImageResource(R.drawable.ic_history_dropdown);
        cycleArrowIcon.setImageTintList(ColorStateList.valueOf(mutedColor));
        cycleArrowIcon.setVisibility(View.GONE);
        LinearLayout.LayoutParams arrowLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        arrowLp.setMarginStart(dp(6));
        cyclePickerRow.addView(cycleArrowIcon, arrowLp);

        cycleBar.addView(cyclePickerRow, new LinearLayout.LayoutParams(0, -2, 1));

        TextView resetBtn = txt("重置", 14, accentColor);
        resetBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        resetBtn.setGravity(Gravity.CENTER);
        resetBtn.setPadding(dp(16), 0, dp(16), 0);
        resetBtn.setMinWidth(dp(64));
        resetBtn.setBackground(touchCard());
        resetBtn.setClickable(true);
        resetBtn.setFocusable(true);
        resetBtn.setOnClickListener(v -> confirmResetCycle());
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(-2, -1);
        resetLp.setMarginStart(dp(8));
        cycleBar.addView(resetBtn, resetLp);

        LinearLayout.LayoutParams cycleLp = new LinearLayout.LayoutParams(-1, -2);
        cycleLp.topMargin = dp(16);
        content.addView(cycleBar, cycleLp);

        // 4. Screen On / Off Summary Card
        LinearLayout screenCard = card();
        LinearLayout split = new LinearLayout(this);
        split.setOrientation(LinearLayout.HORIZONTAL);
        split.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout onCol = col();
        onCol.addView(txt("亮屏", 13, mutedColor));
        screenOnDuration = txt("0秒", 20, inkColor);
        screenOnDuration.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        screenOnDuration.setFontFeatureSettings("tnum");
        onCol.addView(screenOnDuration, topMargin(4));
        screenOnDrain = txt("0 mAh", 13, inkColor);
        screenOnDrain.setFontFeatureSettings("tnum");
        onCol.addView(screenOnDrain, topMargin(4));
        screenOnAvg = txt("均 —", 12, mutedColor);
        screenOnAvg.setFontFeatureSettings("tnum");
        onCol.addView(screenOnAvg, topMargin(2));
        split.addView(onCol, new LinearLayout.LayoutParams(0, -2, 1));

        View vDiv = new View(this);
        vDiv.setBackgroundColor(lineColor);
        LinearLayout.LayoutParams vDivLp = new LinearLayout.LayoutParams(dp(1), -1);
        vDivLp.setMarginStart(dp(12));
        vDivLp.setMarginEnd(dp(12));
        split.addView(vDiv, vDivLp);

        LinearLayout offCol = col();
        offCol.addView(txt("息屏", 13, mutedColor));
        screenOffDuration = txt("0秒", 20, inkColor);
        screenOffDuration.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        screenOffDuration.setFontFeatureSettings("tnum");
        offCol.addView(screenOffDuration, topMargin(4));
        screenOffDrain = txt("0 mAh", 13, inkColor);
        screenOffDrain.setFontFeatureSettings("tnum");
        offCol.addView(screenOffDrain, topMargin(4));
        screenOffAvg = txt("均 —", 12, mutedColor);
        screenOffAvg.setFontFeatureSettings("tnum");
        offCol.addView(screenOffAvg, topMargin(2));
        split.addView(offCol, new LinearLayout.LayoutParams(0, -2, 1));

        screenCard.addView(split, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams screenCardLp = new LinearLayout.LayoutParams(-1, -2);
        screenCardLp.topMargin = dp(10);
        content.addView(screenCard, screenCardLp);

        // 5. Timeline Charts Card
        chartCard = card();
        chartCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        levelChart = new DischargeChartView(this, DischargeChartView.Metric.LEVEL, dark,
                inkColor, mutedColor, lineColor, accentColor, surfaceColor, this::onChartSampleSelected);
        electricalChart = new DischargeChartView(this, DischargeChartView.Metric.ELECTRICAL, dark,
                inkColor, mutedColor, lineColor, accentColor, surfaceColor, this::onChartSampleSelected);
        tempChart = new DischargeChartView(this, DischargeChartView.Metric.TEMPERATURE, dark,
                inkColor, mutedColor, lineColor, accentColor, surfaceColor, this::onChartSampleSelected);
        chartCard.addView(levelChart, new LinearLayout.LayoutParams(-1, -2));
        chartCard.addView(electricalChart, topMargin(8));
        chartCard.addView(tempChart, topMargin(8));

        chartReadoutText = txt("暂无采样曲线", 12, mutedColor);
        chartReadoutText.setSingleLine(true);
        chartReadoutText.setEllipsize(TextUtils.TruncateAt.END);
        chartCard.addView(chartReadoutText, topMargin(8));

        LinearLayout.LayoutParams chartCardLp = new LinearLayout.LayoutParams(-1, -2);
        chartCardLp.topMargin = dp(12);
        content.addView(chartCard, chartCardLp);

        // 6. App Power Ranking Card
        TextView rankTitle = txt("应用耗电排行", 14, inkColor);
        rankTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        LinearLayout.LayoutParams rtLp = new LinearLayout.LayoutParams(-1, -2);
        rtLp.topMargin = dp(18);
        rtLp.bottomMargin = dp(8);
        rtLp.setMarginStart(dp(4));
        content.addView(rankTitle, rtLp);

        LinearLayout rankCard = card();
        appRankList = col();
        rankCard.addView(appRankList, new LinearLayout.LayoutParams(-1, -2));
        appRankEmpty = txt("开启常驻统计后自动记录各前台应用耗电", 13, mutedColor);
        appRankEmpty.setPadding(dp(16), dp(18), dp(16), dp(18));
        rankCard.addView(appRankEmpty, new LinearLayout.LayoutParams(-1, -2));
        content.addView(rankCard, new LinearLayout.LayoutParams(-1, -2));

        return scroll;
    }

    private View buildUsagePermissionRow() {
        LinearLayout wrap = col();
        addDivider(wrap);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(10), dp(14), dp(10));
        TextView label = txt("授予使用情况权限以识别前台进程", 13, accentColor);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        TextView arrow = txt("去开启 ›", 13, accentColor);
        row.addView(arrow, new LinearLayout.LayoutParams(-2, -2));
        row.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
            } catch (RuntimeException ignored) {
                Toast.makeText(this, "请在系统设置中开启“使用情况访问权限”", Toast.LENGTH_SHORT).show();
            }
        });
        wrap.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return wrap;
    }

    private TextView buildUnitOption(String label, String unit) {
        TextView btn = txt(label, 12, mutedColor);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btn.setOnClickListener(v -> {
            BatteryPrefs.setDisplayUnit(this, unit);
            BatteryMonitorService.notifyUnitChanged(this);
            syncControls();
            BatteryMonitorService.LiveSnapshot snap = BatteryMonitorService.latest();
            if (snap != null) {
                renderLive(snap.reading, snap.foregroundApp);
            }
            loadDischargeData();
        });
        return btn;
    }

    private TextView meterSubMetric(LinearLayout row, String label) {
        LinearLayout cell = col();
        cell.addView(txt(label, 12, mutedColor));
        TextView value = txt("—", 19, inkColor);
        value.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        value.setFontFeatureSettings("tnum");
        cell.addView(value, topMargin(3));
        row.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
        return value;
    }

    private void syncControls() {
        updatingControls = true;
        boolean enabled = BatteryPrefs.isMonitorEnabled(this);
        if (monitorSwitch != null) {
            monitorSwitch.setChecked(enabled);
        }
        boolean powerMode = BatteryPrefs.isPowerMode(this);
        if (unitCurrentBtn != null && unitPowerBtn != null) {
            styleUnitOption(unitCurrentBtn, !powerMode);
            styleUnitOption(unitPowerBtn, powerMode);
        }
        if (livePrimaryLabel != null) {
            livePrimaryLabel.setText(powerMode ? "实时功率 (W)" : "电池电流 (mA)");
        }
        if (electricalChart != null) {
            electricalChart.setPowerMode(powerMode);
        }
        updatingControls = false;
    }

    private void styleUnitOption(TextView btn, boolean selected) {
        btn.setTextColor(selected ? accentColor : mutedColor);
        btn.setBackground(selected ? outlined(surfaceColor, selectionLineColor, 8) : null);
    }

    private void updateUsagePermissionVisibility() {
        if (usagePermissionRow == null) {
            return;
        }
        if (ForegroundAppDetector.hasUsageStatsPermission(this)) {
            usagePermissionRow.setVisibility(View.GONE);
            return;
        }
        worker.execute(() -> {
            boolean granted = localDetector.ensureUsagePermissionWithRoot();
            main.post(() -> {
                if (usagePermissionRow != null) {
                    usagePermissionRow.setVisibility(granted ? View.GONE : View.VISIBLE);
                }
            });
        });
    }

    private void handleMonitorToggle(boolean enable) {
        if (!enable) {
            BatteryMonitorService.stop(this);
            syncControls();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingStartAfterPermission = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
            return;
        }
        startMonitorInternal();
    }

    private void startMonitorInternal() {
        BatteryMonitorService.start(this);
        syncControls();
        updateUsagePermissionVisibility();
        main.postDelayed(this::loadDischargeData, 900);
    }

    private void onLiveSnapshot(BatteryMonitorService.LiveSnapshot snapshot) {
        if (!visible || snapshot == null) {
            return;
        }
        renderLive(snapshot.reading, snapshot.foregroundApp);
    }

    private void renderLive(BatteryMetrics.Reading reading, ForegroundAppDetector.ForegroundApp fg) {
        if (reading == null) {
            return;
        }
        boolean powerMode = BatteryPrefs.isPowerMode(this);
        String state;
        int dotColor;
        if (reading.full) {
            state = "已充满";
            dotColor = successColor;
        } else if (reading.charging) {
            state = "充电中";
            dotColor = accentColor;
        } else {
            state = "放电中";
            dotColor = successColor;
        }
        liveDot.setBackground(rounded(dotColor, 4));
        liveStateText.setText(state + (reading.level >= 0 ? " · " + reading.level + "%" : ""));
        liveFgText.setText(fg == null ? "等待前台进程" : fg.displayText());
        livePrimaryLabel.setText(powerMode ? "实时功率 (W)" : "电池电流 (mA)");
        if (!reading.hasCurrent) {
            livePrimaryValue.setText("—");
        } else {
            livePrimaryValue.setText(powerMode
                    ? BatteryMetrics.formatPowerNumber(reading.powerW)
                    : BatteryMetrics.formatCurrentNumber(reading.currentMa));
        }
        liveTempValue.setText(BatteryMetrics.formatTempNumber(reading.temperatureDeciC));
        liveVoltValue.setText(BatteryMetrics.formatVoltageNumber(reading.voltageMv));
    }

    private void loadDischargeData() {
        Context app = getApplicationContext();
        long wantedId = selectedCycleId;
        worker.execute(() -> {
            if (BatteryPrefs.isMonitorEnabled(app) && !BatteryMonitorService.isDaemonManaged()) {
                BatteryBackend.ensureReady(app);
            }
            BatteryBackend.Snapshot daemonSnap = BatteryBackend.loadSnapshot(app, wantedId);
            final List<BatteryStatsStore.Cycle> loadedCycles;
            final BatteryStatsStore.Cycle target;
            final List<BatteryStatsStore.Sample> samples;
            final List<BatteryStatsStore.AppStat> apps;
            if (daemonSnap != null) {
                loadedCycles = daemonSnap.cycles;
                target = daemonSnap.selectedCycle;
                samples = daemonSnap.samples;
                apps = daemonSnap.apps;
            } else {
                BatteryStatsStore store = BatteryStatsStore.get(app);
                loadedCycles = store.listCycles();
                target = resolveCycle(loadedCycles, wantedId);
                samples = target == null ? Collections.emptyList() : store.loadSamples(target.id);
                apps = target == null ? Collections.emptyList() : store.loadAppStats(target.id);
            }
            main.post(() -> {
                if (!visible) return;
                renderDischargeData(loadedCycles, target, samples, apps);
            });
        });
    }

    private static BatteryStatsStore.Cycle resolveCycle(List<BatteryStatsStore.Cycle> list, long wantedId) {
        for (BatteryStatsStore.Cycle c : list) {
            if (c.id == wantedId) {
                return c;
            }
        }
        return list.isEmpty() ? null : list.get(0);
    }

    private void renderDischargeData(List<BatteryStatsStore.Cycle> loadedCycles,
                                     BatteryStatsStore.Cycle cycle,
                                     List<BatteryStatsStore.Sample> samples,
                                     List<BatteryStatsStore.AppStat> apps) {
        cycles = loadedCycles;
        selectedCycleId = cycle == null ? -1 : cycle.id;
        boolean powerMode = BatteryPrefs.isPowerMode(this);

        if (cycle == null) {
            cycleTitleText.setText("暂无统计周期");
            cycleSubText.setText("开启常驻统计后自动记录");
            cycleArrowIcon.setVisibility(View.GONE);
            cyclePickerRow.setEnabled(false);
            screenOnDuration.setText("0秒");
            screenOnDrain.setText("0 mAh");
            screenOnAvg.setText("均 —");
            screenOffDuration.setText("0秒");
            screenOffDrain.setText("0 mAh");
            screenOffAvg.setText("均 —");
        } else {
            long nowMs = System.currentTimeMillis();
            String prefix = cycle.active ? "本次周期" : "历史周期";
            cycleTitleText.setText(prefix + " · " + formatCycleStart(cycle.startedAtMs));
            cycleSubText.setText(cycle.startLevel + "% → " + cycle.endLevel + "%  ·  总计 "
                    + BatteryMetrics.formatShortDuration(cycle.durationMs(nowMs)));
            boolean selectable = cycles.size() > 1;
            cycleArrowIcon.setVisibility(selectable ? View.VISIBLE : View.GONE);
            cyclePickerRow.setEnabled(selectable);

            screenOnDuration.setText(BatteryMetrics.formatDuration(cycle.screenOnMs));
            screenOnDrain.setText(formatDrain(cycle.screenOnDrop, cycle.screenOnMah));
            screenOnAvg.setText("均 " + formatAvg(cycle.avgScreenOnMa(), cycle.avgScreenOnW(), powerMode));

            screenOffDuration.setText(BatteryMetrics.formatDuration(cycle.screenOffMs));
            screenOffDrain.setText(formatDrain(cycle.screenOffDrop, cycle.screenOffMah));
            screenOffAvg.setText("均 " + formatAvg(cycle.avgScreenOffMa(), cycle.avgScreenOffW(), powerMode));
        }

        chartSamples = samples;
        selectedSampleIndex = samples.isEmpty() ? -1 : samples.size() - 1;
        levelChart.setSamples(samples, selectedSampleIndex);
        electricalChart.setPowerMode(powerMode);
        electricalChart.setSamples(samples, selectedSampleIndex);
        tempChart.setSamples(samples, selectedSampleIndex);
        updateChartReadout();

        renderAppRanking(apps, powerMode);
    }

    private void onChartSampleSelected(int index) {
        if (index < 0 || index >= chartSamples.size()) {
            return;
        }
        selectedSampleIndex = index;
        levelChart.select(index);
        electricalChart.select(index);
        tempChart.select(index);
        updateChartReadout();
    }

    private void updateChartReadout() {
        if (selectedSampleIndex < 0 || selectedSampleIndex >= chartSamples.size()) {
            chartReadoutText.setText("暂无采样曲线");
            return;
        }
        BatteryStatsStore.Sample s = chartSamples.get(selectedSampleIndex);
        DateFormat timeFmt = android.text.format.DateFormat.getTimeFormat(this);
        boolean powerMode = BatteryPrefs.isPowerMode(this);
        String elec = powerMode ? BatteryMetrics.formatPower(s.powerW()) : BatteryMetrics.formatCurrent(s.currentMa);
        String temp = s.tempDeci > 0 ? BatteryMetrics.formatTemp(s.tempDeci) : "—";
        String fg = !s.screenOn ? "息屏待机"
                : (TextUtils.isEmpty(s.packageName) ? "—" : localDetector.resolveLabel(s.packageName));
        chartReadoutText.setText(timeFmt.format(new Date(s.timestampMs))
                + "  ·  " + s.level + "%  ·  " + elec + "  ·  " + temp + "  ·  " + fg);
    }

    private void renderAppRanking(List<BatteryStatsStore.AppStat> apps, boolean powerMode) {
        appRankList.removeAllViews();
        if (apps.isEmpty()) {
            appRankEmpty.setVisibility(View.VISIBLE);
            return;
        }
        appRankEmpty.setVisibility(View.GONE);
        double totalMah = 0;
        double maxMah = 0;
        for (BatteryStatsStore.AppStat app : apps) {
            totalMah += Math.max(0, app.mahUsed);
            maxMah = Math.max(maxMah, app.mahUsed);
        }
        PackageManager pm = getPackageManager();
        for (int i = 0; i < apps.size(); i++) {
            BatteryStatsStore.AppStat stat = apps.get(i);
            if (i > 0) {
                addDivider(appRankList);
            }
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));

            ImageView iconView = new ImageView(this);
            iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            Drawable icon = loadAppIcon(pm, stat.packageName);
            if (icon != null) {
                iconView.setImageDrawable(icon);
            } else {
                iconView.setImageResource(R.drawable.ic_charge);
            }
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(36), dp(36));
            iconLp.setMarginEnd(dp(12));
            row.addView(iconView, iconLp);

            LinearLayout body = col();

            LinearLayout topLine = new LinearLayout(this);
            topLine.setGravity(Gravity.CENTER_VERTICAL);
            TextView nameView = txt(stat.appLabel, 14, inkColor);
            nameView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            topLine.addView(nameView, new LinearLayout.LayoutParams(0, -2, 1));

            String share = totalMah > 0.1
                    ? String.format(Locale.SIMPLIFIED_CHINESE, "%.1f%% · %.0f mAh",
                            stat.mahUsed * 100.0 / totalMah, stat.mahUsed)
                    : String.format(Locale.SIMPLIFIED_CHINESE, "%.0f mAh", stat.mahUsed);
            TextView mahView = txt(share, 13, accentColor);
            mahView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            mahView.setFontFeatureSettings("tnum");
            topLine.addView(mahView, new LinearLayout.LayoutParams(-2, -2));
            body.addView(topLine, new LinearLayout.LayoutParams(-1, -2));

            TextView pkgView = txt(stat.packageName, 11, mutedColor);
            pkgView.setSingleLine(true);
            pkgView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            body.addView(pkgView, topMargin(1));

            // Compact bar
            FrameLayout barTrack = new FrameLayout(this);
            barTrack.setBackground(rounded(lineColor, 3));
            float fraction = maxMah > 0.01 ? (float) Math.max(0.03, Math.min(1.0, stat.mahUsed / maxMah)) : 0.05f;
            LinearLayout barSplit = new LinearLayout(this);
            barSplit.setOrientation(LinearLayout.HORIZONTAL);
            View barFill = new View(this);
            barFill.setBackground(rounded(accentColor, 3));
            barSplit.addView(barFill, new LinearLayout.LayoutParams(0, dp(4), fraction));
            barSplit.addView(new View(this), new LinearLayout.LayoutParams(0, dp(4), Math.max(0f, 1f - fraction)));
            barTrack.addView(barSplit, new FrameLayout.LayoutParams(-1, dp(4)));
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, dp(4));
            barLp.topMargin = dp(6);
            body.addView(barTrack, barLp);

            String avgMetric = powerMode
                    ? String.format(Locale.SIMPLIFIED_CHINESE, "-%.1f W", stat.avgPowerW())
                    : String.format(Locale.SIMPLIFIED_CHINESE, "-%,.0f mA", stat.avgCurrentMa());
            String tempPart = stat.maxTempDeci > 0
                    ? String.format(Locale.SIMPLIFIED_CHINESE, "  ·  均 %.1f°C / 峰 %.1f°C",
                            stat.avgTempDeci / 10.0, stat.maxTempDeci / 10.0)
                    : "";
            TextView detailView = txt(
                    BatteryMetrics.formatShortDuration(stat.foregroundMs) + "  ·  均 " + avgMetric + tempPart,
                    12, mutedColor);
            detailView.setFontFeatureSettings("tnum");
            body.addView(detailView, topMargin(4));

            row.addView(body, new LinearLayout.LayoutParams(0, -2, 1));
            appRankList.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private Drawable loadAppIcon(PackageManager pm, String packageName) {
        Drawable cached = iconCache.get(packageName);
        if (cached != null) {
            return cached;
        }
        try {
            Drawable icon = pm.getApplicationIcon(packageName);
            iconCache.put(packageName, icon);
            return icon;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return null;
        }
    }

    private void showCyclePicker() {
        if (cycles.size() < 2) {
            return;
        }
        new BatteryCyclePicker(this, dark, cycles, selectedCycleId, cycle -> {
            selectedCycleId = cycle.id;
            loadDischargeData();
        }).show();
    }

    private void confirmResetCycle() {
        new AlertDialog.Builder(this)
                .setTitle("重置当前周期")
                .setMessage("清空当前周期的耗电曲线与应用耗电排行，并从现在开始重新记录？")
                .setPositiveButton("重置", (dialog, which) -> {
                    selectedCycleId = -1;
                    BatteryMonitorService.requestResetCycle(this, () -> {
                        if (visible) {
                            loadDischargeData();
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static String formatCycleStart(long timestampMs) {
        Calendar now = Calendar.getInstance();
        Calendar target = Calendar.getInstance();
        target.setTimeInMillis(timestampMs);
        boolean sameDay = now.get(Calendar.YEAR) == target.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR);
        String pattern = sameDay ? "今天 HH:mm" : "M月d日 HH:mm";
        return new SimpleDateFormat(pattern, Locale.SIMPLIFIED_CHINESE).format(new Date(timestampMs));
    }

    private static String formatDrain(double dropPct, double mah) {
        int pct = (int) Math.round(dropPct);
        String mahStr = String.format(Locale.SIMPLIFIED_CHINESE, "%.0f mAh", mah);
        return pct > 0 ? "-" + pct + "% · " + mahStr : mahStr;
    }

    private static String formatAvg(double ma, double w, boolean powerMode) {
        if (ma < 1.0 && w < 0.05) {
            return "—";
        }
        return powerMode
                ? String.format(Locale.SIMPLIFIED_CHINESE, "-%.1f W", w)
                : String.format(Locale.SIMPLIFIED_CHINESE, "-%,.0f mA", ma);
    }

    private Switch buildSwitch() {
        int inset = dp(3);
        GradientDrawable thumb = rounded(Color.WHITE, 7);
        thumb.setSize(dp(14), dp(14));
        GradientDrawable track = rounded(Color.WHITE, 10);
        track.setSize(dp(38), dp(20));
        track.setPadding(inset, inset, inset, inset);

        Switch control = new Switch(this);
        control.setThumbDrawable(new InsetDrawable(thumb, 0, inset, 0, inset));
        control.setTrackDrawable(track);
        control.setThumbTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{onAccentColor, Color.WHITE}));
        control.setTrackTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{accentColor, switchOffColor}));
        control.setSwitchMinWidth(dp(38));
        control.setSplitTrack(false);
        control.setShowText(false);
        return control;
    }

    private ImageButton iconButton(int icon, String label) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(icon);
        button.setImageTintList(ColorStateList.valueOf(mutedColor));
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setPadding(dp(9), dp(9), dp(9), dp(9));
        button.setStateListAnimator(null);
        button.setElevation(0);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor),
                outlined(surfaceColor, lineColor, 12), null));
        button.setContentDescription(label);
        button.setTooltipText(label);
        return button;
    }

    private LinearLayout card() {
        LinearLayout c = col();
        c.setBackground(outlined(surfaceColor, lineColor, 15));
        return c;
    }

    private Drawable touchCard() {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor),
                outlined(surfaceColor, lineColor, 15), null);
    }

    private void addDivider(LinearLayout parent) {
        View line = new View(this);
        line.setBackgroundColor(dividerColor);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(1));
        lp.setMarginStart(dp(16));
        lp.setMarginEnd(dp(16));
        parent.addView(line, lp);
    }

    private LinearLayout col() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private TextView txt(String text, int sp, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        return tv;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable outlined(int fill, int stroke, int radiusDp) {
        GradientDrawable d = rounded(fill, radiusDp);
        d.setStroke(dp(1), stroke);
        return d;
    }

    private LinearLayout.LayoutParams topMargin(int marginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(marginDp);
        return lp;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private float dpf(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private final class BackButton extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        BackButton(Activity context) {
            super(context);
            bgPaint.setColor(selectionColor);
            bgPaint.setStyle(Paint.Style.FILL);
            arrowPaint.setColor(accentColor);
            arrowPaint.setStyle(Paint.Style.STROKE);
            arrowPaint.setStrokeWidth(dpf(2.2f));
            arrowPaint.setStrokeCap(Paint.Cap.ROUND);
            arrowPaint.setStrokeJoin(Paint.Join.ROUND);
            setClickable(true);
            setFocusable(true);
            setContentDescription("返回");
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f;
            float cy = h / 2f;
            float halfSize = dpf(18);
            float corner = dpf(12);
            canvas.drawRoundRect(cx - halfSize, cy - halfSize, cx + halfSize, cy + halfSize,
                    corner, corner, bgPaint);
            float arrowW = dpf(4f);
            float arrowH = dpf(6.5f);
            path.reset();
            path.moveTo(cx + arrowW * 0.5f, cy - arrowH);
            path.lineTo(cx - arrowW * 0.5f, cy);
            path.lineTo(cx + arrowW * 0.5f, cy + arrowH);
            canvas.drawPath(path, arrowPaint);
        }
    }
}
