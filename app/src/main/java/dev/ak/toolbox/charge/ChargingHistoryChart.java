package dev.ak.toolbox.charge;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

final class ChargingHistoryChart extends View {
    interface OnSampleSelected {
        void select(int index);
    }

    enum Metric {
        POWER("电池侧估算功率", " W", 4, 135),
        CURRENT("电池电流", " mA", 4, 135),
        PERCENT("电量", "%", 4, 116),
        TEMPERATURE("电池温度", " °C", 3, 130);

        final String title;
        final String unit;
        final int intervals;
        final int heightDp;

        Metric(String title, String unit, int intervals, int heightDp) {
            this.title = title;
            this.unit = unit;
            this.intervals = intervals;
            this.heightDp = heightDp;
        }

        double value(ChargingHistory.Sample sample) {
            switch (this) {
                case PERCENT:
                    return sample.percent == null ? Double.NaN : sample.percent;
                case TEMPERATURE:
                    return sample.temperatureDeciC == null ? Double.NaN : sample.temperatureDeciC / 10.0;
                case POWER:
                    return sample.currentMicroA == null || sample.voltageMicroV == null
                            ? Double.NaN : (double) sample.currentMicroA * sample.voltageMicroV / 1e12;
                case CURRENT:
                    return sample.currentMicroA == null ? Double.NaN : sample.currentMicroA / 1000.0;
                default:
                    throw new AssertionError(this);
            }
        }

        String reading(ChargingHistory.Sample sample) {
            double value = value(sample);
            if (Double.isNaN(value)) {
                return "—";
            }
            if (this == CURRENT) {
                return String.format(Locale.getDefault(), "%,d%s", Math.round(value), unit);
            }
            return String.format(Locale.getDefault(), this == PERCENT ? "%.0f%s" : "%.1f%s", value, unit);
        }

        boolean isElectrical() {
            return this == POWER || this == CURRENT;
        }
    }

    private static final class Axis {
        private static final int[] STEPS = {1, 2, 3, 4, 5, 10};
        final String[] labels;
        final double min;
        final double max;

        Axis(Metric metric, List<ChargingHistory.Sample> samples) {
            if (metric == Metric.PERCENT) {
                min = 0;
                max = 100;
            } else {
                double low = metric.isElectrical() ? 0 : Double.POSITIVE_INFINITY;
                double high = metric.isElectrical() ? 0 : Double.NEGATIVE_INFINITY;
                for (ChargingHistory.Sample sample : samples) {
                    double value = metric.value(sample);
                    if (!Double.isNaN(value)) {
                        low = Math.min(low, value);
                        high = Math.max(high, value);
                    }
                }
                if (!Double.isFinite(low)) {
                    low = 0;
                    high = 1;
                }
                if (metric == Metric.TEMPERATURE) {
                    low -= 0.5;
                    high += 0.5;
                }
                double step = niceStep((high - low) / metric.intervals);
                double first = Math.floor(low / step) * step;
                while (first + step * metric.intervals < high) {
                    step = niceStep(step * 1.01);
                    first = Math.floor(low / step) * step;
                }
                min = first;
                max = first + step * metric.intervals;
            }
            labels = new String[metric.intervals + 1];
            for (int index = 0; index < labels.length; index++) {
                double value = min + (max - min) * index / metric.intervals;
                labels[index] = String.format(Locale.getDefault(),
                        metric == Metric.CURRENT ? "%,.0f%s" : "%.0f%s", value, metric.unit);
            }
        }

        private static double niceStep(double minimum) {
            double magnitude = Math.pow(10, Math.floor(Math.log10(Math.max(1, minimum))));
            for (int multiplier : STEPS) {
                if (multiplier * magnitude >= minimum) {
                    return multiplier * magnitude;
                }
            }
            return 10 * magnitude;
        }
    }

    private static final class Series {
        Metric metric;
        final int color;
        final Path line = new Path();
        final Path dots = new Path();

        Series(Metric metric, int color) {
            this.metric = metric;
            this.color = color;
        }
    }

    private static final class StageSegment {
        final ChargingHistoryStage stage;
        final long start;
        final long end;

        StageSegment(ChargingHistoryStage stage, long start, long end) {
            this.stage = stage;
            this.start = start;
            this.end = end;
        }
    }

