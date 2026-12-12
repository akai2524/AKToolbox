package dev.ak.toolbox.charge;

import dev.ak.toolbox.R;

import android.app.Notification;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.RemoteViews;

final class ChargeNotificationCard {
    private ChargeNotificationCard() {}

    static void apply(Context context, Notification.Builder builder, String session,
                      ChargeMode selected, boolean supportsStock, String status) {
        RemoteViews compact = new RemoteViews(context.getPackageName(), R.layout.charge_notification_compact);
        populateModes(context, compact, session, selected, supportsStock, true);

        RemoteViews large = new RemoteViews(context.getPackageName(), R.layout.charge_notification_large);
        populateModes(context, large, session, selected, supportsStock, false);
        large.setTextViewText(R.id.charge_notification_detail,
                TextUtils.isEmpty(status) ? "本次充电模式" : status);

        builder.setStyle(new Notification.DecoratedCustomViewStyle())
                .setCustomContentView(compact)
                .setCustomBigContentView(large)
                .setCustomHeadsUpContentView(large);
    }

    private static void populateModes(Context context, RemoteViews views, String session, ChargeMode selected,
                                      boolean supportsStock, boolean compact) {
        int faceLayout = compact ? R.layout.charge_notification_inline_mode : R.layout.charge_notification_stacked_mode;
        bindMode(context, views, session, ChargeMode.SLOW, selected, faceLayout,
                R.id.charge_notification_slow, R.id.charge_notification_slow_face, R.id.charge_notification_slow_fill,
                compact ? "慢充" : ChargeMode.SLOW.label);
        views.setViewVisibility(R.id.charge_notification_stock_slot, supportsStock ? View.VISIBLE : View.GONE);
        if (supportsStock) {
            bindMode(context, views, session, ChargeMode.STOCK, selected, faceLayout,
                    R.id.charge_notification_stock, R.id.charge_notification_stock_face, R.id.charge_notification_stock_fill,
                    compact ? "原厂" : ChargeMode.STOCK.label);
        }
        bindMode(context, views, session, ChargeMode.FAST, selected, faceLayout,
                R.id.charge_notification_fast, R.id.charge_notification_fast_face, R.id.charge_notification_fast_fill,
                compact ? "急速" : ChargeMode.FAST.label);
    }

    private static void bindMode(Context context, RemoteViews views, String session, ChargeMode mode,
                                 ChargeMode selected, int faceLayout, int button, int container,
                                 int fill, CharSequence label) {
        boolean active = mode == selected;
        RemoteViews face = new RemoteViews(context.getPackageName(), faceLayout);
        face.setImageViewResource(R.id.charge_notification_icon_normal, active ? 0 : mode.icon);
        face.setImageViewResource(R.id.charge_notification_icon_selected, active ? mode.icon : 0);
        face.setTextViewText(R.id.charge_notification_mode_label, label);
        int foreground = active ? R.color.charge_notification_selected_text : R.color.charge_notification_text;
        face.setTextColor(R.id.charge_notification_mode_label, context.getColor(foreground));
        views.removeAllViews(container);
        views.addView(container, face);
        views.setViewVisibility(fill, active ? View.VISIBLE : View.GONE);
        views.setContentDescription(button, active ? mode.label + "，当前档位" : mode.label);
        views.setOnClickPendingIntent(button, ChargeNotifications.actionIntent(context, session, mode));
    }
}
