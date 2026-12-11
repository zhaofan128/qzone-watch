package com.qzonewatch.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 用 AlarmManager 安排下一次检查。Doze 下会有几分钟延迟，可以接受。 */
public class Scheduler {

    private static final int REQ = 1001;

    public static void schedule(Context ctx) {
        Store s = new Store(ctx);
        long interval = s.interval() * 60L * 1000L;
        long next = System.currentTimeMillis() + interval;
        s.setNextRunAt(next);

        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;

        Intent i = new Intent(ctx, AlarmReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ, i, flags);

        am.cancel(pi);
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, next, pi);
            }
        } catch (SecurityException e) {
            am.set(AlarmManager.RTC_WAKEUP, next, pi);
        }
    }

    public static long secondsLeft(Context ctx) {
        long next = new Store(ctx).nextRunAt();
        if (next <= 0) return -1;
        long left = (next - System.currentTimeMillis()) / 1000L;
        return left < 0 ? 0 : left;
    }
}
