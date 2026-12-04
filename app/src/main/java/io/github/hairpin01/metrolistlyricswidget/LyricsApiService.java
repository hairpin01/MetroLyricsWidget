package io.github.hairpin01.metrolistlyricswidget;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Foreground service that owns the local REST API.
 *
 * The plain {@link LyricsApiServer} lives on daemon threads, so any time the app
 * process got reclaimed (MIUI memory service, bg ANR kill, doze) the acceptor
 * thread died and port 4672 silently stopped answering. Running the server from
 * a foreground service gives the process OOM adj ~200 and a visible notification,
 * which keeps both the process and the socket alive.
 */
public final class LyricsApiService extends Service {

    private static final String TAG = "LyricsApiService";
    private static final String CHANNEL_ID = "lyrics_api";
    private static final int NOTIFICATION_ID = 0x4672;

    static final String ACTION_START = "io.github.hairpin01.metrolistlyricswidget.action.API_START";
    static final String ACTION_STOP  = "io.github.hairpin01.metrolistlyricswidget.action.API_STOP";
    static final String EXTRA_PORT   = "extra_port";

    private LyricsApiServer server;

    // ── public control surface ───────────────────────────────────────────────

    /** Start (or re-target) the foreground API service. Safe to call repeatedly. */
    static void start(Context context, int port) {
        Intent intent = new Intent(context, LyricsApiService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_PORT, port);
        context.startForegroundService(intent);
    }

    /** Stop the service and close the socket. */
    static void stop(Context context) {
        context.stopService(new Intent(context, LyricsApiService.class));
    }

    // ── lifecycle ────────────────────────────────────────────────────────────

    @Override public void onCreate() {
        super.onCreate();
        server = new LyricsApiServer(this);
        createChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_STOP.equals(action)) {
            shutdown();
            return START_NOT_STICKY;
        }

        // System restart (START_STICKY) with no intent: honour the stored switch.
        if (action == null && !WidgetSettings.apiEnabled(this)) {
            shutdown();
            return START_NOT_STICKY;
        }

        int port = (intent != null && intent.hasExtra(EXTRA_PORT))
                ? intent.getIntExtra(EXTRA_PORT, LyricsApiServer.DEFAULT_PORT)
                : WidgetSettings.apiPort(this);

        startInForeground(port);
        server.start(port);
        Log.i(TAG, "foreground API service up on 127.0.0.1:" + port);
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // Swiping the app away must not kill the endpoint; keep it alive instead.
        Log.i(TAG, "task removed, keeping API alive");
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    private void shutdown() {
        if (server != null) server.stop();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        Log.i(TAG, "foreground API service down");
    }

    // ── notification ─────────────────────────────────────────────────────────

    private void startInForeground(int port) {
        Notification notification = buildNotification(port);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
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
                .setContentText(getString(R.string.api_notification_text, port))
                .setContentIntent(open)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_LOW)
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
