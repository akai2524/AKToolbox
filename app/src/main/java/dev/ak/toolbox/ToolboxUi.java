package dev.ak.toolbox;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

final class ToolboxUi {
    static final int PAGE_MARGIN = 20;

    private final Context context;
    final int background, surface, ink, muted, accent, onAccent, soft, border, divider, success;

    ToolboxUi(Context context) {
        this.context = context;
        background = context.getColor(R.color.toolbox_background);
        surface = context.getColor(R.color.toolbox_surface);
        ink = context.getColor(R.color.toolbox_text);
        muted = context.getColor(R.color.toolbox_muted);
        accent = context.getColor(R.color.toolbox_accent);
        onAccent = context.getColor(R.color.toolbox_on_accent);
        soft = context.getColor(R.color.toolbox_soft);
        border = context.getColor(R.color.toolbox_border);
        divider = context.getColor(R.color.toolbox_divider);
        success = context.getColor(R.color.toolbox_success);
    }

    int dp(float size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }

    TextView text(String value, float size, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    TextView heading(String title) {
        TextView view = text(title, 13, ink);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setAccessibilityHeading(true);
        return view;
    }

    GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    GradientDrawable outline(int radius) {
        GradientDrawable shape = round(surface, radius);
        shape.setStroke(dp(1), border);
        return shape;
    }

    LinearLayout card() {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(outline(15));
        return card;
    }

    LinearLayout settingsRow() {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(dp(16), dp(8), dp(16), dp(8));
        row.setMinimumHeight(dp(48));
        return row;
    }

    Switch switchRow(LinearLayout card, String label, boolean checked,
                     CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = settingsRow();
        TextView name = text(label, 14, ink);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));

        int inset = dp(3);
        GradientDrawable thumb = round(Color.WHITE, 7);
        thumb.setSize(dp(14), dp(14));
        GradientDrawable track = round(Color.WHITE, 10);
        track.setSize(dp(38), dp(20));
        track.setPadding(inset, inset, inset, inset);

        Switch control = new Switch(context);
        control.setThumbDrawable(new InsetDrawable(thumb, 0, inset, 0, inset));
        control.setTrackDrawable(track);
        control.setThumbTintList(new ColorStateList(
            new int[][] { { -android.R.attr.state_enabled }, { android.R.attr.state_checked }, {} },
            new int[] { context.getColor(R.color.toolbox_switch_thumb_disabled), onAccent, Color.WHITE }));
        control.setTrackTintList(new ColorStateList(
            new int[][] { { -android.R.attr.state_enabled }, { android.R.attr.state_checked }, {} },
            new int[] { border, accent, context.getColor(R.color.toolbox_switch_off) }));
        control.setGravity(Gravity.CENTER_VERTICAL);
        control.setPaddingRelative(0, 0, dp(5), 0);
        control.setSwitchMinWidth(dp(38));
        control.setSplitTrack(false);
        control.setShowText(false);
        control.setContentDescription(label);
        control.setChecked(checked);
        control.setOnCheckedChangeListener(listener);
        row.addView(control, new LinearLayout.LayoutParams(dp(48), dp(32)));
        row.setOnClickListener(v -> {
            if (control.isEnabled()) control.performClick();
        });
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return control;
    }

    void addDivider(LinearLayout card) {
        View line = new View(context);
        line.setBackgroundColor(divider);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1));
        params.setMarginStart(dp(16));
        params.setMarginEnd(dp(16));
        card.addView(line, params);
    }
}
