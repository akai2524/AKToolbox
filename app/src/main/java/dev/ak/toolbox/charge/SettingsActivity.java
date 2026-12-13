package dev.ak.toolbox.charge;

import dev.ak.toolbox.R;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class SettingsActivity extends Activity {
    private static final int NOTIFICATION_PERMISSION = 9;
    private static final int WIRED_PLUG_TYPES = BatteryManager.BATTERY_PLUGGED_AC
            | BatteryManager.BATTERY_PLUGGED_USB;
    private static final long CURRENT_REFRESH_MS = 2000;
    private static final long STATUS_REFRESH_MS = 5000;
    private static final long MODE_REFRESH_MS = 750;
    private static final long MODE_CONFIRM_MS = 5000;
    private final ExecutorService batteryWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService moduleWorker = Executors.newSingleThreadExecutor();
    // Keep settings reads and writes in order across activity recreation.
    private static final ExecutorService SETTINGS_WORKER = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (pageVisible) {
                onBatteryChanged(intent);
            }
        }
    };
    private final CableReceiver.Listener cableListener = this::onCableChanged;
    private final SharedPreferences.OnSharedPreferenceChangeListener selectionListener = (prefs, key) -> {
        if (this.pageVisible && this.pendingMode == null) {
            showSessionSelection();
            this.nextActualStatusAt = 0;
        }
    };
    private final Runnable refreshCurrent = this::pollCurrent;
    private final Runnable checkMode = this::confirmModeSelection;
    private final Runnable modeConfirmationTimeout = () -> completeModeSwitch(null);
    private boolean pageVisible;
    private boolean currentReadPending;
    private Future<?> actualStatusRead;
    private long actualStatusRevision;
    private long nextActualStatusAt;
    private Future<?> modeConfirmation;
    private Intent batterySnapshot;
    private boolean cableConnected;
    private String cableSession = "";
    private long cableRevision;
    private boolean busy;
    private boolean configurationLoaded;
    private boolean openedNotificationSettings;
    private Palette palette;
    private TextView temperature;
    private TextView batteryCurrent;
    private TextView batteryVoltage;
    private TextView chargingState;
    private ProgressBar modeProgress;
    private View statusDot;
    private TextView message;
    private ImageButton refresh;
    private Button save;
    private Button allowNotifications;
    private final Map<ChargeMode, View> modeButtons = new EnumMap<>(ChargeMode.class);
    private String unsettledSession = "";
    private ChargeMode pendingMode;
    private String pendingModeRevision = "";
    private long pendingModeUntil;
    private EditText threshold1;
    private EditText threshold2;
    private EditText slowCurrent;
    private EditText reducedCurrent;
    private LinearLayout chargeLimitSetting;
    private EditText chargeLimit;
    private boolean supportsChargeLimit;
    private Bundle draft;

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        draft = savedState;
        palette = new Palette((getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
        setContentView(buildPage());
    }

    @Override
    protected void onStart() {
        super.onStart();
        pageVisible = true;
        CableReceiver.addListener(cableListener);
        ChargeNotifications.addSelectionListener(this, selectionListener);
        cableSession = ChargeNotifications.currentSession(this);
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent snapshot = Build.VERSION.SDK_INT >= 33
                ? registerReceiver(batteryReceiver, filter, Context.RECEIVER_EXPORTED)
                : registerReceiver(batteryReceiver, filter);
        batterySnapshot = snapshot;
        resetCableRefresh(!cableSession.isEmpty() || isWired(snapshot));
        // Check the module even on a warm return: a cable broadcast may have been missed.
        refreshStatus(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateNotificationButton();
        if (openedNotificationSettings) {
            openedNotificationSettings = false;
            ChargeNotifications.refreshNotification(this);
        }
    }

    @Override
    protected void onStop() {
        pageVisible = false;
        cableRevision++;
        main.removeCallbacks(refreshCurrent);
        cancelActualStatusRead();
        finishModeSwitch();
        CableReceiver.removeListener(cableListener);
        ChargeNotifications.removeSelectionListener(this, selectionListener);
        unregisterReceiver(batteryReceiver);
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (configurationLoaded) {
            state.putString("threshold1", fieldText(threshold1));
            state.putString("threshold2", fieldText(threshold2));
            state.putString("slow_ma", fieldText(slowCurrent));
            state.putString("reduced_ma", fieldText(reducedCurrent));
            if (supportsChargeLimit) {
                state.putString("charge_limit", fieldText(chargeLimit));
            }
        } else if (draft != null) {
            state.putAll(draft);
        }
    }

    @Override
    protected void onDestroy() {
        batteryWorker.shutdownNow();
        moduleWorker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == NOTIFICATION_PERMISSION) {
            updateNotificationButton();
            ChargeNotifications.refreshNotification(this);
        }
    }

    private ImageButton headerButton(int icon, String label) {
        ImageButton button = new ImageButton(this);
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setImageResource(icon);
        button.setImageTintList(ColorStateList.valueOf(palette.muted));
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setPadding(dp(14), dp(14), dp(14), dp(14));
        button.setBackground(new InsetDrawable(touchSurface(outlined(palette.surface, palette.line, 20)), dp(5)));
        return button;
    }

    private View buildPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        page.setBackgroundColor(palette.background);
        if (Build.VERSION.SDK_INT >= 30) {
            page.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, keyboard.bottom));
                return insets;
            });
        }

        Configuration configuration = getResources().getConfiguration();
        int pageWidth = configuration.screenWidthDp >= 680 ? dp(660) : -1;
        boolean stacked = configuration.screenWidthDp < 330 || configuration.fontScale >= 1.35f;

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(12), dp(18), dp(6));
        TextView title = text(getString(R.string.charge_settings_title), 28, palette.ink);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton history = headerButton(R.drawable.ic_charge_history, "充电曲线");
        history.setOnClickListener(view -> startActivity(new Intent(this, ChargingHistoryActivity.class)));
        header.addView(history, new LinearLayout.LayoutParams(dp(48), dp(48)));
        refresh = headerButton(R.drawable.ic_refresh, "刷新状态");
        refresh.setOnClickListener(view -> {
            showBatteryDetails();
            readCurrent();
            refreshStatus(true);
        });
        header.addView(refresh, new LinearLayout.LayoutParams(dp(48), dp(48)));
        page.addView(header, new LinearLayout.LayoutParams(pageWidth, -2));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        page.addView(scroll, new LinearLayout.LayoutParams(pageWidth, 0, 1));
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(6), dp(18), dp(28));
        content.setFocusableInTouchMode(true);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        LinearLayout dashboard = new LinearLayout(this);
        dashboard.setOrientation(LinearLayout.VERTICAL);
        dashboard.setPadding(dp(20), dp(16), dp(20), dp(18));
        dashboard.setBackground(outlined(palette.meter, palette.meter, 24));
        add(content, dashboard, 0);

        LinearLayout stateRow = new LinearLayout(this);
        stateRow.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout indicator = new FrameLayout(this);
        indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        statusDot = new View(this);
        statusDot.setBackground(outlined(palette.meterHint, palette.meterHint, 3));
        indicator.addView(statusDot, new FrameLayout.LayoutParams(dp(6), dp(6), Gravity.CENTER));
        modeProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        modeProgress.setIndeterminate(true);
        modeProgress.setIndeterminateTintList(ColorStateList.valueOf(palette.meterInk));
        modeProgress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        modeProgress.setVisibility(View.GONE);
        indicator.addView(modeProgress, new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));
        LinearLayout.LayoutParams indicatorLayout = new LinearLayout.LayoutParams(dp(18), dp(18));
        indicatorLayout.setMarginEnd(dp(4));
        stateRow.addView(indicator, indicatorLayout);
        chargingState = text("正在读取有线连接", 14, palette.meterInk);
        chargingState.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chargingState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        stateRow.addView(chargingState, new LinearLayout.LayoutParams(0, -2, 1));
        add(dashboard, stateRow, 0);
        batteryCurrent = batteryMetric(dashboard, "电池电流", "mA", 44);
        View rule = new View(this);
        rule.setBackgroundColor(palette.meterLine);
        LinearLayout.LayoutParams ruleParams = new LinearLayout.LayoutParams(-1, dp(1));
        ruleParams.topMargin = dp(12);
        dashboard.addView(rule, ruleParams);
        LinearLayout secondary = new LinearLayout(this);
        secondary.setBaselineAligned(false);
        secondary.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        add(dashboard, secondary, 0);
        temperature = batteryMetric(secondary, "电池温度", "°C", 23);
        batteryVoltage = batteryMetric(secondary, "电池电压", "V", 23);

        heading(content, "本次充电模式", 20);
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setBaselineAligned(false);
        modeRow.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        modeRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        modeRow.setBackground(outlined(palette.surface, palette.line, 20));
        for (ChargeMode mode : ChargeMode.values()) {
            View button = chargeModeButton(mode, stacked);
            modeButtons.put(mode, button);
            LinearLayout.LayoutParams layout = stacked ? new LinearLayout.LayoutParams(-1, -2)
                    : new LinearLayout.LayoutParams(0, -1, 1);
            modeRow.addView(button, layout);
        }
        add(content, modeRow, 8);

        allowNotifications = new Button(this, null, android.R.attr.borderlessButtonStyle);
        allowNotifications.setText("开启充电模式通知");
        allowNotifications.setTextColor(palette.accent);
        allowNotifications.setOnClickListener(view -> openNotifications());
        add(content, allowNotifications, 8);

        LinearLayout temperatures = settingsGroup(content, "温度保护");
        threshold1 = numberRow(temperatures, "降速温度", "°C", 2, stacked);
        divider(temperatures);
        threshold2 = numberRow(temperatures, "停充温度", "°C", 2, stacked);
        LinearLayout currents = settingsGroup(content, "电流上限");
        slowCurrent = numberRow(currents, "夜间慢充", "mA", 4, stacked);
        divider(currents);
        reducedCurrent = numberRow(currents, "降速充电", "mA", 4, stacked);

        chargeLimitSetting = settingsCard(content, 20);
        chargeLimitSetting.setVisibility(View.GONE);
        chargeLimit = numberRow(chargeLimitSetting, "电量上限", "%", 3, stacked);
        chargeLimit.setHint("不限");
        chargeLimit.setHintTextColor(palette.muted);

        save = new Button(this);
        save.setText("保存设置");
        save.setAllCaps(false);
        save.setBackground(touchSurface(outlined(palette.accent, palette.accent, 18)));
        save.setTextSize(16);
        save.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        save.setTextColor(palette.onAccent);
        save.setMinHeight(dp(52));
        save.setOnClickListener(view -> saveConfiguration());
        add(content, save, 24);

        message = text("", 14, palette.muted);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        message.setVisibility(View.GONE);
        add(content, message, 6);

        Button stopBackend = new Button(this, null, android.R.attr.borderlessButtonStyle);
        stopBackend.setText("停用温控后台");
        stopBackend.setTextColor(palette.accent);
        stopBackend.setOnClickListener(view -> stopBackend(stopBackend));
        add(content, stopBackend, 16);

        content.requestFocus();
        setBusy(false);
        return page;
    }

    private void stopBackend(Button button) {
        button.setEnabled(false);
        Context app = getApplicationContext();
        SETTINGS_WORKER.execute(() -> {
            ChargeBackend.Result result = ChargeBackend.disable(app);
            main.post(() -> {
                if (result == ChargeBackend.Result.READY) {
                    ChargeNotifications.disconnected(app, ChargeNotifications.currentSession(app));
                }
                if (isFinishing() || isDestroyed()) return;
                if (result == ChargeBackend.Result.READY) {
                    Toast.makeText(this, "温控后台已停用", Toast.LENGTH_SHORT).show();
                    finish();
                } else {
                    button.setEnabled(true);
                    Toast.makeText(this, "未能确认温控后台已停用", Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private void heading(LinearLayout group, String title, int margin) {
        TextView heading = text(title, 17, palette.ink);
        heading.setPaddingRelative(dp(4), 0, dp(4), 0);
        heading.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        heading.setAccessibilityHeading(true);
        add(group, heading, margin);
    }

    private LinearLayout settingsGroup(LinearLayout page, String label) {
        heading(page, label, 20);
        return settingsCard(page, 8);
    }

    private LinearLayout settingsCard(LinearLayout page, int margin) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(4), dp(12), dp(4));
        card.setBackground(outlined(palette.surface, palette.line, 20));
        add(page, card, margin);
        return card;
    }

    private GradientDrawable outlined(int fill, int stroke, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        background.setStroke(dp(1), stroke);
        return background;
    }

    private RippleDrawable touchSurface(Drawable shape) {
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple), shape, null);
    }

    private TextView batteryMetric(LinearLayout readings, String label, String unit, int size) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPaddingRelative(0, dp(12), dp(4), 0);
        column.setScreenReaderFocusable(true);
        TextView name = text(label + " (" + unit + ")", 14, palette.meterHint);
        add(column, name, 0);
        TextView value = text("—", size, palette.meterInk);
        value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        value.setFontFeatureSettings("tnum");
        value.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        value.setIncludeFontPadding(false);
        value.setMaxLines(1);
        value.setAutoSizeTextTypeUniformWithConfiguration(16, size, 1, TypedValue.COMPLEX_UNIT_SP);
        int valueHeight = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                size + 8, getResources().getDisplayMetrics()));
        column.addView(value, new LinearLayout.LayoutParams(-1, valueHeight));
        LinearLayout.LayoutParams layout = readings.getOrientation() == LinearLayout.VERTICAL
                ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1);
        readings.addView(column, layout);
        return value;
    }

    private View chargeModeButton(ChargeMode mode, boolean stacked) {
        FrameLayout button = new FrameLayout(this);
        button.setMinimumHeight(dp(stacked ? 52 : 74));
        button.setFocusable(true);
        button.setContentDescription(mode.label);

        int[] selected = {android.R.attr.state_selected};
        int[][] states = {selected, {-android.R.attr.state_enabled}, {}};
        StateListDrawable background = new StateListDrawable();
        background.addState(selected, outlined(palette.selection, palette.selectionLine, 16));
        background.addState(new int[]{android.R.attr.state_focused}, outlined(palette.surface, palette.accent, 16));
        background.addState(new int[0], outlined(palette.surface, palette.surface, 16));
        button.setBackground(touchSurface(background));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(stacked ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        content.setGravity(stacked ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
        content.setPaddingRelative(dp(stacked ? 14 : 6), dp(10), dp(stacked ? 42 : 6), dp(10));
        content.setDuplicateParentStateEnabled(true);
        content.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        ImageView icon = new ImageView(this);
        icon.setImageResource(mode.icon);
        icon.setImageTintList(new ColorStateList(states, new int[]{palette.accent, palette.muted, palette.muted}));
        icon.setDuplicateParentStateEnabled(true);
        content.addView(icon, new LinearLayout.LayoutParams(dp(22), dp(22)));

        TextView title = text(mode.label, 15, palette.ink);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setTextColor(new ColorStateList(states, new int[]{palette.accent, palette.muted, palette.ink}));
        title.setDuplicateParentStateEnabled(true);
        LinearLayout.LayoutParams labelLayout = new LinearLayout.LayoutParams(-2, -2);
        if (stacked) {
            labelLayout.setMarginStart(dp(12));
        } else {
            title.setGravity(Gravity.CENTER);
            labelLayout.topMargin = dp(5);
        }
        content.addView(title, labelLayout);
        button.addView(content, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));

        Drawable tick = getDrawable(R.drawable.ic_mode_selected).mutate();
        tick.setTint(palette.accent);
        StateListDrawable checkState = new StateListDrawable();
        checkState.addState(selected, tick);
        checkState.addState(new int[0], new ColorDrawable(0x00000000));
        ImageView check = new ImageView(this);
        check.setImageDrawable(checkState);
        check.setDuplicateParentStateEnabled(true);
        check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams checkLayout = new FrameLayout.LayoutParams(dp(16), dp(16),
                (stacked ? Gravity.CENTER_VERTICAL : Gravity.TOP) | Gravity.END);
        checkLayout.topMargin = dp(stacked ? 0 : 7);
        checkLayout.setMarginEnd(dp(stacked ? 14 : 7));
        button.addView(check, checkLayout);
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
                info.setCheckable(true);
                info.setChecked(host.isSelected());
            }
        });
        button.setOnClickListener(view -> chooseChargingMode(mode));
        return button;
    }

    private LinearLayout settingRow(LinearLayout group, String label, int controlId, boolean stacked) {
        LinearLayout row = new LinearLayout(this);
        row.setMinimumHeight(dp(54));
        row.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        if (stacked) {
            row.setPadding(0, dp(10), 0, dp(4));
        }
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(label, 16, palette.ink);
        name.setLabelFor(controlId);
        name.setPaddingRelative(0, 0, dp(8), 0);
        row.addView(name, stacked ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1));
        add(group, row, 0);
        return row;
    }

    private int fieldWidth(boolean stacked) {
        float fontScale = getResources().getConfiguration().fontScale;
        return stacked ? -1 : dp(Math.max(100, Math.round(100 * fontScale)));
    }

    private EditText numberRow(LinearLayout group, String label, String unit, int maxDigits, boolean stacked) {
        EditText input = new EditText(this);
        input.setId(View.generateViewId());
        LinearLayout row = settingRow(group, label, input.getId(), stacked);
        LinearLayout field = new LinearLayout(this);
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setAddStatesFromChildren(true);
        StateListDrawable fieldBackground = new StateListDrawable();
        fieldBackground.addState(new int[]{android.R.attr.state_focused},
                outlined(palette.background, palette.accent, 9));
        fieldBackground.addState(new int[0], outlined(palette.background, palette.line, 9));
        field.setBackground(new InsetDrawable(fieldBackground, 0, dp(6), 0, dp(6)));
        field.setPaddingRelative(dp(10), 0, dp(10), 0);
        row.addView(field, new LinearLayout.LayoutParams(fieldWidth(stacked), -2));
        input.setGravity((stacked ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxDigits)});
        input.setBackground(null);
        input.setPaddingRelative(0, 0, dp(6), 0);
        input.setTextColor(palette.ink);
        input.setTextSize(16);
        input.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        input.setMinHeight(dp(48));
        field.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        TextView suffix = text(unit, 13, palette.muted);
        field.addView(suffix, new LinearLayout.LayoutParams(-2, -2));
        return input;
    }

    private void divider(LinearLayout group) {
        View line = new View(this);
        line.setBackgroundColor(palette.line);
        group.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));
    }

    private TextView text(String value, int size, int color) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }

    private void add(LinearLayout container, View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        container.addView(view, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void updateNotificationButton() {
        allowNotifications.setVisibility(ChargeNotifications.canNotify(this)
                ? View.GONE : View.VISIBLE);
    }

    private void openNotifications() {
        boolean asked = getPreferences(MODE_PRIVATE).getBoolean("notification_permission_asked", false);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                && (!asked || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification_permission_asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
            return;
        }
        openedNotificationSettings = true;
        Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        startActivity(intent);
    }

    private static boolean isWired(Intent snapshot) {
        int plugged = snapshot == null ? 0 : snapshot.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        return plugged > 0 && (plugged & WIRED_PLUG_TYPES) != 0;
    }

    private void onBatteryChanged(Intent snapshot) {
        boolean wasWired = isWired(batterySnapshot);
        boolean wired = isWired(snapshot);
        batterySnapshot = snapshot;
        // The module's USB session also covers periods when it has paused charging.
        if (wasWired != wired && cableSession.isEmpty()) {
            resetCableRefresh(wired);
        }
        if (cableConnected) {
            showBatteryDetails();
        }
    }

    private void onCableChanged(String session, boolean connected) {
        if (connected && !session.equals(cableSession)) {
            cableSession = session;
            resetCableRefresh(true);
        } else if (!connected && (session.equals(cableSession)
                || (cableSession.isEmpty() && cableConnected && !isWired(batterySnapshot)))) {
            cableSession = "";
            resetCableRefresh(isWired(batterySnapshot));
        }
    }

    private void resetCableRefresh(boolean connected) {
        cableRevision++;
        if (!cableSession.equals(unsettledSession)) {
            unsettledSession = "";
        }
        main.removeCallbacks(refreshCurrent);
        cancelActualStatusRead();
        nextActualStatusAt = 0;
        cableConnected = connected;
        finishModeSwitch();
        showSessionSelection();
        showConnectionState();
        batteryCurrent.setText("—");
        if (connected) {
            showBatteryDetails();
            main.post(refreshCurrent);
        } else {
            temperature.setText("—");
            batteryVoltage.setText("—");
        }
    }

    private void showConnectionState() {
        if (cableConnected) {
            setChargingStateText(ChargeNotifications.selectedMode(this, cableSession) == ChargeMode.STOCK
                    ? "已选原厂驱动" : "已接入有线充电器");
        } else {
            setChargingStateText(isWired(batterySnapshot) ? "有线充电会话已结束" : "未接入有线充电器");
        }
    }

    private void showBatteryDetails() {
        Intent battery = batterySnapshot;
        boolean present = battery != null && battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true);
        int voltageMv = present ? battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) : 0;
        int temperatureTenths = present
                ? battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE) : Integer.MIN_VALUE;
        setTextIfChanged(batteryVoltage, voltageMv <= 0 ? "—"
                : String.format(Locale.SIMPLIFIED_CHINESE, "%.3f", voltageMv / 1000.0));
        setTextIfChanged(temperature, temperatureTenths == Integer.MIN_VALUE ? "—"
                : String.format(Locale.SIMPLIFIED_CHINESE, "%.1f", temperatureTenths / 10.0));
    }

    private void pollCurrent() {
        if (pageVisible && cableConnected) {
            readCurrent();
            readActualStatus();
            main.postDelayed(refreshCurrent, CURRENT_REFRESH_MS);
        }
    }

    private void readCurrent() {
        if (!pageVisible || currentReadPending) {
            return;
        }
        currentReadPending = true;
        long revision = cableRevision;
        batteryWorker.execute(() -> {
            BatteryManager manager = getSystemService(BatteryManager.class);
            int currentUa = manager == null ? Integer.MIN_VALUE
                    : manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            main.post(() -> {
                currentReadPending = false;
                if (!pageVisible || revision != cableRevision) {
                    return;
                }
                Intent battery = batterySnapshot;
                int plugged = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
                int status = battery == null ? BatteryManager.BATTERY_STATUS_UNKNOWN
                        : battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
                boolean present = battery != null && battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true);
                setTextIfChanged(batteryCurrent, present ? formatCurrent(currentUa, plugged, status) : "—");
            });
        });
    }

    private void readActualStatus() {
        if (busy || pendingMode != null || actualStatusRead != null
                || SystemClock.uptimeMillis() < nextActualStatusAt) {
            return;
        }
        long revision = ++actualStatusRevision;
        long notificationRevision = ChargeNotifications.revision();
        actualStatusRead = moduleWorker.submit(() -> {
            ModuleControl.Result status = ModuleControl.liveStatus(this);
            main.post(() -> {
                if (revision != actualStatusRevision) {
                    return;
                }
                actualStatusRead = null;
                if (!pageVisible || !cableConnected || notificationRevision != ChargeNotifications.revision()) {
                    return;
                }
                if (!status.success) {
                    showActualStatus(null);
                    return;
                }
                Map<String, String> values = status.values();
                String session = values.get("session");
                if (ModuleControl.validSession(session)) {
                    if (ChargeNotifications.wasDisconnected(this, session)) {
                        nextActualStatusAt = SystemClock.uptimeMillis() + STATUS_REFRESH_MS;
                        return;
                    }
                    if (!session.equals(cableSession)) {
                        showModuleSnapshot(values, notificationRevision, true);
                        return;
                    }
                } else if (!cableSession.isEmpty() && "backend_unavailable".equals(values.get("state"))) {
                    showModuleSnapshot(values, notificationRevision, true);
                    return;
                }
                showActualStatus(values);
            });
        });
    }

    private void cancelActualStatusRead() {
        if (actualStatusRead != null) {
            actualStatusRevision++;
            actualStatusRead.cancel(true);
            actualStatusRead = null;
        }
    }

    private void confirmModeSelection() {
        if (!pageVisible || pendingMode == null) {
            return;
        }
        String session = cableSession;
        ChargeMode mode = pendingMode;
        String revision = pendingModeRevision;
        long deadline = pendingModeUntil;
        long notificationRevision = ChargeNotifications.revision();
        modeConfirmation = moduleWorker.submit(() -> {
            ModuleControl.Result status = ModuleControl.liveStatus(this);
            main.post(() -> {
                if (!pageVisible || deadline != pendingModeUntil) {
                    return;
                }
                modeConfirmation = null;
                if (status.success && SystemClock.elapsedRealtime() < deadline) {
                    Map<String, String> values = status.values();
                    if (ModuleControl.isModeConfirmed(values, session, mode, revision)) {
                        unsettledSession = "";
                        ChargeNotifications.synchronize(this, session, mode,
                                "1".equals(values.get("supports_stock")), notificationRevision,
                                values.get("selection_source"), values.get("mode_sequence"));
                        completeModeSwitch(values);
                        return;
                    }
                }
                if (SystemClock.elapsedRealtime() + MODE_REFRESH_MS < deadline) {
                    main.postDelayed(checkMode, MODE_REFRESH_MS);
                }
            });
        });
    }

    private void showModuleSnapshot(Map<String, String> values, long notificationRevision, boolean showActual) {
        String session = values.getOrDefault("session", "");
        if (!ModuleControl.validSession(session)) {
            session = "";
        } else if (ChargeNotifications.wasDisconnected(this, session)) {
            if (showActual) {
                setChargingStateText("充电连接已变化，请重试");
            }
            return;
        }
        if (!session.equals(cableSession)) {
            cableSession = session;
            resetCableRefresh(!cableSession.isEmpty() || isWired(batterySnapshot));
        }
        boolean reconcileSelection = !unsettledSession.isEmpty() && unsettledSession.equals(session);
        ChargeMode reportedMode = ChargeMode.fromKey(values.get("mode"));
        String source = values.get("selection_source");
        String sequence = values.get("mode_sequence");
        boolean automaticStock = "auto".equals(source)
                && ("stock".equals(values.get("state")) || ModuleControl.isChargeLimitPaused(values));
        if (reportedMode == ChargeMode.STOCK && !automaticStock && !ModuleControl.isModeConfirmed(
                values, session, reportedMode, values.getOrDefault("mode_revision", ""))) {
            reportedMode = null;
        }
        boolean supportsStock = "1".equals(values.get("supports_stock"));
        boolean selectionChanged = !session.isEmpty() && (showActual || reconcileSelection)
                && reportedMode != null && reportedMode != ChargeNotifications.selectedMode(this, session);
        boolean capabilityChanged = !session.isEmpty()
                && supportsStock != ChargeNotifications.supportsStock(this, session);
        boolean sequencedSelection = reportedMode != null && sequence != null && !session.isEmpty();
        if (!session.equals(ChargeNotifications.currentSession(this)) || selectionChanged
                || capabilityChanged || sequencedSelection) {
            ChargeNotifications.synchronize(this, session, reportedMode, supportsStock, notificationRevision,
                    source, sequence);
        } else if (!session.isEmpty() && notificationRevision == ChargeNotifications.revision()) {
            ChargeNotifications.restoreMissing(this, session);
        }
        if (reconcileSelection) {
            unsettledSession = "";
        }
        showSessionSelection();
        if (showActual || cableConnected) {
            showActualStatus(values);
        }
    }

    private void showActualStatus(Map<String, String> values) {
        nextActualStatusAt = SystemClock.uptimeMillis() + STATUS_REFRESH_MS;
        if (values == null) {
            setChargingStateText("未能读取温控后台状态");
            return;
        }
        String state = values.getOrDefault("state", "");
        String label = cableConnected && "idle".equals(state)
                ? "正在等待温控后台识别有线连接"
                : stateLabel(state, values.getOrDefault("reason", ""));
        setChargingStateText(label);
    }

    private void showSessionSelection() {
        ChargeMode selected = ChargeNotifications.selectedMode(this, cableSession);
        for (Map.Entry<ChargeMode, View> entry : modeButtons.entrySet()) {
            entry.getValue().setSelected(entry.getKey() == selected);
        }
        updateControls();
    }

    private void chooseChargingMode(ChargeMode mode) {
        if (busy || pendingMode != null || !ChargeNotifications.matches(this, cableSession)
                || (mode == ChargeMode.STOCK && !ChargeNotifications.supportsStock(this, cableSession))) {
            return;
        }
        String session = cableSession;
        long revision = cableRevision;
        unsettledSession = session;
        setBusy(true);
        setChargingStateText("正在切换到" + mode.label);
        setModeProgress(true);
        moduleWorker.execute(() -> {
            ModuleControl.Result result = ModuleControl.selectMode(this, session, mode);
            main.post(() -> {
                if (isDestroyed() || isFinishing()) {
                    return;
                }
                boolean currentCable = revision == cableRevision && pageVisible;
                if (result.success) {
                    if (currentCable) {
                        pendingMode = mode;
                        pendingModeRevision = ModuleControl.modeRevision(result);
                        pendingModeUntil = SystemClock.elapsedRealtime() + MODE_CONFIRM_MS;
                        main.post(checkMode);
                        main.postDelayed(modeConfirmationTimeout, MODE_CONFIRM_MS);
                    }
                } else {
                    if (session.equals(unsettledSession)) {
                        unsettledSession = "";
                    }
                    if (currentCable) {
                        finishModeSwitch();
                        showConnectionState();
                        Toast.makeText(this, result.text, Toast.LENGTH_SHORT).show();
                    }
                }
                setBusy(false);
                if (result.success && !currentCable && pageVisible && session.equals(cableSession)) {
                    refreshStatus(false);
                }
            });
        });
    }

    private void completeModeSwitch(Map<String, String> confirmedStatus) {
        ChargeMode mode = pendingMode;
        if (mode == null) {
            return;
        }
        finishModeSwitch();
        showSessionSelection();
        if (confirmedStatus != null) {
            showActualStatus(confirmedStatus);
        } else {
            showConnectionState();
            String message = mode == ChargeMode.STOCK ? "未能确认原厂驱动接管。" : "温控后台未确认切换，请重试。";
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        }
    }

    private void finishModeSwitch() {
        main.removeCallbacks(checkMode);
        main.removeCallbacks(modeConfirmationTimeout);
        if (modeConfirmation != null) {
            modeConfirmation.cancel(true);
            modeConfirmation = null;
        }
        pendingMode = null;
        pendingModeRevision = "";
        pendingModeUntil = 0;
        setModeProgress(false);
    }

    private void setModeProgress(boolean waiting) {
        boolean animate = waiting && ValueAnimator.areAnimatorsEnabled();
        modeProgress.setVisibility(animate ? View.VISIBLE : View.GONE);
        statusDot.setVisibility(animate ? View.GONE : View.VISIBLE);
    }

    private void setChargingStateText(String label) {
        setTextIfChanged(chargingState, label);
    }

    private static void setTextIfChanged(TextView view, String label) {
        if (!label.contentEquals(view.getText())) {
            view.setText(label);
        }
    }

    private static String formatCurrent(int currentUa, int plugged, int status) {
        if (currentUa == Integer.MIN_VALUE) {
            return "—";
        }

        // Some battery gauges report a magnitude even when the battery is discharging.
        int direction = Integer.signum(currentUa);
        if (plugged == 0 || status == BatteryManager.BATTERY_STATUS_DISCHARGING
                || status == BatteryManager.BATTERY_STATUS_NOT_CHARGING) {
            direction = -1;
        } else if (status == BatteryManager.BATTERY_STATUS_CHARGING) {
            direction = 1;
        }
        long currentMa = direction * Math.round(Math.abs(currentUa) / 1000.0);
        return String.format(Locale.SIMPLIFIED_CHINESE, currentMa > 0 ? "%+,d" : "%,d", currentMa);
    }

    private void refreshStatus(boolean showActual) {
        if (busy || pendingMode != null) {
            return;
        }
        setBusy(true);
        if (showActual) {
            setChargingStateText("正在查询充电状态");
        }
        long revision = ChargeNotifications.revision();
        long requestedCable = cableRevision;
        SETTINGS_WORKER.execute(() -> {
            ModuleControl.Result result = ModuleControl.status(this);
            if (showActual && result.success && "backend_unavailable".equals(result.values().get("state"))
                    && ChargeBackend.open(getApplicationContext()) == ChargeBackend.Result.READY) {
                result = ModuleControl.status(this);
            }
            ModuleControl.Result status = result;
            runOnUiThread(() -> applyStatus(status, false, showActual, revision, requestedCable, null));
        });
    }

    private void applyStatus(ModuleControl.Result status, boolean loadFields, boolean showActual, long revision,
                             long requestedCable, String successMessage) {
        if (isDestroyed() || isFinishing()) {
            return;
        }
        boolean currentCable = pageVisible && requestedCable == cableRevision;
        if (!status.success) {
            if (currentCable && (showActual || cableConnected)) {
                showActualStatus(null);
            }
            showMessage(status.text);
            setBusy(false);
            return;
        }
        Map<String, String> values = status.values();
        boolean supportsLimit = "1".equals(values.get("supports_charge_limit"));
        if (loadFields || !configurationLoaded || supportsLimit != supportsChargeLimit) {
            supportsChargeLimit = supportsLimit;
            chargeLimitSetting.setVisibility(supportsLimit ? View.VISIBLE : View.GONE);
            if (supportsLimit) {
                String configured = values.getOrDefault("charge_limit", "0");
                String value = "0".equals(configured) ? "" : configured;
                chargeLimit.setText(draft == null ? value : draft.getString("charge_limit", value));
            }
        }
        if (loadFields || !configurationLoaded) {
            loadConfiguration(values);
        }
        if (currentCable) {
            showModuleSnapshot(values, revision, showActual);
        }
        showMessage("0".equals(values.get("config_valid"))
                ? "温控设置无效，请检查并重新保存。" : successMessage);
        setBusy(false);
    }

    private void loadConfiguration(Map<String, String> values) {
        setField(threshold1, values, "threshold1", "38");
        setField(threshold2, values, "threshold2", "42");
        setField(slowCurrent, values, "slow_ma", "1200");
        setField(reducedCurrent, values, "reduced_ma", "2000");
        draft = null;
        configurationLoaded = true;
    }

    private void setField(EditText input, Map<String, String> values, String key, String fallback) {
        String configured = values.getOrDefault(key, fallback);
        input.setText(draft == null ? configured : draft.getString(key, configured));
    }

    private void saveConfiguration() {
        if (!configurationLoaded || busy || pendingMode != null) {
            return;
        }
        int first = readField(threshold1, ModuleControl.MIN_THRESHOLD1, ModuleControl.MAX_THRESHOLD1);
        int second = readField(threshold2, ModuleControl.MIN_THRESHOLD2, ModuleControl.MAX_THRESHOLD2);
        int slow = readField(slowCurrent, ModuleControl.MIN_SLOW, ModuleControl.MAX_SLOW);
        int reduced = readField(reducedCurrent, ModuleControl.MIN_REDUCED, ModuleControl.MAX_REDUCED);
        if (first < 0 || second < 0 || slow < 0 || reduced < 0) {
            return;
        }
        if (!ModuleControl.validThresholdOrder(first, second)) {
            threshold2.setError("可设为同温度直接停充，也可比降速温度高至少 2 °C");
            return;
        }
        int configuredLimit = 0;
        if (supportsChargeLimit && !fieldText(chargeLimit).isEmpty()) {
            configuredLimit = readField(chargeLimit, ModuleControl.MIN_CHARGE_LIMIT, ModuleControl.MAX_CHARGE_LIMIT);
            if (configuredLimit < 0) {
                return;
            }
        }
        Integer limit = supportsChargeLimit ? configuredLimit : null;
        setBusy(true);
        showMessage(null);
        long revision = ChargeNotifications.revision();
        long requestedCable = cableRevision;
        SETTINGS_WORKER.execute(() -> {
            ModuleControl.Result result = ModuleControl.configure(this, first, second, slow, reduced, limit);
            ModuleControl.Result status = result.success ? ModuleControl.status(this) : result;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) {
                    return;
                }
                if (!result.success) {
                    showMessage(result.text);
                    setBusy(false);
                    return;
                }
                applyStatus(status, true, false, revision, requestedCable, "已保存");
            });
        });
    }

    private static int readField(EditText input, int min, int max) {
        try {
            int number = Integer.parseInt(fieldText(input));
            if (number >= min && number <= max) {
                return number;
            }
        } catch (NumberFormatException ignored) {
            // A blank or invalid field gets the same range hint.
        }
        input.setError("请输入 " + min + "–" + max + " 之间的整数");
        return -1;
    }

    private static String fieldText(EditText input) {
        return input.getText().toString().trim();
    }

    private void setBusy(boolean value) {
        if (value) {
            cancelActualStatusRead();
        }
        busy = value;
        updateControls();
    }

    private void updateControls() {
        boolean ready = !busy && pendingMode == null;
        refresh.setEnabled(ready);
        boolean canSelect = ready && ChargeNotifications.matches(this, cableSession);
        boolean supportsStock = ChargeNotifications.supportsStock(this, cableSession);
        for (Map.Entry<ChargeMode, View> entry : modeButtons.entrySet()) {
            boolean supported = entry.getKey() != ChargeMode.STOCK || supportsStock;
            entry.getValue().setEnabled(canSelect && supported);
        }
        boolean editable = configurationLoaded && ready;
        save.setEnabled(editable);
        save.setAlpha(editable ? 1.0f : 0.55f);
        threshold1.setEnabled(editable);
        threshold2.setEnabled(editable);
        slowCurrent.setEnabled(editable);
        reducedCurrent.setEnabled(editable);
        chargeLimit.setEnabled(editable && supportsChargeLimit);
    }

    private void showMessage(String value) {
        boolean visible = value != null && !value.isEmpty();
        message.setVisibility(visible ? View.VISIBLE : View.GONE);
        message.setText(visible ? value : "");
    }

    private static String stateLabel(String state, String reason) {
        String detail = stateReason(reason);
        switch (state) {
            case "idle": return "未接入有线充电器";
            case "backend_unavailable": return "温控后台未就绪，点右上角刷新重试";
            case "slow":
                if ("slow_gear_fallback".equals(reason)) {
                    return "厂商低档限流\n" + detail;
                }
                if ("slow_current_above_target".equals(reason)) {
                    return "夜间慢充未达目标\n" + detail;
                }
                return "夜间慢充中";
            case "fast": return "fast_driver_gear".equals(reason) ? "急速充电中 · 驱动调档" : "急速充电中";
            case "reduced":
                if ("slow_current_above_target".equals(reason)) {
                    return "温控降速未达目标\n" + detail;
                }
                return detail.isEmpty() ? "已降速" : "已降速\n" + detail;
            case "paused":
                return "charge_limit".equals(reason) || "night_charge_limit".equals(reason)
                        ? "已达电量上限，暂停充电" : "温度过高，已暂停充电";
            case "unsupported": return detail.isEmpty() ? "温控后台暂未确认充电状态" : detail;
            case "conflict": return "检测到其他充电模块，已交回系统";
            case "stock":
                if ("user_stock".equals(reason) || "auto_stock".equals(reason)) {
                    return "原厂驱动正在管理充电";
                }
                return detail.isEmpty() ? "系统正在管理充电" : "系统正在管理充电\n" + detail;
            default: return "等待温控后台报告充电状态";
        }
    }

    private static String stateReason(String reason) {
        switch (reason) {
            case "battery_cold": return "电池温度低于 15°C";
            case "battery_full": return "系统报告电池已充满";
            case "charging_inactive": return "系统暂未报告正在充电";
            case "battery_health": return "系统未报告电池健康状态正常";
            case "thermal_control_unavailable": return "驱动温控接口不可用";
            case "thermal_monitor_unavailable": return "温控监护没有就绪";
            case "thermal_table_restored": return "原厂有线温控表已接管";
            case "fast_gear_changed": return "有线充电档位未保持在急速档";
            case "fast_gear_read_failed":
            case "fast_gear_reread_failed": return "无法确认有线充电档位";
            case "fast_gear_retry_unconfirmed": return "驱动档位写入未确认";
            case "fast_waiting_for_driver": return "温度已回落，等待驱动释放限流";
            case "current_limit_unconfirmed": return "驱动暂未确认电流上限";
            case "slow_gear_fallback": return "目标电流上限未确认";
            case "slow_current_above_target": return "实测电流持续高于限流目标";
            case "driver_changed": return "驱动没有保持所选档位";
            case "cable_interrupted": return "有线充电连接短暂中断";
            case "restore_failed": return "驱动未确认恢复原厂控制";
            case "pause_failed": return "驱动未确认暂停充电";
            case "config_invalid": return "充电设置无效，请重新保存";
            case "temperature_unavailable": return "暂时读不到电池温度";
            case "session_unavailable": return "暂时无法建立充电会话";
            default: return "";
        }
    }

    static final class Palette {
        final int background;
        final int surface;
        final int ink;
        final int muted;
        final int accent;
        final int onAccent;
        final int line;
        final int selection;
        final int selectionLine;
        final int ripple;
        final int meter;
        final int meterInk;
        final int meterHint;
        final int meterLine;

        Palette(boolean dark) {
            background = dark ? 0xff111418 : 0xfff3f4f7;
            surface = dark ? 0xff20252b : 0xffffffff;
            ink = dark ? 0xffedf1f6 : 0xff172337;
            muted = dark ? 0xffb1bdca : 0xff536170;
            accent = dark ? 0xffa5c7ff : 0xff2455a1;
            onAccent = dark ? 0xff132341 : 0xffffffff;
            line = dark ? 0xff363e47 : 0xffe1e5ea;
            selection = dark ? 0xff283e58 : 0xffe4eeff;
            selectionLine = dark ? 0xff537599 : 0xffa9c2e6;
            ripple = dark ? 0x309eb9ff : 0x20244dae;
            meter = dark ? 0xff1d3149 : 0xff223f62;
            meterInk = dark ? 0xffeff5ff : 0xfff7faff;
            meterHint = dark ? 0xffb9cde4 : 0xffc9d9ed;
            meterLine = dark ? 0xff39516c : 0xff476384;
        }
    }
}
