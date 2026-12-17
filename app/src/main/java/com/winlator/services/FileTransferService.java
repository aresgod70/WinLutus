package com.winlator.services;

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

import androidx.core.app.NotificationCompat;

import com.winlator.R;

/** Keeps the app alive while the File Manager copies, downloads, extracts or compresses, with a progress notification. */
public class FileTransferService extends Service {
    private static final String CHANNEL_ID = "file_transfers";
    private static final String CHANNEL_COMPLETE_ID = "file_transfers_complete";
    private static final int NOTIFICATION_ID = 1002;
    private static final int COMPLETE_NOTIFICATION_ID = 1003;
    private static final String EXTRA_TITLE = "title";
    private static volatile boolean startRequested;
    private static volatile boolean foregroundStarted;
    private static volatile boolean stopPending;

    public static void start(Context context, String title) {
        stopPending = false;
        Intent intent = new Intent(context, FileTransferService.class).putExtra(EXTRA_TITLE, title);
        try {
            startRequested = true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
            else context.startService(intent);
        }
        catch (RuntimeException e) {
            startRequested = false;
            // not allowed right now (e.g. app in background): the transfer still runs
        }
    }

    /** percent: 0..10000, or -1 for an indeterminate bar. */
    public static void update(Context context, String title, String text, int percent) {
        if (!foregroundStarted) return;
        NotificationManager manager = (NotificationManager)context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, build(context, title, text, percent));
    }

    public static void notifyComplete(Context context, String title, String text) {
        if (context == null) return;
        try {
            createCompleteChannel(context);
            Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
            PendingIntent pendingIntent = null;
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
                pendingIntent = PendingIntent.getActivity(context, COMPLETE_NOTIFICATION_ID, launch, flags);
            }
            Notification notification = new NotificationCompat.Builder(context, CHANNEL_COMPLETE_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setOngoing(false)
                .build();
            NotificationManager manager = (NotificationManager)context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.notify(COMPLETE_NOTIFICATION_ID, notification);
        }
        catch (RuntimeException ignored) {}
    }

    public static void stop(Context context) {
        if (startRequested && !foregroundStarted) {
            // Let onStartCommand call startForeground() first, then immediately stopSelf()
            // so Android never throws "startForegroundService() did not then call Service.startForeground()".
            stopPending = true;
            return;
        }
        startRequested = false;
        stopPending = false;
        if (foregroundStarted) {
            context.stopService(new Intent(context, FileTransferService.class));
        }
        NotificationManager manager = (NotificationManager)context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_ID);
    }

    private static Notification build(Context context, String title, String text, int percent) {
        createChannel(context);
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        PendingIntent pendingIntent = null;
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            pendingIntent = PendingIntent.getActivity(context, NOTIFICATION_ID, launch, flags);
        }
        return new NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(10000, Math.max(percent, 0), percent < 0)
            .build();
    }

    private static void createChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || manager.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, context.getString(R.string.files_transfers_channel), NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }

    private static void createCompleteChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || manager.getNotificationChannel(CHANNEL_COMPLETE_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_COMPLETE_ID, context.getString(R.string.files_transfers_channel) + " (Done)", NotificationManager.IMPORTANCE_DEFAULT);
        manager.createNotificationChannel(channel);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String title = intent != null ? intent.getStringExtra(EXTRA_TITLE) : null;
        Notification notification = build(this, title != null ? title : getString(R.string.app_name), "", -1);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            }
            else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foregroundStarted = true;
        }
        catch (RuntimeException e) {
            foregroundStarted = false;
            startRequested = false;
            stopSelf();
            return START_NOT_STICKY;
        }

        if (stopPending) {
            stopPending = false;
            startRequested = false;
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        foregroundStarted = false;
        startRequested = false;
        stopPending = false;
        try {
            stopForeground(true);
        }
        catch (RuntimeException ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