    private static final int TIME_INTERVALS = 4;
    private static final long GAP_AFTER_SECONDS = 35;
    private final SettingsActivity.Palette palette;
    private final OnSampleSelected listener;
    private final Series primary;
    private final Series secondary;
    private final boolean dark;
    private final Paint labels = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stageLabels = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titles = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint readings = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fills = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokes = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DashPathEffect cursorDashes;
    private final int touchSlop;
    private final List<StageSegment> stageSegments = new ArrayList<>();
    private final EnumSet<ChargingHistoryStage> stageLegend = EnumSet.noneOf(ChargingHistoryStage.class);
    private List<ChargingHistory.Sample> samples = Collections.emptyList();
    private Axis powerAxis;
    private Axis currentAxis;
    private Axis percentAxis;
    private Axis temperatureAxis;
    private long duration;
    private int selected;
    private float chartLeft;
    private float chartRight;
    private float chartTop;
    private float chartBottom;
    private float downX;
    private float downY;
    private boolean scrubbing;
    private boolean stackedHeading;

    ChargingHistoryChart(Context context, SettingsActivity.Palette palette, Metric metric,
                         OnSampleSelected listener) {
        super(context);
        this.palette = palette;
        this.listener = listener;
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int teal = dark ? 0xff79cdbb : 0xff147665;
        int copper = dark ? 0xfff0aa78 : 0xff984a25;
        int color = metric.isElectrical() ? palette.accent : metric == Metric.PERCENT ? teal : copper;
        primary = new Series(metric, color);
        secondary = metric.isElectrical()
                ? new Series(Metric.PERCENT, dark ? 0xff75a89d : 0xff68978d) : null;
        cursorDashes = new DashPathEffect(new float[]{dp(3), dp(3)}, 0);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setClickable(true);
        labels.setTextSize(sp(11));
        labels.setColor(palette.muted);
        stageLabels.setTextSize(sp(10));
        stageLabels.setColor(palette.ink);
        titles.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titles.setTextSize(sp(15));
        titles.setColor(palette.ink);
        readings.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        readings.setTextSize(sp(20));
        readings.setTextAlign(Paint.Align.RIGHT);
        readings.setColor(primary.color);
        strokes.setStyle(Paint.Style.STROKE);
        strokes.setStrokeJoin(Paint.Join.ROUND);
        strokes.setStrokeCap(Paint.Cap.ROUND);
        updateAxes();
    }

    void setSamples(List<ChargingHistory.Sample> samples, long duration) {
        int oldLegendRows = stageLegendRows(getWidth());
        this.samples = samples;
        this.duration = samples.isEmpty() ? duration
                : Math.max(duration, samples.get(samples.size() - 1).elapsedSeconds);
        selected = 0;
        updateAxes();
        if (secondary != null) {
            rebuildStageBand();
            if (oldLegendRows != stageLegendRows(getWidth())) {
                requestLayout();
            }
        }
        layoutPlot(getWidth(), getHeight());
        invalidate();
    }

    void select(int index) {
        selected = index;
        invalidate();
    }

    void setMainMetric(Metric metric) {
        if (secondary == null || !metric.isElectrical() || primary.metric == metric) {
            return;
        }
        primary.metric = metric;
        rebuildSeries(primary);
        invalidate();
    }

    String selectedValue() {
        return samples.isEmpty() ? "—" : primary.metric.reading(samples.get(selected));
    }

    String selectedReading() {
        return primary.metric.title + " " + selectedValue();
    }

    private void updateAxes() {
        powerAxis = new Axis(Metric.POWER, samples);
        currentAxis = new Axis(Metric.CURRENT, samples);
        percentAxis = new Axis(Metric.PERCENT, samples);
        temperatureAxis = new Axis(Metric.TEMPERATURE, samples);
    }

    private void rebuildStageBand() {
        stageSegments.clear();
        stageLegend.clear();
        if (samples.isEmpty()) {
            return;
        }
        ChargingHistoryStage stage = ChargingHistoryStage.UNKNOWN;
        long start = 0;
        for (ChargingHistory.Sample sample : samples) {
            ChargingHistoryStage next = ChargingHistoryStage.from(sample);
            if (next != stage) {
                addStageSegment(stage, start, sample.elapsedSeconds);
                stage = next;
                start = sample.elapsedSeconds;
            }
        }
        long lastSample = samples.get(samples.size() - 1).elapsedSeconds;
        if (duration - lastSample > GAP_AFTER_SECONDS && stage != ChargingHistoryStage.UNKNOWN) {
            addStageSegment(stage, start, lastSample + 1);
            addStageSegment(ChargingHistoryStage.UNKNOWN, lastSample + 1, duration);
        } else {
            addStageSegment(stage, start, duration);
        }
    }

