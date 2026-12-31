package dev.ak.toolbox.charge;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.text.DateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import dev.ak.toolbox.R;

public final class ChargingHistoryPanel {
    private static final long REFRESH_MS = 12_000;
    private static final String PREFS = "charging_history_panel";
    private static final String SHOW_CURRENT = "show_current";

    private final Activity activity;
    private final SettingsActivity.Palette palette;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::load;
    private final Consumer<Boolean> busyListener;

    private List<ChargingHistory.Session> sessions = Collections.emptyList();
    private List<ChargingHistory.Sample> samples = Collections.emptyList();
    private Future<?> pending;
    private boolean active;
    private boolean showCurrent;
    private int generation;
    private String sessionId = "";
    private long selectedTime = -1;
    private int sampleIndex;

    private final LinearLayout root;
    private Button sessionPicker;
    private ChargingHistoryPicker historyPicker;
    private TextView status;
    private LinearLayout chartGroup;
    private ChargingHistoryChart[] charts;
    private TextView metricTitle;
    private ImageButton metricToggle;
    private TextView metricValue;
    private FrameLayout readoutPanel;
    private LinearLayout readout;
    private TextView timeValue;
    private TextView currentValue;
    private TextView voltageValue;
    private TextView stageValue;

    public ChargingHistoryPanel(Activity activity, Bundle savedState, Consumer<Boolean> busyListener) {
        this.activity = activity;
        this.busyListener = busyListener;
        if (savedState != null) {
            sessionId = savedState.getString("charge_session", "");
            selectedTime = savedState.getLong("charge_selected_time", -1);
        }
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        showCurrent = prefs.getBoolean(SHOW_CURRENT, false);
        palette = new SettingsActivity.Palette((activity.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
        root = buildRoot();
    }

    public View getView() {
        return root;
    }

    public void setActive(boolean nowActive) {
        if (active == nowActive) {
            return;
        }
        active = nowActive;
        if (active) {
            load();
        } else {
            pause();
        }
    }

    public void reload() {
        if (active) {
            load();
        }
    }

    public void saveState(Bundle out) {
        out.putString("charge_session", sessionId);
        out.putLong("charge_selected_time", selectedTime);
    }

    public void destroy() {
        pause();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }

    private void pause() {
        if (historyPicker != null) {
            historyPicker.dismiss();
            historyPicker = null;
        }
        generation++;
        main.removeCallbacks(refresh);
        if (pending != null) {
            pending.cancel(true);
            pending = null;
        }
        notifyBusy(false);
    }

    private void notifyBusy(boolean busy) {
        if (busyListener != null) {
            busyListener.accept(busy);
        }
    }

    private LinearLayout buildRoot() {
        LinearLayout container = column();
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        container.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout content = column();
        content.setPadding(dp(18), dp(6), dp(18), dp(12));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        sessionPicker = new Button(activity);
        sessionPicker.setAllCaps(false);
        sessionPicker.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        sessionPicker.setTextSize(16);
        sessionPicker.setTextColor(palette.ink);
        sessionPicker.setMinHeight(dp(54));
        sessionPicker.setLetterSpacing(0);
        sessionPicker.setPadding(dp(16), dp(10), dp(16), dp(10));
        sessionPicker.setStateListAnimator(null);
        sessionPicker.setElevation(0);
        sessionPicker.setBackground(touchSurface());
        sessionPicker.setOnClickListener(view -> chooseSession());
        sessionPicker.setVisibility(View.GONE);
        content.addView(sessionPicker, new LinearLayout.LayoutParams(-1, -2));

        status = textView("", 14, palette.muted);
        status.setPadding(dp(4), dp(12), dp(4), dp(9));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        content.addView(status, new LinearLayout.LayoutParams(-1, -2));

        chartGroup = column();
        chartGroup.setVisibility(View.GONE);
        content.addView(chartGroup, new LinearLayout.LayoutParams(-1, -2, 1));
        charts = new ChargingHistoryChart[]{
                addChart(ChargingHistoryChart.Metric.POWER),
                addChart(ChargingHistoryChart.Metric.PERCENT),
                addChart(ChargingHistoryChart.Metric.TEMPERATURE)
        };
        updateMainMetric();
        container.addView(buildReadout(), new LinearLayout.LayoutParams(-1, -2));
        return container;
    }

    private ChargingHistoryChart addChart(ChargingHistoryChart.Metric metric) {
        LinearLayout card = column();
        card.setBackground(surface());
        card.setPadding(dp(13), dp(10), dp(13), dp(9));
        ChargingHistoryChart chart = new ChargingHistoryChart(activity, palette, metric,
                index -> showSample(index, true));
        if (metric == ChargingHistoryChart.Metric.POWER) {
            card.addView(buildMetricHeader(), new LinearLayout.LayoutParams(-1, -2));
            card.addView(chart, new LinearLayout.LayoutParams(-1, -2, 1));
        } else {
            card.addView(chart, new LinearLayout.LayoutParams(-1, -1));
        }
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2, 1);
        cardParams.topMargin = dp(9);
        chartGroup.addView(card, cardParams);
        return chart;
    }

    private LinearLayout buildMetricHeader() {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        View.OnLayoutChangeListener alignText = (view, left, top, right, bottom,
                                                 oldLeft, oldTop, oldRight, oldBottom) -> centerMetricText((TextView) view);
        metricTitle = textView("", 15, palette.ink);
        metricTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        metricTitle.setIncludeFontPadding(false);
        metricTitle.setAccessibilityHeading(true);
        metricTitle.addOnLayoutChangeListener(alignText);
        row.addView(metricTitle, new LinearLayout.LayoutParams(0, -2, 1));

        metricToggle = new ImageButton(activity);
        metricToggle.setImageResource(R.drawable.ic_charge_metric_swap);
        metricToggle.setImageTintList(ColorStateList.valueOf(palette.accent));
        metricToggle.setScaleType(ImageView.ScaleType.CENTER);
        metricToggle.setPadding(0, 0, 0, 0);
        metricToggle.setStateListAnimator(null);
        GradientDrawable buttonBackground = new GradientDrawable();
        buttonBackground.setShape(GradientDrawable.OVAL);
        buttonBackground.setColor(palette.selection);
        RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(palette.ripple), buttonBackground, null);
        metricToggle.setBackground(new InsetDrawable(ripple, dp(10)));
        metricToggle.setOnClickListener(view -> {
            showCurrent = !showCurrent;
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(SHOW_CURRENT, showCurrent).apply();
            updateMainMetric();
            showSample(sampleIndex, false);
        });
        LinearLayout.LayoutParams toggleParams = new LinearLayout.LayoutParams(dp(48), dp(48));
        toggleParams.setMarginStart(dp(6));
        row.addView(metricToggle, toggleParams);

        metricValue = textView("—", 20, palette.accent);
        metricValue.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        metricValue.setIncludeFontPadding(false);
        metricValue.setGravity(Gravity.END);
        metricValue.addOnLayoutChangeListener(alignText);
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(-2, -2);
        valueParams.setMarginStart(dp(2));
        row.addView(metricValue, valueParams);
        return row;
    }

