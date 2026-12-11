package com.qzonewatch.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONObject;

/** 状态栏通知。 */
public class Notifier {

    private static final String CHANNEL = "qzone_new";

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "新动态", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("对方发布新说说时提醒你");
            ch.enableVibration(true);
            ch.enableLights(true);
            nm.createNotificationChannel(ch);
        }
    }

    /** 通知权限是否已授予。Android 13+ 需要用户手动允许。 */
    public static boolean isAllowed(Context ctx) {
        if (Build.VERSION.SDK_INT >= 33) {
            return ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private static Notification.Builder builder(Context ctx) {
        if (Build.VERSION.SDK_INT >= 26) {
            return new Notification.Builder(ctx, CHANNEL);
        }
        return new Notification.Builder(ctx);
    }

    public static void notifyNew(Context ctx, JSONObject post, String qq, String nickname) {
        if (!isAllowed(ctx)) return;
        ensureChannel(ctx);

        String text = post.optString("text", "");
        if (text.length() == 0) {
            int imgs = post.optJSONArray("images") == null ? 0 : post.optJSONArray("images").length();
            text = imgs > 0 ? "发了一条带 " + imgs + " 张图的动态" : "发了一条新动态";
        }
        if (text.length() > 90) text = text.substring(0, 90) + "…";

        String who = nickname != null && nickname.length() > 0 ? nickname : "QQ " + qq;

        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra("post_id", post.optString("id"));
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(ctx, 1, open, flags);

        Notification n = builder(ctx)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(who + " 发了新动态")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
                .build();

        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(("post_" + post.optString("id")).hashCode(), n);
        }
    }

    public static void test(Context ctx) {
        if (!isAllowed(ctx)) {
            return;
        }
        ensureChannel(ctx);
        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(ctx, 2, open, flags);

        Notification n = builder(ctx)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("通知正常")
                .setContentText("有新动态时，就会这样提醒你。")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
                .build();
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(9999, n);
    }
}