    private void addStageSegment(ChargingHistoryStage stage, long start, long end) {
        if (end > start) {
            stageSegments.add(new StageSegment(stage, start, end));
            stageLegend.add(stage);
        }
    }

    private Axis axis(Metric metric) {
        switch (metric) {
            case POWER: return powerAxis;
            case CURRENT: return currentAxis;
            case PERCENT: return percentAxis;
            case TEMPERATURE: return temperatureAxis;
            default: throw new AssertionError(metric);
        }
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        stackedHeading = secondary == null
                && titles.measureText(primary.metric.title) + readings.measureText("−100.0 °C")
                        + dp(10) > width;
        float minimumHeight = plotTop() + axisFooterHeight(width) + dp(56);
        int height = (int) Math.ceil(Math.max(dp(primary.metric.heightDp), minimumHeight));
        setMeasuredDimension(width, resolveSize(height, heightSpec));
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        layoutPlot(width, height);
    }

    private void layoutPlot(int width, int height) {
        if (width == 0 || height == 0) {
            return;
        }
        // A chart without a right-hand axis reserves the same inset for the common time scale.
        float electricalAxisWidth = Math.max(axisWidth(powerAxis), axisWidth(currentAxis));
        chartLeft = dp(7) + Math.max(electricalAxisWidth,
                Math.max(axisWidth(percentAxis), axisWidth(temperatureAxis)));
        chartRight = width - dp(7) - axisWidth(percentAxis);
        chartTop = plotTop();
        chartBottom = Math.max(chartTop, height - axisFooterHeight(width));
        rebuildSeries(primary);
        if (secondary != null) {
            rebuildSeries(secondary);
        }
    }

    private float axisWidth(Axis scale) {
        float width = 0;
        for (String label : scale.labels) {
            width = Math.max(width, labels.measureText(label));
        }
        return width;
    }

