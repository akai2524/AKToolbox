package dev.ak.toolbox.battery;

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
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.function.Consumer;

import dev.ak.toolbox.R;

final class BatteryCyclePicker extends Dialog {
    private final int background;
    private final int surface;
    private final int ink;
    private final int muted;
    private final int accent;
    private final int line;
    private final int selection;
    private final int selectionLine;
    private final int ripple;

    BatteryCyclePicker(Activity activity, boolean dark, List<BatteryStatsStore.Cycle> cycles,
                       long selectedId, Consumer<BatteryStatsStore.Cycle> onSelect) {
        super(activity);
        background = dark ? 0xff111418 : 0xfff3f4f7;
        surface = dark ? 0xff20252b : 0xffffffff;
        ink = dark ? 0xffedf1f6 : 0xff172337;
        muted = dark ? 0xffb1bdca : 0xff536170;
        accent = dark ? 0xffa5c7ff : 0xff2455a1;
        line = dark ? 0xff363e47 : 0xffe1e5ea;
        selection = dark ? 0xff283e58 : 0xffe4eeff;
        selectionLine = dark ? 0xff537599 : 0xffa9c2e6;
        ripple = dark ? 0x309eb9ff : 0x20244dae;

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCanceledOnTouchOutside(true);

        int viewportHeight = activity.findViewById(android.R.id.content).getHeight();
        int maxHeight = Math.min(dp(520), Math.round(viewportHeight * 0.72f));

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
        panel.setPadding(dp(18), dp(14), dp(18), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(surface);
        int radius = dp(24);
        bg.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        panel.setBackground(bg);

        LinearLayout header = new LinearLayout(getContext());
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label("选择统计周期", 20, ink);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        ImageButton close = new ImageButton(getContext());
        close.setImageResource(R.drawable.ic_history_close);
        close.setImageTintList(ColorStateList.valueOf(muted));
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setPadding(0, 0, 0, 0);
        close.setStateListAnimator(null);
        close.setBackground(new InsetDrawable(new RippleDrawable(ColorStateList.valueOf(ripple),
                rounded(background, 16), null), dp(8)));
        close.setContentDescription("关闭");
        close.setOnClickListener(v -> dismiss());
        header.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        panel.addView(header, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(getContext());
        LinearLayout list = new LinearLayout(getContext());
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(6), 0, 0);
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));

        DateFormat fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        long now = System.currentTimeMillis();
        for (int i = 0; i < cycles.size(); i++) {
            BatteryStatsStore.Cycle cycle = cycles.get(i);
            boolean selected = cycle.id == selectedId;
            if (i > 0) {
                View divider = new View(getContext());
                divider.setBackgroundColor(line);
                LinearLayout.LayoutParams dpParams = new LinearLayout.LayoutParams(-1, dp(1));
                dpParams.setMarginStart(dp(12));
                dpParams.setMarginEnd(dp(12));
                list.addView(divider, dpParams);
            }
            LinearLayout row = new LinearLayout(getContext());
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            GradientDrawable rowBg = rounded(selected ? selection : surface, 13);
            if (selected) {
                rowBg.setStroke(dp(1), selectionLine);
            }
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), rowBg, null));

            LinearLayout col = new LinearLayout(getContext());
            col.setOrientation(LinearLayout.VERTICAL);
            String titleText = (cycle.active ? "当前周期 · " : "") + fmt.format(new Date(cycle.startedAtMs));
            TextView t = label(titleText, 15, selected ? accent : ink);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            col.addView(t);

            String sub = cycle.startLevel + "% → " + cycle.endLevel + "%  ·  亮屏 "
                    + BatteryMetrics.formatShortDuration(cycle.screenOnMs)
                    + "  ·  总计 " + BatteryMetrics.formatShortDuration(cycle.durationMs(now));
            col.addView(label(sub, 12, muted));
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));

            ImageView check = new ImageView(getContext());
            check.setImageResource(R.drawable.ic_history_selected);
            check.setImageTintList(ColorStateList.valueOf(accent));
            check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            LinearLayout.LayoutParams checkParams = new LinearLayout.LayoutParams(dp(16), dp(16));
            checkParams.setMarginStart(dp(8));
            row.addView(check, checkParams);

            row.setOnClickListener(v -> {
                dismiss();
                onSelect.accept(cycle);
            });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }

        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        setContentView(panel);

        Window window = getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.25f);
            window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            int width = getContext().getResources().getConfiguration().screenWidthDp >= 680
                    ? dp(660) : LayoutParams.MATCH_PARENT;
            window.setLayout(width, LayoutParams.WRAP_CONTENT);
        }
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private int dp(int value) {
        return Math.round(value * getContext().getResources().getDisplayMetrics().density);
    }
}
