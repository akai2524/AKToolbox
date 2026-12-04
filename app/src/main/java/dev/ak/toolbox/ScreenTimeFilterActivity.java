package dev.ak.toolbox;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ScreenTimeFilterActivity extends Activity {
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final List<App> all = new ArrayList<>(), visible = new ArrayList<>();
    private final LruCache<String, Drawable> icons = new LruCache<>(80);
    private ToolboxUi ui;
    private Set<String> selected;
    private boolean showSystem;
    private boolean appsLoaded;
    private String search = "";
    private TextView selectedCount;
    private TextView visibleCount;
    private TextView empty;
    private AppAdapter adapter;

    private record App(String packageName, String label, boolean system) {}

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new ToolboxUi(this);
        selected = ScreenTimeFilterProvider.selected(this);

        int pageMargin = dp(ToolboxUi.PAGE_MARGIN);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.background);
        root.setPadding(pageMargin, dp(12), pageMargin, dp(16));
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(pageMargin + bars.left, bars.top + dp(12),
                pageMargin + bars.right, bars.bottom + dp(16));
            return insets;
        });

        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setGravity(Gravity.CENTER_VERTICAL);

        BackButton backBtn = new BackButton(this);
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(dp(40), dp(48));
        backParams.setMarginEnd(dp(8));
        backBtn.setOnClickListener(v -> finish());
        navBar.addView(backBtn, backParams);

        TextView title = ui.text("屏幕时间隐藏", 23, ui.ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        navBar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        selectedCount = ui.text("已选 " + selected.size(), 12, ui.muted);
        navBar.addView(selectedCount);
        root.addView(navBar, margin(0, 0, 0, 16));

        EditText query = new EditText(this);
        query.setSingleLine(true);
        query.setTextColor(ui.ink);
        query.setHintTextColor(ui.muted);
        query.setHint("搜索应用或包名");
        query.setTextSize(13);
        query.setBackground(ui.outline(13));
        query.setPaddingRelative(dp(14), dp(8), dp(14), dp(8));
        query.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0);
        query.setCompoundDrawablePadding(dp(8));
        query.setMinHeight(dp(45));
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                search = s.toString().trim().toLowerCase(Locale.ROOT);
                refresh();
            }
            @Override public void afterTextChanged(Editable e) { }
        });
        root.addView(query, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout settings = ui.card();
        ui.switchRow(settings, "启用隐藏过滤", ScreenTimeFilterProvider.preferences(this)
            .getBoolean(ScreenTimeFilterProvider.ENABLED, false), (button, checked) -> {
                if (!ScreenTimeFilterProvider.preferences(this).edit()
                        .putBoolean(ScreenTimeFilterProvider.ENABLED, checked).commit()) {
                    button.setOnCheckedChangeListener(null);
                    button.setChecked(!checked);
                    toast("保存失败，请重试");
                    recreate();
                }
            });
        ui.addDivider(settings);
        ui.switchRow(settings, "包含系统应用", false, (button, checked) -> {
            showSystem = checked;
            refresh();
        });
        root.addView(settings, margin(0, 14, 0, 20));

        LinearLayout listHeader = new LinearLayout(this);
        listHeader.setGravity(Gravity.CENTER_VERTICAL);
        listHeader.addView(ui.heading("应用列表"), new LinearLayout.LayoutParams(0, -2, 1));
        visibleCount = ui.text("", 11, ui.muted);
        listHeader.addView(visibleCount);
        root.addView(listHeader, margin(3, 0, 3, 10));

        ListView list = new ListView(this);
        list.setDivider(new InsetDrawable(new ColorDrawable(ui.divider), dp(57), 0, dp(16), 0));
        list.setDividerHeight(dp(1));
        list.setClipToPadding(false);
        list.setBackground(ui.outline(16));
        list.setClipToOutline(true);
        adapter = new AppAdapter();
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

        empty = ui.text("正在读取应用列表…", 14, ui.muted);
        empty.setGravity(Gravity.CENTER);
        empty.setBackground(ui.outline(16));
        root.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setEmptyView(empty);
        loadApps();
    }

    private void loadApps() {
        loader.execute(() -> {
            PackageManager pm = getPackageManager();
            List<App> found = new ArrayList<>();
            try {
                for (ApplicationInfo info : pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))) {
                    CharSequence label = pm.getApplicationLabel(info);
                    boolean system = (info.flags & (ApplicationInfo.FLAG_SYSTEM
                        | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
                    found.add(new App(info.packageName, label == null ? info.packageName : label.toString(), system));
                }
                found.sort(Comparator.comparing(a -> a.label().toLowerCase(Locale.ROOT)));
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    all.clear(); all.addAll(found);
                    appsLoaded = true;
                    empty.setText("没有符合条件的应用");
                    refresh();
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    empty.setText("无法读取应用列表，请返回后重试");
                });
            }
        });
    }

    private void refresh() {
        if (adapter == null) return;
        visible.clear();
        for (App app : all) {
            if (!showSystem && app.system()) continue;
            if (!search.isEmpty() && !app.label().toLowerCase(Locale.ROOT).contains(search)
                    && !app.packageName().toLowerCase(Locale.ROOT).contains(search)) continue;
            visible.add(app);
        }
        visible.sort(Comparator.comparing(app -> !selected.contains(app.packageName())));
        selectedCount.setText("已选 " + selected.size());
        if (appsLoaded) visibleCount.setText(visible.size() + " 个");
        adapter.notifyDataSetChanged();
    }

    private final class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return visible.size(); }
        @Override public App getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            App app = getItem(position);
            boolean isSelected = selected.contains(app.packageName());

            LinearLayout row = new LinearLayout(ScreenTimeFilterActivity.this);
            row.setPaddingRelative(dp(14), dp(8), dp(3), dp(8));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(65));
            ImageView icon = new ImageView(ScreenTimeFilterActivity.this);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            Drawable appIcon = icons.get(app.packageName());
            if (appIcon == null) {
                try { appIcon = getPackageManager().getApplicationIcon(app.packageName()); }
                catch (PackageManager.NameNotFoundException ignored) { appIcon = getPackageManager().getDefaultActivityIcon(); }
                icons.put(app.packageName(), appIcon);
            }
            icon.setImageDrawable(appIcon);
            LinearLayout.LayoutParams iconLayout = new LinearLayout.LayoutParams(dp(32), dp(32));
            iconLayout.setMarginEnd(dp(12));
            row.addView(icon, iconLayout);
            CheckBox check = new CheckBox(ScreenTimeFilterActivity.this);
            check.setButtonTintList(null);
            check.setButtonDrawable(R.drawable.screen_time_checkbox);
            check.setChecked(isSelected);
            check.setContentDescription("隐藏 " + app.label());
            LinearLayout labels = new LinearLayout(ScreenTimeFilterActivity.this);
            labels.setOrientation(LinearLayout.VERTICAL);
            TextView appName = ui.text(app.label(), 15, ui.ink);
            appName.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            appName.setSingleLine(true);
            appName.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(appName);
            TextView appPackage = ui.text(app.packageName(), 11, ui.muted);
            appPackage.setSingleLine(true);
            appPackage.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            labels.addView(appPackage);
            row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(check, new LinearLayout.LayoutParams(dp(48), dp(48)));
            check.setOnCheckedChangeListener((button, checked) -> {
                Set<String> next = ScreenTimeFilterProvider.selected(ScreenTimeFilterActivity.this);
                if (checked) next.add(app.packageName()); else next.remove(app.packageName());
                if (ScreenTimeFilterProvider.preferences(ScreenTimeFilterActivity.this).edit()
                        .putStringSet(ScreenTimeFilterProvider.PACKAGES, next).commit()) {
                    selected = next;
                    refresh();
                } else {
                    button.setOnCheckedChangeListener(null);
                    button.setChecked(!checked);
                    toast("保存失败，请重试");
                }
            });
            row.setOnClickListener(v -> check.performClick());
            return row;
        }
    }

    private LinearLayout.LayoutParams margin(int l, int t, int r, int b) {
        LinearLayout.LayoutParams result = new LinearLayout.LayoutParams(-1, -2);
        result.setMargins(dp(l), dp(t), dp(r), dp(b)); return result;
    }
    private int dp(float value) { return ui.dp(value); }
    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_LONG).show(); }
    @Override protected void onDestroy() { loader.shutdownNow(); super.onDestroy(); }

    private final class BackButton extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        BackButton(Activity context) {
            super(context);
            bgPaint.setColor(ui.soft);
            bgPaint.setStyle(Paint.Style.FILL);
            arrowPaint.setColor(ui.accent);
            arrowPaint.setStyle(Paint.Style.STROKE);
            arrowPaint.setStrokeWidth(dp(2.2f));
            arrowPaint.setStrokeCap(Paint.Cap.ROUND);
            arrowPaint.setStrokeJoin(Paint.Join.ROUND);
            setClickable(true);
            setFocusable(true);
            setContentDescription("返回");
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f;
            float cy = h / 2f;
            float halfSize = dp(18);
            float corner = dp(12);
            canvas.drawRoundRect(cx - halfSize, cy - halfSize, cx + halfSize, cy + halfSize,
                corner, corner, bgPaint);
            float arrowW = dp(4f);
            float arrowH = dp(6.5f);
            path.reset();
            path.moveTo(cx + arrowW * 0.5f, cy - arrowH);
            path.lineTo(cx - arrowW * 0.5f, cy);
            path.lineTo(cx + arrowW * 0.5f, cy + arrowH);
            canvas.drawPath(path, arrowPaint);
        }
    }
}