    private void rebuildSeries(Series series) {
        series.line.reset();
        series.dots.reset();
        Axis scale = axis(series.metric);
        boolean drawing = false;
        boolean singlePoint = false;
        float previousX = 0;
        float previousY = 0;
        for (ChargingHistory.Sample sample : samples) {
            double value = series.metric.value(sample);
            if (Double.isNaN(value)) {
                if (singlePoint) {
                    series.dots.addCircle(previousX, previousY, dp(2.5f), Path.Direction.CW);
                }
                drawing = false;
                singlePoint = false;
                continue;
            }
            float x = x(sample.elapsedSeconds);
            float y = y(scale, value);
            if (drawing) {
                series.line.lineTo(x, y);
                singlePoint = false;
            } else {
                series.line.moveTo(x, y);
                drawing = true;
                singlePoint = true;
            }
            previousX = x;
            previousY = y;
        }
        if (singlePoint) {
            series.dots.addCircle(previousX, previousY, dp(2.5f), Path.Direction.CW);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (samples.isEmpty() || chartRight <= chartLeft || chartBottom <= chartTop) {
            return;
        }
        ChargingHistory.Sample sample = samples.get(selected);
        if (secondary != null) {
            drawLegend(canvas);
        } else {
            float titleHeight = -readings.ascent();
            canvas.drawText(primary.metric.title, 0, titleHeight, titles);
            canvas.drawText(primary.metric.reading(sample), getWidth(),
                    stackedHeading ? titleHeight + fontHeight(readings) : titleHeight, readings);
        }

        drawAxes(canvas);
        if (!stageSegments.isEmpty()) {
            drawStageBand(canvas);
        }
        float cursor = x(sample.elapsedSeconds);
        strokes.setColor(palette.selectionLine);
        strokes.setPathEffect(cursorDashes);
        canvas.drawLine(cursor, chartTop, cursor,
                stageSegments.isEmpty() ? chartBottom : stageBandBottom(), strokes);
        strokes.setPathEffect(null);
        if (secondary != null) {
            drawSeries(canvas, secondary, dp(1.65f));
        }
        drawSeries(canvas, primary, dp(2.4f));
        double value = primary.metric.value(sample);
        if (!Double.isNaN(value)) {
            float point = y(axis(primary.metric), value);
            fills.setColor(palette.surface);
            canvas.drawCircle(cursor, point, dp(4.8f), fills);
            fills.setColor(primary.color);
            canvas.drawCircle(cursor, point, dp(3.4f), fills);
        }
    }

    private void drawLegend(Canvas canvas) {
        float baseline = -labels.ascent() + dp(2);
        float markerY = baseline + labels.ascent() * 0.4f;
        String mainLabel = primary.metric == Metric.CURRENT ? "电流" : "功率";
        strokes.setStrokeWidth(dp(2));
        strokes.setColor(primary.color);
        canvas.drawLine(dp(1), markerY, dp(13), markerY, strokes);
        canvas.drawText(mainLabel, dp(19), baseline, labels);
        float next = dp(33) + labels.measureText(mainLabel);
        strokes.setColor(secondary.color);
        canvas.drawLine(next, markerY, next + dp(12), markerY, strokes);
        canvas.drawText("电量", next + dp(18), baseline, labels);
    }

    private void drawAxes(Canvas canvas) {
        strokes.setColor(palette.line);
        strokes.setStrokeWidth(dp(1));
        for (int index = 0; index <= TIME_INTERVALS; index++) {
            float column = chartLeft + (chartRight - chartLeft) * index / TIME_INTERVALS;
            canvas.drawLine(column, chartTop, column, chartBottom, strokes);
        }
        String[] labelsLeft = axis(primary.metric).labels;
        int intervals = labelsLeft.length - 1;
        boolean hideAlternating = (chartBottom - chartTop) / intervals < fontHeight(labels) + dp(1);
        for (int index = 0; index <= intervals; index++) {
            float row = chartBottom - (chartBottom - chartTop) * index / intervals;
            canvas.drawLine(chartLeft, row, chartRight, row, strokes);
            if (hideAlternating && index != 0 && index != intervals
                    && (intervals == 3 || index % 2 != 0)) {
                continue;
            }
            float baseline = row - (labels.ascent() + labels.descent()) / 2;
            canvas.drawText(labelsLeft[index], chartLeft - dp(7) - labels.measureText(labelsLeft[index]),
                    baseline, labels);
            if (secondary != null) {
                canvas.drawText(percentAxis.labels[index], chartRight + dp(7), baseline, labels);
            }
        }
        if (primary.metric == Metric.TEMPERATURE) {
            drawTimeLabels(canvas);
        }
    }

    private void drawTimeLabels(Canvas canvas) {
        float baseline = chartBottom + dp(4) - labels.ascent();
        canvas.drawText(ChargingHistoryActivity.elapsed(0), chartLeft, baseline, labels);
        if (duration <= 0) {
            return;
        }
        String end = ChargingHistoryActivity.elapsed(duration);
        float endWidth = labels.measureText(end);
        canvas.drawText(end, chartRight - endWidth, baseline, labels);
        float spacing = (chartRight - chartLeft) / TIME_INTERVALS;
        int stride = spacing >= endWidth * 1.5f + dp(4) ? 1 : 2;
        long previous = 0;
        for (int index = stride; index < TIME_INTERVALS; index += stride) {
            long tick = Math.round(duration * (index / (double) TIME_INTERVALS));
            if (tick == previous || tick == duration || spacing * stride < endWidth * 1.5f + dp(4)) {
                continue;
            }
            String label = ChargingHistoryActivity.elapsed(tick);
            float centered = chartLeft + spacing * index - labels.measureText(label) / 2;
            canvas.drawText(label, centered, baseline, labels);
            previous = tick;
        }
    }

    private void drawStageBand(Canvas canvas) {
        float top = stageBandTop();
        float bottom = stageBandBottom();
        float baseline = (top + bottom - stageLabels.ascent() - stageLabels.descent()) / 2;
        for (StageSegment segment : stageSegments) {
            float left = x(segment.start);
            float right = x(segment.end);
            int color = segment.stage.color(dark);
            fills.setColor(color);
            fills.setAlpha(dark ? 52 : 36);
            canvas.drawRect(left, top, right, bottom, fills);
            fills.setColor(color);
            canvas.drawRect(left, top, right, top + dp(2), fills);
            float textWidth = stageLabels.measureText(segment.stage.label);
            if (right - left >= textWidth + dp(8)) {
                canvas.drawText(segment.stage.label, (left + right - textWidth) / 2, baseline, stageLabels);
            }
        }
        drawStageLegend(canvas, getWidth(), bottom + dp(3) - labels.ascent());
    }

    private int stageLegendRows(int width) {
        return drawStageLegend(null, width, 0);
    }

    private int drawStageLegend(Canvas canvas, int width, float baseline) {
        if (stageLegend.isEmpty()) {
            return 0;
        }
        float left = 0;
        int rows = 1;
        for (ChargingHistoryStage stage : stageLegend) {
            float labelLeft = dp(12);
            float itemWidth = labelLeft + labels.measureText(stage.label);
            if (left > 0 && left + itemWidth > width) {
                rows++;
                left = 0;
                baseline += stageLegendRowHeight();
            }
            if (canvas != null) {
                fills.setColor(stage.color(dark));
                float marker = baseline + labels.ascent() * 0.4f;
                canvas.drawRoundRect(left, marker - dp(3), left + dp(7), marker + dp(3), dp(2), dp(2), fills);
                canvas.drawText(stage.label, left + labelLeft, baseline, labels);
            }
            left += itemWidth + dp(10);
        }
        return rows;
    }

    private float stageLegendRowHeight() {
        return fontHeight(labels) + dp(2);
    }

    private float stageBandTop() {
        return chartBottom + fontHeight(labels) / 2 + dp(5);
    }

    private float stageBandBottom() {
        return stageBandTop() + stageBandHeight();
    }

    private float stageBandHeight() {
        return Math.max(dp(16), fontHeight(stageLabels) + dp(4));
    }

    private void drawSeries(Canvas canvas, Series series, float width) {
        strokes.setColor(series.color);
        strokes.setStrokeWidth(width);
        canvas.drawPath(series.line, strokes);
        fills.setColor(series.color);
        canvas.drawPath(series.dots, fills);
    }

    private float x(long elapsed) {
        return chartLeft + (float) (elapsed / (double) Math.max(1, duration)) * (chartRight - chartLeft);
    }

    private float y(Axis scale, double value) {
        return chartBottom - (float) ((value - scale.min) / (scale.max - scale.min)) * (chartBottom - chartTop);
    }

    private float headingHeight() {
        return fontHeight(readings) * (stackedHeading ? 2 : 1);
    }

    private float plotTop() {
        return secondary == null ? headingHeight() + dp(12) : fontHeight(labels) + dp(14);
    }

    private float axisFooterHeight(int width) {
        if (primary.metric == Metric.TEMPERATURE) {
            return fontHeight(labels) + dp(7);
        }
        float margin = fontHeight(labels) / 2;
        if (!stageSegments.isEmpty()) {
            margin += dp(8) + stageBandHeight() + stageLegendRowHeight() * stageLegendRows(width);
        }
        return margin;
    }

    private float fontHeight(Paint paint) {
        return paint.descent() - paint.ascent();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (samples.isEmpty() || chartRight <= chartLeft) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                return true;
            case MotionEvent.ACTION_MOVE:
                float horizontal = Math.abs(event.getX() - downX);
                if (!scrubbing && horizontal > touchSlop && horizontal > Math.abs(event.getY() - downY)) {
                    scrubbing = true;
                    keepGesture(true);
                }
                if (scrubbing) {
                    selectAt(event.getX());
                }
                return true;
            case MotionEvent.ACTION_UP:
                selectAt(event.getX());
                performClick();
                // Fall through to release the enclosing scroller after a completed gesture.
            case MotionEvent.ACTION_CANCEL:
                scrubbing = false;
                keepGesture(false);
                return true;
            default:
                return true;
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private void keepGesture(boolean keep) {
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(keep);
        }
    }

    private void selectAt(float position) {
        double fraction = (position - chartLeft) / (chartRight - chartLeft);
        double time = Math.max(0, Math.min(1, fraction)) * duration;
        int next = nearestSample(samples, time);
        if (!stageSegments.isEmpty() && downY >= stageBandTop() && downY <= stageBandBottom()
                && next > 0 && samples.get(next).elapsedSeconds > time) {
            next--;
        }
        listener.select(next);
    }

    static int nearestSample(List<ChargingHistory.Sample> samples, double time) {
        int low = 0;
        int high = samples.size() - 1;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (samples.get(middle).elapsedSeconds < time) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        if (low > 0 && time - samples.get(low - 1).elapsedSeconds
                <= samples.get(low).elapsedSeconds - time) {
            return low - 1;
        }
        return low;
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private float sp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, getResources().getDisplayMetrics());
    }
}
