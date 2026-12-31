package dev.ak.toolbox.battery;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class DischargeChartView extends View {
    enum Metric {
        LEVEL("电量", "%", 104),
        ELECTRICAL("实时电流", " mA", 118),
        TEMPERATURE("电池温度", "°C", 104);

        final String defaultTitle;
        final String defaultUnit;
        final int heightDp;

        Metric(String defaultTitle, String defaultUnit, int heightDp) {
            this.defaultTitle = defaultTitle;
            this.defaultUnit = defaultUnit;
            this.heightDp = heightDp;
        }
    }

    interface OnSampleSelected {
        void onSelect(int index);
    }

    private final Metric metric;
    private final OnSampleSelected listener;
    private boolean powerMode;
    private final int inkColor;
    private final int mutedColor;
    private final int lineColor;
    private final int curveColor;
    private final int fillTopColor;

    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curvePath = new Path();
    private final Path fillPath = new Path();

    private List<BatteryStatsStore.Sample> samples = Collections.emptyList();
    private int selectedIndex = -1;
    private float touchStartX;
    private float touchStartY;
    private boolean scrubbing;
    private final int touchSlop;

    DischargeChartView(Context context, Metric metric, boolean dark, int ink, int muted, int line,
                       int accent, int surface, OnSampleSelected listener) {
        super(context);
        this.metric = metric;
        this.listener = listener;
        this.inkColor = ink;
        this.mutedColor = muted;
        this.lineColor = line;
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        if (metric == Metric.TEMPERATURE) {
            curveColor = dark ? 0xFFFF9E64 : 0xFFD9641F;
        } else if (metric == Metric.LEVEL) {
            curveColor = dark ? 0xFF69D993 : 0xFF177143;
        } else {
            curveColor = accent;
        }
        fillTopColor = (curveColor & 0x00FFFFFF) | (dark ? 0x33000000 : 0x26000000);

        titlePaint.setColor(inkColor);
        titlePaint.setTextSize(sp(13));
        titlePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));

        valuePaint.setColor(curveColor);
        valuePaint.setTextSize(sp(14));
        valuePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        valuePaint.setTextAlign(Paint.Align.RIGHT);

        axisPaint.setColor(mutedColor);
        axisPaint.setTextSize(sp(10));
        axisPaint.setTextAlign(Paint.Align.RIGHT);

        gridPaint.setColor(lineColor);
        gridPaint.setStrokeWidth(dp(1));
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setPathEffect(new DashPathEffect(new float[]{dp(3), dp(3)}, 0));

        curvePaint.setColor(curveColor);
        curvePaint.setStrokeWidth(dp(2));
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeCap(Paint.Cap.ROUND);
        curvePaint.setStrokeJoin(Paint.Join.ROUND);

        fillPaint.setStyle(Paint.Style.FILL);

        cursorPaint.setColor(curveColor);
        cursorPaint.setAlpha(140);
        cursorPaint.setStrokeWidth(dp(1.2f));
        cursorPaint.setStyle(Paint.Style.STROKE);

        dotPaint.setColor(curveColor);
        dotPaint.setStyle(Paint.Style.FILL);

        dotRingPaint.setColor(surface);
        dotRingPaint.setStyle(Paint.Style.FILL);
    }

    void setPowerMode(boolean powerMode) {
        if (this.powerMode != powerMode) {
            this.powerMode = powerMode;
            invalidate();
        }
    }

    void setSamples(List<BatteryStatsStore.Sample> data, int selected) {
        this.samples = data == null ? Collections.emptyList() : data;
        this.selectedIndex = this.samples.isEmpty() ? -1 : Math.max(0, Math.min(selected, this.samples.size() - 1));
        invalidate();
    }

    void select(int index) {
        if (samples.isEmpty()) {
            selectedIndex = -1;
        } else {
            selectedIndex = Math.max(0, Math.min(index, samples.size() - 1));
        }
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int height = dp(metric.heightDp);
        setMeasuredDimension(getDefaultSize(getSuggestedMinimumWidth(), widthMeasureSpec),
                resolveSize(height, heightMeasureSpec));
    }

    private double valueOf(BatteryStatsStore.Sample s) {
        switch (metric) {
            case LEVEL:
                return s.level;
            case TEMPERATURE:
                return s.tempDeci > 0 ? s.tempDeci / 10.0 : Double.NaN;
            case ELECTRICAL:
                return powerMode ? s.powerW() : s.currentMa;
            default:
                return Double.NaN;
        }
    }

    private String titleText() {
        if (metric == Metric.ELECTRICAL) {
            return powerMode ? "实时功率" : "实时电流";
        }
        return metric.defaultTitle;
    }

    private String formatValue(double v) {
        if (Double.isNaN(v)) {
            return "—";
        }
        switch (metric) {
            case LEVEL:
                return String.format(Locale.SIMPLIFIED_CHINESE, "%.0f%%", v);
            case TEMPERATURE:
                return String.format(Locale.SIMPLIFIED_CHINESE, "%.1f°C", v);
            case ELECTRICAL:
                return powerMode ? BatteryMetrics.formatPower(v) : BatteryMetrics.formatCurrent((int) Math.round(v));
            default:
                return "—";
        }
    }

    private String formatAxis(double v) {
        switch (metric) {
            case LEVEL:
                return String.format(Locale.SIMPLIFIED_CHINESE, "%.0f%%", v);
            case TEMPERATURE:
                return String.format(Locale.SIMPLIFIED_CHINESE, "%.0f°", v);
            case ELECTRICAL:
                return powerMode
                        ? String.format(Locale.SIMPLIFIED_CHINESE, "%.1fW", v)
                        : String.format(Locale.SIMPLIFIED_CHINESE, "%.0f", v);
            default:
                return "";
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        float headerBaseline = dp(15);
        canvas.drawText(titleText(), 0, headerBaseline, titlePaint);
        if (selectedIndex >= 0 && selectedIndex < samples.size()) {
            canvas.drawText(formatValue(valueOf(samples.get(selectedIndex))), width, headerBaseline, valuePaint);
        } else {
            canvas.drawText("—", width, headerBaseline, valuePaint);
        }

        float left = dp(40);
        float right = width - dp(4);
        float top = dp(26);
        float bottom = height - dp(8);
        if (right <= left || bottom <= top) {
            return;
        }

        double min;
        double max;
        if (metric == Metric.LEVEL) {
            min = 0;
            max = 100;
        } else {
            double lo = Double.POSITIVE_INFINITY;
            double hi = Double.NEGATIVE_INFINITY;
            for (BatteryStatsStore.Sample s : samples) {
                double v = valueOf(s);
                if (!Double.isNaN(v)) {
                    lo = Math.min(lo, v);
                    hi = Math.max(hi, v);
                }
            }
            if (!Double.isFinite(lo)) {
                lo = 0;
                hi = 1;
            }
            if (metric == Metric.ELECTRICAL) {
                lo = Math.min(lo, 0);
                hi = Math.max(hi, 0);
            }
            double span = hi - lo;
            if (span < 1e-3) {
                lo -= 1;
                hi += 1;
            } else {
                lo -= span * 0.12;
                hi += span * 0.12;
            }
            min = lo;
            max = hi;
        }

        // Draw 3 horizontal grid lines + Y labels.
        for (int i = 0; i <= 2; i++) {
            float fraction = i / 2f;
            float y = bottom - fraction * (bottom - top);
            double labelVal = min + (max - min) * fraction;
            canvas.drawLine(left, y, right, y, gridPaint);
            canvas.drawText(formatAxis(labelVal), left - dp(6), y + dp(3.5f), axisPaint);
        }

        if (samples.isEmpty()) {
            return;
        }

        long t0 = samples.get(0).timestampMs;
        long t1 = samples.get(samples.size() - 1).timestampMs;
        long spanMs = Math.max(1L, t1 - t0);

        curvePath.reset();
        fillPath.reset();
        boolean started = false;
        float firstX = left;
        float lastX = left;
        for (int i = 0; i < samples.size(); i++) {
            BatteryStatsStore.Sample s = samples.get(i);
            double v = valueOf(s);
            if (Double.isNaN(v)) {
                continue;
            }
            float x = samples.size() == 1 ? (left + right) / 2f
                    : left + (float) ((s.timestampMs - t0) * (double) (right - left) / spanMs);
            float y = bottom - (float) ((v - min) / (max - min)) * (bottom - top);
            y = Math.max(top, Math.min(bottom, y));
            if (!started) {
                curvePath.moveTo(x, y);
                fillPath.moveTo(x, bottom);
                fillPath.lineTo(x, y);
                firstX = x;
                started = true;
            } else {
                curvePath.lineTo(x, y);
                fillPath.lineTo(x, y);
            }
            lastX = x;
        }

        if (started && samples.size() > 1) {
            fillPath.lineTo(lastX, bottom);
            fillPath.lineTo(firstX, bottom);
            fillPath.close();
            fillPaint.setShader(new LinearGradient(0, top, 0, bottom, fillTopColor, 0x00000000, Shader.TileMode.CLAMP));
            canvas.drawPath(fillPath, fillPaint);
            canvas.drawPath(curvePath, curvePaint);
        }

        if (selectedIndex >= 0 && selectedIndex < samples.size()) {
            BatteryStatsStore.Sample sel = samples.get(selectedIndex);
            double v = valueOf(sel);
            if (!Double.isNaN(v)) {
                float sx = samples.size() == 1 ? (left + right) / 2f
                        : left + (float) ((sel.timestampMs - t0) * (double) (right - left) / spanMs);
                float sy = bottom - (float) ((v - min) / (max - min)) * (bottom - top);
                sy = Math.max(top, Math.min(bottom, sy));
                canvas.drawLine(sx, top, sx, bottom, cursorPaint);
                canvas.drawCircle(sx, sy, dp(4.5f), dotRingPaint);
                canvas.drawCircle(sx, sy, dp(3f), dotPaint);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (samples.isEmpty()) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchStartX = event.getX();
                touchStartY = event.getY();
                scrubbing = false;
                selectAtX(event.getX());
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = Math.abs(event.getX() - touchStartX);
                float dy = Math.abs(event.getY() - touchStartY);
                if (!scrubbing && dx > touchSlop && dx > dy) {
                    scrubbing = true;
                    ViewParent parent = getParent();
                    if (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true);
                    }
                }
                if (scrubbing) {
                    selectAtX(event.getX());
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                scrubbing = false;
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void selectAtX(float x) {
        float left = dp(40);
        float right = getWidth() - dp(4);
        if (samples.size() <= 1 || right <= left) {
            if (listener != null) listener.onSelect(0);
            return;
        }
        float ratio = Math.max(0f, Math.min(1f, (x - left) / (right - left)));
        long t0 = samples.get(0).timestampMs;
        long t1 = samples.get(samples.size() - 1).timestampMs;
        long targetTs = t0 + Math.round((t1 - t0) * (double) ratio);

        int best = 0;
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < samples.size(); i++) {
            long diff = Math.abs(samples.get(i).timestampMs - targetTs);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        if (best != selectedIndex) {
            selectedIndex = best;
            invalidate();
            if (listener != null) {
                listener.onSelect(best);
            }
        }
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private float sp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, getResources().getDisplayMetrics());
    }
}
