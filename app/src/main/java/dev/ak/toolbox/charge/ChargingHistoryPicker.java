package dev.ak.toolbox.charge;

import dev.ak.toolbox.R;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.DateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

final class ChargingHistoryPicker extends Dialog {
    private static final String TITLE = "选择充电记录";
    private final SettingsActivity.Palette palette;

    ChargingHistoryPicker(Activity activity, SettingsActivity.Palette palette,
                          List<ChargingHistory.Session> sessions, String selectedId,
                          String selectedRange, Consumer<ChargingHistory.Session> onSelect) {
        super(activity);
        this.palette = palette;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCanceledOnTouchOutside(true);

        int viewportHeight = activity.findViewById(android.R.id.content).getHeight();
        int maxHeight = Math.min(dp(552), Math.round(viewportHeight * 0.72f));
        LinearLayout panel = buildPanel(maxHeight);
        panel.addView(dragHandle(panel), new LinearLayout.LayoutParams(-1, dp(24)));
        panel.addView(buildHeader(), new LinearLayout.LayoutParams(-1, -2));
        panel.addView(buildList(sessions, selectedId, selectedRange, onSelect),
                new LinearLayout.LayoutParams(-1, -2));
        setContentView(panel);

        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.25f);
        window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        int width = getContext().getResources().getConfiguration().screenWidthDp >= 680
                ? dp(660) : LayoutParams.MATCH_PARENT;
        window.setLayout(width, LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout buildPanel(int maxHeight) {
        LinearLayout panel = new LinearLayout(getContext()) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int mode = MeasureSpec.getMode(heightSpec);
                if (mode != MeasureSpec.EXACTLY) {
                    int limit = mode == MeasureSpec.AT_MOST
                            ? Math.min(maxHeight, MeasureSpec.getSize(heightSpec)) : maxHeight;
                    heightSpec = MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), 0, dp(18), dp(12));
        panel.setAccessibilityPaneTitle(TITLE);
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(palette.surface);
        int radius = dp(26);
        surface.setCornerRadii(new float[] {radius, radius, radius, radius, 0, 0, 0, 0});
        panel.setBackground(surface);
        return panel;
    }

