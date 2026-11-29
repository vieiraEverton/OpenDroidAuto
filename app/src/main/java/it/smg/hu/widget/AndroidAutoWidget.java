package it.smg.hu.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import it.smg.hu.R;
import it.smg.hu.manager.ConnectionManager;
import it.smg.hu.manager.ConnectionState;
import it.smg.hu.manager.USBManager;
import it.smg.hu.service.ODAService;
import it.smg.hu.ui.MainActivity;
import it.smg.hu.ui.PlayerActivity;
import it.smg.libs.common.Log;

/**
 * Honda Connect home-screen widget (172x168 dp) matching native launcher tiles.
 * Displays a dynamic glow when Android Auto is active and opens or brings
 * Android Auto directly to the foreground on tap.
 */
public class AndroidAutoWidget extends AppWidgetProvider {

    private static final String TAG = "AndroidAutoWidget";
    private static final String ACTION_WIDGET_OPEN = "it.smg.hu.widget.ACTION_WIDGET_OPEN";

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        if (Log.isDebug()) Log.d(TAG, "onUpdate count=" + (appWidgetIds == null ? 0 : appWidgetIds.length));
        updateWidgets(context, manager, appWidgetIds, isSessionActive());
    }

    public static void updateAll(Context context, boolean connected) {
        if (context == null) {
            return;
        }
        try {
            Context appCtx = context.getApplicationContext();
            AppWidgetManager manager = AppWidgetManager.getInstance(appCtx);
            int[] ids = manager.getAppWidgetIds(new ComponentName(appCtx, AndroidAutoWidget.class));
            if (ids == null || ids.length == 0) {
                return;
            }
            updateWidgets(appCtx, manager, ids, connected);
        } catch (Throwable t) {
            Log.w(TAG, "Error updating AndroidAutoWidget", t);
        }
    }

    private static void updateWidgets(Context context, AppWidgetManager manager, int[] appWidgetIds, boolean connected) {
        if (appWidgetIds == null || appWidgetIds.length == 0) {
            return;
        }

        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_android_auto);
        views.setImageViewResource(
                R.id.widget_aa_button,
                connected ? R.drawable.widget_aa_selector_active : R.drawable.widget_aa_selector_idle
        );

        Intent clickIntent = new Intent(context, AndroidAutoWidget.class);
        clickIntent.setAction(ACTION_WIDGET_OPEN);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                context, 0, clickIntent, PendingIntent.FLAG_UPDATE_CURRENT
        );
        views.setOnClickPendingIntent(R.id.widget_aa_button, pendingIntent);

        for (int id : appWidgetIds) {
            manager.updateAppWidget(id, views);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (intent == null || !ACTION_WIDGET_OPEN.equals(intent.getAction())) {
            return;
        }

        if (Log.isInfo()) Log.i(TAG, "Widget tapped -> opening Android Auto (active=" + isSessionActive() + ")");
        try {
            if (isSessionActive()) {
                Intent player = new Intent(context, PlayerActivity.class);
                player.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                context.startActivity(player);
            } else if (USBManager.instance() != null && USBManager.instance().aoapDevice() != null) {
                Intent player = new Intent(context, PlayerActivity.class);
                player.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                player.putExtra("mode", ODAService.MODE_USB);
                context.startActivity(player);
            } else {
                Intent main = new Intent(context, MainActivity.class);
                main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                context.startActivity(main);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error handling widget tap", t);
        }
    }

    private static boolean isSessionActive() {
        ConnectionManager cm = ConnectionManager.instance();
        if (cm == null) {
            return false;
        }
        ConnectionState st = cm.state();
        return st == ConnectionState.ACTIVE || st == ConnectionState.CONNECTING;
    }
}
