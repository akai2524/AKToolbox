package dev.ak.toolbox;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import dev.ak.toolbox.battery.BatteryMonitorService;
import dev.ak.toolbox.battery.BatteryPrefs;
import dev.ak.toolbox.battery.BatteryStatsActivity;
import dev.ak.toolbox.charge.ChargeBackend;
import dev.ak.toolbox.charge.ChargeNotifications;
import dev.ak.toolbox.core.RootAccessCheck;

public final class MainActivity extends Activity {
    private static final String PREFS_NAME = "ak_toolbox_ui_prefs";
    private static final String PREF_GOOGLE_TILE = "google_tile_enabled";
    private static final ExecutorService SETTINGS_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AK-settings"); t.setDaemon(true); return t;
    });

    private ToolboxUi ui;
    private View fixedHeader;
    private View headerDivider;
    private LinearLayout body;
    private TextView statusText, screenTimeCountText, batteryStatsStatusText, temperatureStatusText;
    private View statusDot;
    private Switch googleTileSwitch, hideLauncher;
    private final Map<String, Switch> options = new HashMap<>();
    private boolean rendering, connected, busy, restarting, paymentBusy;
    private boolean legacyRestoreAttempted;
    private boolean rootNoticeOpen, rootReady;
    private boolean updatingLauncher;
    private boolean temperatureActionRunning;
    private int rootCheckSequence;

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ui = new ToolboxUi(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.background);

        fixedHeader = setupFixedHeader();
        root.addView(fixedHeader, new LinearLayout.LayoutParams(-1, -2));

        headerDivider = new View(this);
        headerDivider.setBackgroundColor(ui.divider);
        headerDivider.setVisibility(View.INVISIBLE);
        root.addView(headerDivider, new LinearLayout.LayoutParams(-1, ui.dp(1)));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.background);
        scroll.setClipToPadding(false);

        int pageMargin = ui.dp(ToolboxUi.PAGE_MARGIN);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(pageMargin, ui.dp(12), pageMargin, ui.dp(32));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));

        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, 0, 1f);
        root.addView(scroll, scrollParams);
        setContentView(root);

        scroll.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            headerDivider.setVisibility(scrollY > ui.dp(2) ? View.VISIBLE : View.INVISIBLE);
        });

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int left = pageMargin + bars.left;
            int right = pageMargin + bars.right;
            fixedHeader.setPadding(left, bars.top + ui.dp(12), right, ui.dp(12));
            body.setPadding(left, ui.dp(12), right, bars.bottom + ui.dp(32));
            return insets;
        });

        section("系统与服务");
        LinearLayout systemCard = ui.card();
        googleTileSwitch = ui.switchRow(systemCard, "Google 服务磁贴", isGoogleTileEnabled(), (v, checked) -> {
            if (rendering) return;
            setGoogleTileEnabled(checked);
            if (checked) {
                addGoogleTile();
            }
        });
        ui.addDivider(systemCard);
        screenTimeCountText = arrowRow(systemCard, "隐藏屏幕时间应用", "", v ->
            startActivity(new Intent(this, ScreenTimeFilterActivity.class)));
        ui.addDivider(systemCard);
        batteryStatsStatusText = arrowRow(systemCard, "电量统计", "", v ->
            startActivity(BatteryStatsActivity.createIntent(this, BatteryStatsActivity.TAB_DISCHARGE)));
        ui.addDivider(systemCard);
        temperatureStatusText = arrowRow(systemCard, "温控设置", "", v -> openTemperatureControl(false));
        body.addView(systemCard, spaced(0, 0, 0, 20));

        section("背屏");
        LinearLayout rearCard = ui.card();
        option(rearCard, Options.REAR_PAYMENT, "付款码背屏投送");
        ui.addDivider(rearCard);
        option(rearCard, Options.REAR_TRANSIT, "乘车码背屏投送");
        body.addView(rearCard, spaced(0, 0, 0, 20));

        section("界面交互");
        LinearLayout uiCard = ui.card();
        // 第三方输入法全面屏优化（底部切换栏开关跟随本选项并隐藏）
        Switch imeSwitch = ui.switchRow(uiCard, "第三方输入法全面屏优化", Options.enabled(this, Options.THIRD_PARTY_IME), (v, checked) -> {
            if (rendering || !connected) return;
            BridgeClient.send(this, BridgeClient.SET_OPTION,
                new Intent().putExtra("key", Options.THIRD_PARTY_IME).putExtra("value", checked), this::showResult);
            BridgeClient.send(this, BridgeClient.SET_OPTION,
                new Intent().putExtra("key", Options.IME_SWITCH_LIST).putExtra("value", checked), null);
        });
        options.put(Options.THIRD_PARTY_IME, imeSwitch);
        imeSwitch.setEnabled(false);
        ui.addDivider(uiCard);

        option(uiCard, Options.HEADSET_SOUND, "耳机音效自动切换");
        ui.addDivider(uiCard);
        option(uiCard, Options.COPY, "截图自动复制");
        ui.addDivider(uiCard);
        option(uiCard, Options.HIDE_STATUS, "截图隐藏状态栏");
        ui.addDivider(uiCard);

        // 通知中心天气（天气跟随城市默认开启并隐藏独立选项）
        Switch weatherSwitch = ui.switchRow(uiCard, "通知中心天气", Options.enabled(this, Options.WEATHER), (v, checked) -> {
            if (rendering || !connected) return;
            BridgeClient.send(this, BridgeClient.SET_OPTION,
                new Intent().putExtra("key", Options.WEATHER).putExtra("value", checked), this::showResult);
            if (checked) {
                BridgeClient.send(this, BridgeClient.SET_OPTION,
                    new Intent().putExtra("key", Options.CITY).putExtra("value", true), null);
            }
        });
        options.put(Options.WEATHER, weatherSwitch);
        weatherSwitch.setEnabled(false);
        ui.addDivider(uiCard);

        option(uiCard, Options.HIDE_EDIT, "隐藏控制中心编辑按钮");
        body.addView(uiCard, spaced(0, 0, 0, 20));

        section("管理与系统");
        LinearLayout manageCard = ui.card();
        hideLauncher = ui.switchRow(manageCard, "隐藏桌面图标", isLauncherHidden(), (v, checked) -> {
            if (updatingLauncher) return;
            try {
                getPackageManager().setComponentEnabledSetting(launcherComponent(),
                    checked ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            } catch (RuntimeException failure) {
                updatingLauncher = true;
                hideLauncher.setChecked(isLauncherHidden());
                updatingLauncher = false;
                toast("无法修改桌面图标状态，请重试");
            }
        });
        ui.addDivider(manageCard);
        arrowRow(manageCard, "重启系统界面", "", v -> restartSystemUi());
        ui.addDivider(manageCard);
        arrowRow(manageCard, "LSPosed 模块管理器", "", v -> openManager());
        ui.addDivider(manageCard);
        arrowRow(manageCard, "Root 管理器", "", v -> openRootManager());
        body.addView(manageCard);
    }

    private View setupFixedHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(ui.background);
        int pageMargin = ui.dp(ToolboxUi.PAGE_MARGIN);
        header.setPadding(pageMargin, ui.dp(12), pageMargin, ui.dp(12));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = ui.text("AK工具箱", 24, ui.ink);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setAccessibilityHeading(true);
        titles.addView(title);

        TextView subtitle = ui.text(getDeviceModel() + " · " + getOsVersion(), 12, ui.muted);
        titles.addView(subtitle, spaced(0, 4, 0, 0));
        header.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout status = new LinearLayout(this);
        status.setOrientation(LinearLayout.HORIZONTAL);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setPaddingRelative(ui.dp(12), 0, 0, 0);

        statusDot = new View(this);
        statusDot.setBackground(ui.round(ui.muted, 4));
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(ui.dp(7), ui.dp(7));
        dotParams.setMarginEnd(ui.dp(6));
        status.addView(statusDot, dotParams);

        statusText = ui.text("检查中", 12, ui.muted);
        statusText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        status.addView(statusText);

        header.addView(status);
        return header;
    }

    private boolean isGoogleTileEnabled() {
        return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(PREF_GOOGLE_TILE, false);
    }

    private void setGoogleTileEnabled(boolean enabled) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(PREF_GOOGLE_TILE, enabled).apply();
    }

    @Override protected void onResume() {
        super.onResume();
        if (hideLauncher != null) {
            updatingLauncher = true;
            hideLauncher.setChecked(isLauncherHidden());
            updatingLauncher = false;
        }
        updateScreenTimeCount();
        updateBatteryStatsStatus();
        ChargeNotifications.cancelLegacyNotification(this);
        checkRootAccess();
        if (!restarting) BridgeClient.send(this, BridgeClient.QUERY, null, this::showResult);
    }

    private void updateBatteryStatsStatus() {
        boolean enabled = BatteryPrefs.isMonitorEnabled(this);
        if (enabled && !BatteryMonitorService.isRunning()) {
            BatteryMonitorService.start(this);
        }
        if (batteryStatsStatusText != null) {
            batteryStatsStatusText.setText(enabled ? "运行中" : "");
        }
    }

    private void updateScreenTimeCount() {
        if (screenTimeCountText == null) return;
        try {
            int count = ScreenTimeFilterProvider.selected(this).size();
            screenTimeCountText.setText(count > 0 ? count + " 个应用" : "");
        } catch (Throwable ignored) {
            screenTimeCountText.setText("");
        }
    }

    private ComponentName launcherComponent() {
        return new ComponentName(this, getPackageName() + ".LauncherActivity");
    }

    private boolean isLauncherHidden() {
        return getPackageManager().getComponentEnabledSetting(launcherComponent())
            == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    }

    private void checkRootAccess() {
        int request = ++rootCheckSequence;
        rootReady = false;
        SETTINGS_WORKER.execute(() -> {
            RootAccessCheck.Result result = RootAccessCheck.check(new String[] { "su", "-c", "id -u" }, 4000);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || request != rootCheckSequence) return;
                rootReady = result == RootAccessCheck.Result.GRANTED;
                if (result == RootAccessCheck.Result.NOT_GRANTED && !rootNoticeOpen) showRootReminder();
                if (rootReady && !legacyRestoreAttempted && BackgroundPolicy.hasPendingRestore(this)) {
                    legacyRestoreAttempted = true;
                    BackgroundPolicy.change(this, false, res -> {});
                }
            });
        });
    }

    private void option(LinearLayout group, String key, String label) {
        Switch control = ui.switchRow(group, label, Options.enabled(this, key), (v, checked) -> {
            if (rendering || !connected) return;
            BridgeClient.send(this, BridgeClient.SET_OPTION,
                new Intent().putExtra("key", key).putExtra("value", checked), this::showResult);
        });
        options.put(key, control);
        control.setEnabled(false);
    }

    private void showResult(Intent result) {
        if (isFinishing() || isDestroyed()) return;
        connected = result.getBooleanExtra("connected", false);
        if (connected) {
            statusDot.setBackground(ui.round(ui.success, 4));
            statusText.setText("已激活");
            statusText.setTextColor(ui.success);
        } else {
            statusDot.setBackground(ui.round(ui.muted, 4));
            statusText.setText("未连接");
            statusText.setTextColor(ui.muted);
        }

        rendering = true;
        if (googleTileSwitch != null) {
            googleTileSwitch.setEnabled(connected && !restarting);
        }

        for (Map.Entry<String, Switch> entry : options.entrySet()) {
            entry.getValue().setEnabled(connected && !restarting && !(paymentBusy && Options.REAR_PAYMENT.equals(entry.getKey())));
            if (connected) entry.getValue().setChecked(result.getBooleanExtra(entry.getKey(), !Options.REAR_PAYMENT.equals(entry.getKey())));
        }
        rendering = false;

        String error = result.getStringExtra("error");
        if (error != null) toast(error);
    }

    private void restartSystemUi() {
        if (!connected || busy || restarting) {
            toast("模块未连接，无法重启系统界面");
            return;
        }
        restarting = true;
        if (googleTileSwitch != null) googleTileSwitch.setEnabled(false);
        for (Switch option : options.values()) option.setEnabled(false);
        toast("正在重启系统界面");
        BridgeClient.send(this, BridgeClient.RESTART_SYSTEM_UI, null, result -> {
            if (!result.getBooleanExtra("restarting", false) || result.hasExtra("error")) {
                restarting = false;
                showResult(result);
                return;
            }
            body.postDelayed(() -> {
                if (isFinishing() || isDestroyed()) return;
                restarting = false;
                BridgeClient.send(this, BridgeClient.QUERY, null, this::showResult);
            }, 2000);
        });
    }

    private void addGoogleTile() {
        BridgeClient.send(this, BridgeClient.ADD_GOOGLE_TILE, null, result -> {
            if (isFinishing() || isDestroyed()) return;
            String error = result.getStringExtra("error");
            if (!result.getBooleanExtra("connected", false) || error != null) {
                toast(error != null ? error : "模块未连接，无法添加 Google 服务磁贴");
                if (googleTileSwitch != null) {
                    rendering = true;
                    googleTileSwitch.setChecked(false);
                    setGoogleTileEnabled(false);
                    rendering = false;
                }
            } else {
                toast("已添加 Google 服务磁贴至控制中心");
            }
        });
    }

    private void openManager() {
        Intent intent = getPackageManager().getLaunchIntentForPackage("org.lsposed.manager");
        if (intent == null) toast("请从 LSPosed 通知或桌面快捷方式打开管理器");
        else startActivity(intent);
    }

    private void openTemperatureControl(boolean enable) {
        if (temperatureActionRunning) return;
        temperatureActionRunning = true;
        temperatureStatusText.setText(enable ? "正在启用" : "正在连接");
        Context appContext = getApplicationContext();
        SETTINGS_WORKER.execute(() -> {
            ChargeBackend.Result state = enable ? ChargeBackend.enable(appContext) : ChargeBackend.open(appContext);
            runOnUiThread(() -> {
                temperatureActionRunning = false;
                if (isFinishing() || isDestroyed()) return;
                temperatureStatusText.setText("");
                switch (state) {
                    case READY -> startActivity(new Intent(this, dev.ak.toolbox.charge.SettingsActivity.class));
                    case SETUP_REQUIRED, LEGACY_CONFLICT -> showTemperatureSetup();
                    case MIGRATED -> showTemperatureMessage("已有充电设置和已完成的记录已复制。请在 KernelSU 移除旧的「亮屏快充」模块并重启，再回到温控设置启用后台。");
                    case UNSUPPORTED -> showTemperatureMessage("这套温控后台适用于使用 KernelSU 的小米 17 Pro。");
                    case ERROR, UPGRADE_REQUIRED -> showTemperatureMessage("温控后台未就绪。请确认 KernelSU 已为 AK工具箱授予 Root 权限，然后重试。");
                }
            });
        });
    }

    private void showTemperatureSetup() {
        new AlertDialog.Builder(this)
            .setTitle("启用温控后台")
            .setMessage("后台通过 KernelSU 随手机开机启动，可在温控设置中停用。如果旧模块还在，会先复制设置和已完成的充电记录。")
            .setPositiveButton("启用后台", (dialog, which) -> openTemperatureControl(true))
            .setNegativeButton("取消", null)
            .show();
    }

    private void showTemperatureMessage(String message) {
        new AlertDialog.Builder(this)
            .setTitle("温控设置")
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show();
    }

    private void showRootReminder() {
        rootNoticeOpen = true;
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20));
        panel.setBackground(ui.outline(16));

        TextView title = ui.text("请授予 Root 权限", 20, ui.ink);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        panel.addView(title, spaced(0, 0, 0, 8));

        TextView detail = ui.text("部分高级操作需要 Root 授权。请在 KernelSU 或其他 Root 管理器中为 AK工具箱开启超级用户权限。", 13, ui.muted);
        detail.setLineSpacing(ui.dp(2), 1f);
        panel.addView(detail, spaced(0, 0, 0, 16));

        Button open = rootDialogButton("打开 Root 管理器", true);
        Button authorized = rootDialogButton("我已授权", false);
        Button later = rootDialogButton("稍后", false);
        panel.addView(open, spaced(0, 0, 0, 8));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -2, 1);
        left.setMarginEnd(ui.dp(4));
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -2, 1);
        right.setMarginStart(ui.dp(4));
        actions.addView(authorized, left);
        actions.addView(later, right);
        panel.addView(actions, new LinearLayout.LayoutParams(-1, -2));

        AlertDialog dialog = new AlertDialog.Builder(this).setView(panel).create();
        open.setOnClickListener(v -> {
            openRootManager();
            dialog.dismiss();
        });
        authorized.setOnClickListener(v -> { dialog.dismiss(); checkRootAccess(); });
        later.setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(ignored -> rootNoticeOpen = false);
        dialog.setOnShowListener(ignored -> {
            if (dialog.getWindow() == null) return;
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = Math.min(getResources().getDisplayMetrics().widthPixels - ui.dp(40), ui.dp(380));
            dialog.getWindow().setLayout(width, -2);
        });
        dialog.show();
    }

    private Button rootDialogButton(String label, boolean primary) {
        Button control = new Button(this);
        control.setText(label);
        control.setTextSize(14);
        control.setAllCaps(false);
        control.setMinHeight(ui.dp(48));
        control.setTextColor(primary ? ui.onAccent : ui.accent);
        control.setBackground(ui.round(primary ? ui.accent : ui.soft, 12));
        control.setStateListAnimator(null);
        control.setElevation(0);
        return control;
    }

    private boolean openRootManager() {
        for (String pkg : new String[] { "me.weishu.kernelsu", "com.topjohnwu.magisk", "me.bmax.apatch" }) {
            Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) continue;
            try { startActivity(intent); return true; }
            catch (RuntimeException ignored) { }
        }
        toast("未找到常见 Root 管理器");
        return false;
    }

    private void section(String title) {
        body.addView(ui.heading(title), spaced(4, 4, 4, 8));
    }

    private TextView arrowRow(LinearLayout group, String title, String value, View.OnClickListener onClick) {
        LinearLayout row = ui.settingsRow();
        TextView label = ui.text(title, 14, ui.ink);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));

        TextView valueView = ui.text(value, 12, ui.muted);
        valueView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        row.addView(valueView, new LinearLayout.LayoutParams(-2, -2));

        TextView arrow = ui.text("›", 20, ui.muted);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        arrow.setPaddingRelative(ui.dp(8), 0, 0, ui.dp(1));
        row.addView(arrow, new LinearLayout.LayoutParams(-2, -2));

        row.setOnClickListener(onClick);
        group.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return valueView;
    }

    private LinearLayout.LayoutParams spaced(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(ui.dp(left), ui.dp(top), ui.dp(right), ui.dp(bottom));
        return params;
    }

    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_SHORT).show(); }

    private static String getDeviceModel() {
        String market = getProp("ro.product.marketname");
        if (!market.isEmpty()) return market;
        String model = Build.MODEL;
        return model != null && !model.isEmpty() ? model : "小米设备";
    }

    private static String getOsVersion() {
        String inc = getProp("ro.mi.os.version.incremental");
        if (!inc.isEmpty()) return inc;
        String binc = Build.VERSION.INCREMENTAL;
        if (binc != null && !binc.isEmpty()) return binc;
        String os = getProp("ro.mi.os.version.name");
        if (!os.isEmpty()) return os;
        return "Android " + Build.VERSION.RELEASE;
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            return (String) get.invoke(null, key, "");
        } catch (Throwable ignored) {
            return "";
        }
    }
}
