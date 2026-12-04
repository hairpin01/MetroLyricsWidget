package io.github.hairpin01.metrolistlyricswidget;

import android.app.ForegroundServiceStartNotAllowedException;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/** Keeps the loopback API independent of the activity lifecycle. */
public final class LyricsApiService extends Service {
    private static final String TAG = "LyricsApiService";
    private static final String CHANNEL_ID = "lyrics_api";
    private static final int NOTIFICATION_ID = 0x4672;

    static final String ACTION_STATUS_CHANGED = "io.github.hairpin01.metrolistlyricswidget.action.API_STATUS_CHANGED";
    static final int STOPPED = -1;
    static final int FAILED = -2;
    static final int STARTING = 0;

    // Service and activity both read and update this on the main thread.
    private static int status = STOPPED;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private LyricsApiServer server;

    static void start(Context context) {
        try {
            context.startForegroundService(new Intent(context, LyricsApiService.class));
            if (status < STARTING) setStatus(context, STARTING);
        } catch (ForegroundServiceStartNotAllowedException | SecurityException e) {
            Log.w(TAG, "Android declined to start the API foreground service", e);
            if (status <= STARTING) setStatus(context, FAILED);
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, LyricsApiService.class));
        setStatus(context, STOPPED);
    }

    static int status() {
        return status;
    }

    private static void setStatus(Context context, int newStatus) {
        if (status == newStatus) return;
        status = newStatus;
        context.sendBroadcast(new Intent(ACTION_STATUS_CHANGED).setPackage(context.getPackageName()));
    }

    @Override public void onCreate() {
        super.onCreate();
        server = new LyricsApiServer(this, () -> mainHandler.post(this::refreshListenerStatus));
        createChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!WidgetSettings.apiEnabled(this)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        int port = WidgetSettings.apiPort(this);
        int boundPort = server.listeningPort();
        try {
            startForeground(NOTIFICATION_ID, buildNotification(boundPort == port ? port : STARTING),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } catch (ForegroundServiceStartNotAllowedException | SecurityException e) {
            Log.w(TAG, "Android declined to promote the API service to foreground", e);
            setStatus(this, FAILED);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (boundPort != port) setStatus(this, STARTING);
        server.start(port);
        return START_STICKY;
    }

    private void refreshListenerStatus() {
        if (server == null || !WidgetSettings.apiEnabled(this) || status == FAILED) return;
        int port = server.listeningPort();
        if (port == STARTING) return;
        if (port == STOPPED) {
            setStatus(this, FAILED);
            stopSelf();
            return;
        }
        setStatus(this, port);
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification(port));
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onDestroy() {
        server.close();
        server = null;
        mainHandler.removeCallbacksAndMessages(null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (status != FAILED) setStatus(this, STOPPED);
        super.onDestroy();
    }

    private Notification buildNotification(int port) {
        PendingIntent open = PendingIntent.getActivity(
                this, 0,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(getString(R.string.api_notification_title))
                .setContentText(port > 0 ? getString(R.string.api_notification_text, port)
                        : getString(R.string.api_status_starting))
                .setContentIntent(open)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.api_notification_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.api_notification_channel_desc));
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }
}
