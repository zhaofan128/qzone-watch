package com.qzonewatch.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 常驻前台服务，只做一件事：让进程活着。
 *
 * 国产 ROM（小米/华为/OPPO/vivo）会主动清理后台进程，进程一没，AlarmManager
 * 的闹钟就再也不会把我们叫醒，表现就是「一直不检查、也不提醒」。
 * 挂一个前台服务能显著降低被清理的概率，顺带也让用户知道它还在跑。
 */
public class MonitorService extends Service {

    private static final String CHANNEL = "qzone_monitor";
    private static final int NOTI_ID = 2001;

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, MonitorService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception ignored) {
            // Android 12+ 在后台不允许启动前台服务，忽略即可，闹钟仍然工作
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, MonitorService.class));
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTI_ID, buildNotification());
        } catch (Exception ignored) {
        }
        return START_STICKY;
    }

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL, "后台监控", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("保持监控在后台运行，有新动态时另发提醒");
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        }

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pf = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) pf |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 3, open, pf);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);

        return b.setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("空间盯梢正在运行")
                .setContentText("有新动态会单独提醒你")
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
