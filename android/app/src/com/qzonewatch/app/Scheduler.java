package com.qzonewatch.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 安排下一次检查。
 *
 * 关键点：下次时间以「上次真正检查的时刻 + 间隔」为准，而不是「现在 + 间隔」。
 * 用后者的后果是——每次打开 App 都会把闹钟往后推，越用越不准。
 *
 * Doze（打盹）状态下，setAndAllowWhileIdle 被系统限制为每 9 分钟最多一次，
 * 所以 5 分钟这种短间隔必须靠两样东西兜住：
 *   1) 前台服务里的轮询循环（MonitorService）
 *   2) 用户把 App 加入「电池优化白名单」，豁免后 Doze 不再限制
 */
public class Scheduler {

    private static final int REQ = 1001;

    /** 按「上次检查 + 间隔」重排下一次；已过期则 3 秒后补一次。 */
    public static void schedule(Context ctx) {
        Store s = new Store(ctx);
        if (s.paused() || s.cookie().length() == 0) {
            s.setNextRunAt(0);
            cancel(ctx);
            return;
        }
        long interval = s.interval() * 60L * 1000L;
        long last = s.lastCheckAt();
        long now = System.currentTimeMillis();
        long next = (last > 0 ? last : now) + interval;
        if (next <= now + 3000) next = now + 3000;
        setAlarmAt(ctx, next);
    }

    /** 直接指定绝对时间，并落库，供状态栏倒计时读取。 */
    public static void setAlarmAt(Context ctx, long at) {
        Store s = new Store(ctx);
        s.setNextRunAt(at);

        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;

        Intent i = new Intent(ctx, AlarmReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ, i, flags);

        am.cancel(pi);
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                // 精确 + 允许在 Doze 中唤醒；已加电池白名单时不受 9 分钟限制
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else if (Build.VERSION.SDK_INT >= 19) {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (SecurityException e) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } catch (Exception ignored) {
            }
        }
    }

    public static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent i = new Intent(ctx, AlarmReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ, i, flags);
        am.cancel(pi);
    }

    /** 距下次检查还有多少秒。基于 lastCheck + interval 实时算，不信任可能被推迟的闹钟时间。 */
    public static long secondsLeft(Context ctx) {
        Store s = new Store(ctx);
        if (s.paused() || s.cookie().length() == 0) return -1;
        long interval = s.interval() * 60L * 1000L;
        long last = s.lastCheckAt();
        if (last <= 0) return -1;
        long left = (last + interval - System.currentTimeMillis()) / 1000L;
        return left < 0 ? 0 : left;
    }
}