    private void updateMainMetric() {
        ChargingHistoryChart.Metric metric = showCurrent
                ? ChargingHistoryChart.Metric.CURRENT : ChargingHistoryChart.Metric.POWER;
        charts[0].setMainMetric(metric);
        metricTitle.setText(metric.title);
        centerMetricText(metricTitle);
        String action = showCurrent ? "切换为电池侧估算功率" : "切换为电池电流";
        metricToggle.setContentDescription(action);
        metricToggle.setTooltipText(action);
        updateMetricValue();
    }

    private void updateMetricValue() {
        metricValue.setText(charts[0].selectedValue());
        centerMetricText(metricValue);
    }

    private static void centerMetricText(TextView textView) {
        if (textView.getLineCount() != 1 || textView.getHeight() == 0) {
            textView.setTranslationY(0);
            return;
        }
        String text = textView.getText().toString();
        Rect ink = new Rect();
        textView.getPaint().getTextBounds(text, 0, text.length(), ink);
        textView.setTranslationY(textView.getHeight() / 2f - textView.getBaseline() - ink.exactCenterY());
    }

    private FrameLayout buildReadout() {
        readoutPanel = new FrameLayout(activity);
        readoutPanel.setPadding(dp(18), 0, dp(18), dp(8));
        readoutPanel.setVisibility(View.GONE);
        LinearLayout card = column();
        card.setBackground(surface());
        readoutPanel.addView(card, new FrameLayout.LayoutParams(-1, -2));
        readout = new LinearLayout(activity);
        readout.setGravity(Gravity.CENTER_VERTICAL);
        readout.setPadding(0, dp(8), 0, dp(4));
        readout.setFocusable(true);
        readout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        card.addView(readout, new LinearLayout.LayoutParams(-1, -2));
        timeValue = addReading("选中时刻", palette.accent, false);
        currentValue = addReading("电流", palette.ink, true);
        voltageValue = addReading("电压", palette.ink, true);
        stageValue = textView("", 13, palette.ink);
        stageValue.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        stageValue.setPadding(dp(13), 0, dp(13), dp(8));
        stageValue.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(stageValue, new LinearLayout.LayoutParams(-1, -2));
        makeReadoutAdjustable();
        return readoutPanel;
    }

