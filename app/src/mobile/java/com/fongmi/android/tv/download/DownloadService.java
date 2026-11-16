package com.fongmi.android.tv.download;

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

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.fongmi.android.tv.R;

/** 手机端下载前台服务：只负责保活与进度通知，下载逻辑全部在 {@link DownloadManager}。 */
public final class DownloadService extends Service {

    public static final String ACTION_REFRESH = "com.fongmi.android.tv.download.REFRESH";
    public static final String ACTION_PAUSE = "com.fongmi.android.tv.download.PAUSE";
    public static final String EXTRA_ID = "download_id";
    private static final String CHANNEL = "webhtv_download";
    private static final int NOTIFY_ID = 6688;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_PAUSE.equals(action)) {
            String id = intent.getStringExtra(EXTRA_ID);
            if (id != null) DownloadManager.get().pause(id);
        }
        Notification notification = build(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFY_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFY_ID, notification);
        }
        if (DownloadManager.get().runningCount() == 0) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    /** 由下载引擎在状态变化时调用：只发一个刷新 Intent，真正的 startForeground 始终在 Service 内。 */
    public static void refresh(Context context) {
        try {
            Intent intent = new Intent(context, DownloadService.class).setAction(ACTION_REFRESH);
            ContextCompat.startForegroundService(context, intent);
        } catch (RuntimeException ignored) {
            // 通知权限或前台服务限制失败不能影响下载本身。
        }
    }

    private static Notification build(Context context) {
        DownloadTask active = DownloadManager.get().activeTask();
        int count = DownloadManager.get().runningCount();
        Intent open = new Intent(context, DownloadActivity.class);
        PendingIntent content = PendingIntent.getActivity(context, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.download_notification_title))
                .setContentIntent(content)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW);
        if (active == null) {
            builder.setContentText(context.getString(R.string.download_notification_idle))
                    .setOngoing(false)
                    .setAutoCancel(true);
        } else {
            builder.setContentText(active.vodName + " · " + active.statusText() + (count > 1 ? " · +" + (count - 1) : ""))
                    .setOngoing(true)
                    .setAutoCancel(false);
            Intent pause = new Intent(context, DownloadService.class).setAction(ACTION_PAUSE).putExtra(EXTRA_ID, active.id);
            PendingIntent pauseIntent = PendingIntent.getService(context, 2, pause,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(android.R.drawable.ic_media_pause, context.getString(R.string.download_pause), pauseIntent);
            if (active.total > 0) builder.setProgress(100, active.progress(), false);
            else builder.setProgress(0, 0, true);
        }
        return builder.build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                getString(R.string.download_channel_name), NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    @Override
    public void onDestroy() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.cancel(NOTIFY_ID);
        super.onDestroy();
    }
}