    private View dragHandle(View panel) {
        FrameLayout area = new FrameLayout(getContext());
        area.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        View bar = new View(getContext());
        bar.setBackground(rounded(palette.muted, 2));
        bar.setAlpha(0.38f);
        area.addView(bar, new FrameLayout.LayoutParams(dp(32), dp(4), Gravity.CENTER));
        area.setOnTouchListener(new View.OnTouchListener() {
            private float startY;

            @Override
            public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        panel.animate().cancel();
                        startY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        panel.setTranslationY(Math.max(0, event.getRawY() - startY));
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (event.getRawY() - startY >= dp(48)) {
                            dismiss();
                            return true;
                        }
                        panel.animate().translationY(0).setDuration(150).start();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        panel.animate().translationY(0).setDuration(150).start();
                        return true;
                    default:
                        return false;
                }
            }
        });
        return area;
    }

    private LinearLayout buildHeader() {
        LinearLayout header = new LinearLayout(getContext());
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(TITLE, 21, palette.ink);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        ImageButton close = new ImageButton(getContext());
        close.setImageResource(R.drawable.ic_history_close);
        close.setImageTintList(ColorStateList.valueOf(palette.muted));
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setPadding(0, 0, 0, 0);
        close.setStateListAnimator(null);
        close.setBackground(new InsetDrawable(new RippleDrawable(ColorStateList.valueOf(palette.ripple),
                rounded(palette.background, 16), null), dp(8)));
        close.setContentDescription("关闭充电记录选择器");
        close.setOnClickListener(view -> dismiss());
        header.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return header;
    }

    private ScrollView buildList(List<ChargingHistory.Session> sessions, String selectedId,
                                 String selectedRange, Consumer<ChargingHistory.Session> onSelect) {
        ScrollView scroll = new ScrollView(getContext());
        LinearLayout list = new LinearLayout(getContext());
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));

        ZoneId zone = ZoneId.systemDefault();
        int currentYear = LocalDate.now(zone).getYear();
        DateTimeFormatter dateFormat = DateTimeFormatter.ofPattern("M月d日", Locale.getDefault());
        DateTimeFormatter fullDateFormat = DateTimeFormatter.ofPattern("uuuu年M月d日", Locale.getDefault());
        DateFormat timeFormat = android.text.format.DateFormat.getTimeFormat(getContext());
        Map<LocalDate, List<ChargingHistory.Session>> byDate = new LinkedHashMap<>();
        for (ChargingHistory.Session session : sessions) {
            LocalDate date = Instant.ofEpochSecond(session.startedAtSeconds).atZone(zone).toLocalDate();
            byDate.computeIfAbsent(date, key -> new ArrayList<>()).add(session);
        }

        for (Map.Entry<LocalDate, List<ChargingHistory.Session>> group : byDate.entrySet()) {
            LocalDate date = group.getKey();
            String day = (date.getYear() == currentYear ? dateFormat : fullDateFormat).format(date);
            TextView heading = label(day, 13, palette.muted);
            heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            heading.setPadding(dp(2), dp(11), 0, dp(6));
            heading.setAccessibilityHeading(true);
            list.addView(heading, new LinearLayout.LayoutParams(-1, -2));

            List<ChargingHistory.Session> daySessions = group.getValue();
            for (int index = 0; index < daySessions.size(); index++) {
                ChargingHistory.Session session = daySessions.get(index);
                boolean selected = session.id.equals(selectedId);
                String time = timeFormat.format(new Date(session.startedAtSeconds * 1000));
                String range = selected ? selectedRange : "";
                View row = buildRow(day, time, range, session, selected);
                if (index > 0) {
                    View divider = new View(getContext());
                    divider.setBackgroundColor(palette.line);
                    LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(-1, dp(1));
                    dividerParams.setMarginStart(dp(12));
                    dividerParams.setMarginEnd(dp(12));
                    list.addView(divider, dividerParams);
                }
                list.addView(row, new LinearLayout.LayoutParams(-1, -2));
                row.setOnClickListener(view -> {
                    dismiss();
                    onSelect.accept(session);
                });
                if (selected) {
                    revealSelection(scroll, row);
                }
            }
        }
        return scroll;
    }

    private View buildRow(String day, String time, String range, ChargingHistory.Session session,
                          boolean selected) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setFocusable(true);
        row.setSelected(selected);
        GradientDrawable background = rounded(selected ? palette.selection : palette.surface, 13);
        if (selected) {
            background.setStroke(dp(1), palette.selectionLine);
        }
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(palette.ripple), background, null));

        LinearLayout detail = new LinearLayout(getContext());
        detail.setOrientation(LinearLayout.VERTICAL);
        detail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView start = label(time, 16, selected ? palette.accent : palette.ink);
        start.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        detail.addView(start, new LinearLayout.LayoutParams(-1, -2));
        String subtitle = session.active ? "进行中" + (range.isEmpty() ? "" : " · " + range) : range;
        if (!subtitle.isEmpty()) {
            detail.addView(label(subtitle, 13, palette.muted), new LinearLayout.LayoutParams(-1, -2));
        }
        row.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));

        String duration = ChargingHistoryActivity.elapsed(session.durationSeconds);
        TextView elapsed = label(duration, 13, selected ? palette.accent : palette.muted);
        elapsed.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams durationParams = new LinearLayout.LayoutParams(-2, -2);
        durationParams.setMarginStart(dp(8));
        row.addView(elapsed, durationParams);

        ImageView check = new ImageView(getContext());
        check.setImageResource(R.drawable.ic_history_selected);
        check.setImageTintList(ColorStateList.valueOf(palette.accent));
        check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
        check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams checkParams = new LinearLayout.LayoutParams(dp(16), dp(16));
        checkParams.setMarginStart(dp(9));
        row.addView(check, checkParams);
        row.setContentDescription(day + " " + time + "，时长 " + duration
                + (subtitle.isEmpty() ? "" : "，" + subtitle));
        return row;
    }

    private void revealSelection(ScrollView scroll, View row) {
        scroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View view, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                scroll.removeOnLayoutChangeListener(this);
                if (row.getBottom() > scroll.getHeight()) {
                    scroll.scrollTo(0, Math.max(0, row.getTop() - dp(30)));
                }
            }
        });
    }

    private TextView label(String text, int size, int color) {
        TextView label = new TextView(getContext());
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getContext().getResources().getDisplayMetrics().density);
    }
}