    private TextView addReading(String label, int color, boolean divider) {
        if (divider) {
            View rule = new View(activity);
            rule.setBackgroundColor(palette.line);
            readout.addView(rule, new LinearLayout.LayoutParams(dp(1), -1));
        }
        LinearLayout cell = column();
        cell.setPadding(dp(13), 0, dp(8), 0);
        cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        cell.addView(textView(label, 12, palette.muted), new LinearLayout.LayoutParams(-1, -2));
        TextView value = textView("—", 17, color);
        value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        value.setPadding(0, dp(2), 0, 0);
        cell.addView(value, new LinearLayout.LayoutParams(-1, -2));
        readout.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
        return value;
    }

    private void makeReadoutAdjustable() {
        readout.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                if (samples.size() < 2) {
                    return;
                }
                info.setClassName("android.widget.SeekBar");
                info.setScrollable(true);
                info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
                        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0, samples.size() - 1, sampleIndex));
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
                if (sampleIndex > 0) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
                }
                if (sampleIndex + 1 < samples.size()) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                }
            }

            @Override
            public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                    return moveSelection(sampleIndex - 1);
                }
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                    return moveSelection(sampleIndex + 1);
                }
                if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId()
                        && args != null && args.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)) {
                    return moveSelection(Math.round(args.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)));
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
        readout.setOnKeyListener((view, key, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            if (key == KeyEvent.KEYCODE_DPAD_LEFT) {
                return moveSelection(sampleIndex - 1);
            }
            return key == KeyEvent.KEYCODE_DPAD_RIGHT && moveSelection(sampleIndex + 1);
        });
    }

    private boolean moveSelection(int index) {
        if (index < 0 || index >= samples.size()) {
            return false;
        }
        showSample(index, true);
        return true;
    }

    private void load() {
        if (!active || pending != null) {
            return;
        }
        main.removeCallbacks(refresh);
        notifyBusy(true);
        if (chartGroup.getVisibility() != View.VISIBLE) {
            showStatus("正在读取充电记录…");
        }
        Context context = activity.getApplicationContext();
        String requestedId = sessionId;
        int token = ++generation;
        pending = worker.submit(() -> {
            try {
                List<ChargingHistory.Session> history = ChargingHistory.list(context);
                ChargingHistory.Session session = resolveSession(history, requestedId);
                List<ChargingHistory.Sample> points = session == null
                        ? Collections.emptyList() : ChargingHistory.samples(context, session.id);
                main.post(() -> showHistory(token, history, session, points));
            } catch (IOException error) {
                main.post(() -> showError(token, requestedId, error.getMessage()));
            }
        });
    }

    private void chooseSession() {
        if (sessions.size() < 2 || (historyPicker != null && historyPicker.isShowing())) {
            return;
        }
        String range = chartGroup.getVisibility() == View.VISIBLE ? chargeRange(samples) : "";
        ChargingHistoryPicker picker = new ChargingHistoryPicker(activity, palette, sessions, sessionId,
                range, this::selectSession);
        historyPicker = picker;
        picker.setOnDismissListener(dialog -> {
            if (historyPicker == picker) {
                historyPicker = null;
            }
        });
        picker.show();
    }

    private void selectSession(ChargingHistory.Session session) {
        if (session.id.equals(sessionId)) {
            return;
        }
        if (pending != null) {
            pending.cancel(true);
            pending = null;
        }
        sessionId = session.id;
        selectedTime = -1;
        updateSessionPicker(session, session.durationSeconds, Collections.emptyList());
        setChartsVisible(false);
        load();
    }

    private boolean completeRead(int token) {
        if (!active || token != generation) {
            return false;
        }
        pending = null;
        notifyBusy(false);
        return true;
    }

    private void showHistory(int token, List<ChargingHistory.Session> history,
                             ChargingHistory.Session session, List<ChargingHistory.Sample> points) {
        if (!completeRead(token)) {
            return;
        }
        sessions = history;
        samples = points;
        if (session == null || !session.id.equals(sessionId)) {
            selectedTime = -1;
        }
        sessionId = session == null ? "" : session.id;
        sessionPicker.setVisibility(session == null ? View.GONE : View.VISIBLE);
        if (session != null) {
            long duration = points.isEmpty() ? session.durationSeconds
                    : Math.max(session.durationSeconds, points.get(points.size() - 1).elapsedSeconds);
            updateSessionPicker(session, duration, points);
            for (ChargingHistoryChart chart : charts) {
                chart.setSamples(points, duration);
            }
        }
        setChartsVisible(!points.isEmpty());
        if (session == null) {
            showStatus("还没有充电记录，插入有线充电器后自动记录");
        } else if (points.isEmpty()) {
            showStatus(session.active ? "正在等待第一个采样点…" : "这次充电没有可用的采样记录");
        } else {
            showStatus("");
            showSample(selectedTime < 0 ? points.size() - 1
                    : ChargingHistoryChart.nearestSample(points, selectedTime), false);
        }
        scheduleRefresh(session);
    }

    private void showError(int token, String requestedId, String message) {
        if (completeRead(token)) {
            showStatus(message == null || message.isEmpty() ? "未启用温控后台或暂无充电记录" : message);
            scheduleRefresh(resolveSession(sessions, requestedId));
        }
    }

    private void scheduleRefresh(ChargingHistory.Session session) {
        if (active && (session == null || session.active)) {
            main.postDelayed(refresh, REFRESH_MS);
        }
    }

    private static ChargingHistory.Session resolveSession(List<ChargingHistory.Session> records, String id) {
        for (ChargingHistory.Session session : records) {
            if (session.id.equals(id)) {
                return session;
            }
        }
        return records.isEmpty() ? null : records.get(0);
    }

    private void setChartsVisible(boolean shown) {
        int visibility = shown ? View.VISIBLE : View.GONE;
        chartGroup.setVisibility(visibility);
        readoutPanel.setVisibility(visibility);
    }

    private void updateSessionPicker(ChargingHistory.Session session, long duration,
                                     List<ChargingHistory.Sample> points) {
        String title = sessionStart(session);
        String summary = ChargingHistoryActivity.elapsed(duration);
        String range = chargeRange(points);
        if (!range.isEmpty()) {
            summary += "  ·  " + range;
        }
        String label = title + "\n" + summary;
        SpannableString displayed = new SpannableString(label);
        displayed.setSpan(new StyleSpan(Typeface.BOLD), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        displayed.setSpan(new RelativeSizeSpan(0.80f), title.length() + 1, label.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        displayed.setSpan(new ForegroundColorSpan(palette.muted), title.length() + 1, label.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sessionPicker.setText(displayed);
        boolean selectable = sessions.size() > 1;
        Drawable arrow = selectable ? activity.getDrawable(R.drawable.ic_history_dropdown) : null;
        if (arrow != null) {
            arrow.setTint(palette.muted);
        }
        sessionPicker.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, arrow, null);
        sessionPicker.setEnabled(selectable);
    }

    private static String chargeRange(List<ChargingHistory.Sample> points) {
        Integer first = null;
        Integer last = null;
        for (ChargingHistory.Sample point : points) {
            if (point.percent != null) {
                if (first == null) {
                    first = point.percent;
                }
                last = point.percent;
            }
        }
        return first == null ? "" : first + "% → " + last + "%";
    }

    private static String sessionStart(ChargingHistory.Session session) {
        String start = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(new Date(session.startedAtSeconds * 1000));
        return session.active ? "进行中 · " + start : start;
    }

    private void showSample(int index, boolean fromUser) {
        if (index >= samples.size() || index < 0) {
            return;
        }
        ChargingHistory.Sample sample = samples.get(index);
        sampleIndex = index;
        if (fromUser) {
            selectedTime = sample.elapsedSeconds;
        }
        String time = ChargingHistoryActivity.elapsed(sample.elapsedSeconds);
        String current = sample.currentMicroA == null ? "—" : String.format(
                Locale.getDefault(), "%,d mA", Math.round(sample.currentMicroA / 1000.0));
        String voltage = sample.voltageMicroV == null ? "—" : String.format(
                Locale.getDefault(), "%.3f V", sample.voltageMicroV / 1e6);
        timeValue.setText(time);
        currentValue.setText(current);
        voltageValue.setText(voltage);
        for (ChargingHistoryChart chart : charts) {
            chart.select(index);
        }
        updateMetricValue();
        stageValue.setText(ChargingHistoryStage.from(sample).describe(sample));
    }

    private void showStatus(String message) {
        status.setText(message);
        status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView textView(String text, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private RippleDrawable touchSurface() {
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple), surface(), null);
    }

    private GradientDrawable surface() {
        GradientDrawable background = new GradientDrawable();
        background.setColor(palette.surface);
        background.setCornerRadius(dp(18));
        background.setStroke(dp(1), palette.line);
        return background;
    }

    private int dp(float value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
