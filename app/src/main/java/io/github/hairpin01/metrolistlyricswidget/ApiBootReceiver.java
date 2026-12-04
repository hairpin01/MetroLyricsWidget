package io.github.hairpin01.metrolistlyricswidget;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Restarts the API service after reboot or an app update when the user left
 * the API switch on.
 */
public final class ApiBootReceiver extends BroadcastReceiver {

    private static final String TAG = "ApiBootReceiver";

    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        if (!WidgetSettings.apiEnabled(context)) {
            Log.d(TAG, "API disabled, skipping restart");
            return;
        }
        LyricsApiService.start(context);
    }
}
