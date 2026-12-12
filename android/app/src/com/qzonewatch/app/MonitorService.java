package com.qzonewatch.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 常驻前台服务：既保活，也是真正干活的地方。
 *
 * 为什么检查要放在这里，而不是只靠 AlarmManager？
 * Android 在 Doze 下把 setAndAllowWhileIdle 限制成每 9 分钟最多一次，
 * 5 分钟、10 分钟的间隔根本触发不了，表现就是「设了 5 分钟，实际 12 分钟才来」。
 * 前台服务进程优先级高，亮屏/充电/未深度 Doze 时能按秒级粒度准点跑。
 *
 * 分工：
 *   - 本服务的循环负责日常准点检查（主力）
 *   - AlarmManager 负责进程被系统杀掉之后把 App 叫醒（兜底）
 * 两边都会调 Checker.run()，Checker 内部有并发去重，不会重复通知。
 *
 * 注意：这里刻意不用 HandlerThread。HandlerThread.getLooper() 会阻塞等 Looper 就绪，
 * 在冷启动、CPU 繁忙时可能超过 5 秒，导致系统抛
 * 「startForegroundService() did not then call Service.startForeground()」把进程干掉。
 * 所以 tick 挂在主线程（只做几毫秒的判断），真正联网交给线程池。
 */
public class MonitorService extends Service {

    public static final String ACTION_CHECK = "com.qzonewatch.app.CHECK";
    public static final String ACTION_RELOAD = "com.qzonewatch.app.RELOAD";

    private static final String CHANNEL = "qzone_monitor";
    private static final int NOTI_ID = 2001;
    private static final long TICK_MS = 20_000L;

    /** 供路由层查询服务是否活着 */
    public static volatile boolean running = false;

    private Handler ui;
    private ExecutorService pool;
    private volatile long lastBeat = 0;
    private volatile boolean checking = false;
    /** 上一次写进通知栏的文案，没变就不重复 notify（每次都是一次跨进程调用） */
    private String lastNoteText = "";

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, MonitorService.class);
            i.setAction(ACTION_RELOAD);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception ignored) {
            // Android 12+ 禁止后台启动前台服务；此时闹钟仍在工作
        }
    }

    /** 请求立即检查一次（后台线程，不阻塞调用方） */
    public static void checkNow(Context ctx) {
        try {
            Intent i = new Intent(ctx, MonitorService.class);
            i.setAction(ACTION_CHECK);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            try {
                ctx.sendBroadcast(new Intent(ctx, AlarmReceiver.class));
            } catch (Exception ignored) {
            }
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, MonitorService.class));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        ui = new Handler(Looper.getMainLooper());
        pool = Executors.newSingleThreadExecutor();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 系统只给 5 秒进前台，超时直接抛 RemoteServiceException 杀进程。
        // 所以第一件事就是挂通知，先简单后精致。
        boolean ok = false;
        try {
            startForeground(NOTI_ID, buildNotification("准备检查"));
            ok = true;
        } catch (Throwable t) {
            try {
                Notification bare = new Notification.Builder(this)
                        .setSmallIcon(android.R.drawable.stat_notify_sync)
                        .setContentTitle("空间盯梢正在运行")
                        .setContentText("后台监控中")
                        .setOngoing(true)
                        .build();
                startForeground(NOTI_ID, bare);
                ok = true;
            } catch (Throwable ignored) {
            }
        }
        if (!ok) {
            stopSelf();
            return START_NOT_STICKY;
        }

        String action = intent == null ? null : intent.getAction();
        if (ACTION_CHECK.equals(action)) {
            triggerCheck(true);
        }

        // 幂等：重复 start 不叠加循环
        if (ui != null) {
            ui.removeCallbacks(tick);
            ui.post(tick);
        }
        return START_STICKY;
    }

    /** 每 20 秒醒一次：写心跳、看看到点没有、顺带刷新通知文案。 */
    private final Runnable tick = new Runnable() {
        public void run() {
            try {
                Store s = new Store(MonitorService.this);
                long now = System.currentTimeMillis();
                if (now - lastBeat > 60_000L) {
                    lastBeat = now;
                    s.beat();
                }
                if (!s.paused() && s.hasUsableAccount()) {
                    long interval = s.interval() * 60_000L;
                    long last = s.lastCheckAt();
                    if (last <= 0 || (now - last) >= interval) {
                        android.util.Log.i("QzoneWatch", "tick: 到点，触发检查（上次 "
                                + (last <= 0 ? "从未" : ((now - last) / 1000) + " 秒前") + "）");
                        triggerCheck(false);
                    } else {
                        updateNotification(last, interval);
                    }
                }
            } catch (Throwable ignored) {
            }
            if (ui != null) ui.postDelayed(this, TICK_MS);
        }
    };

    private void triggerCheck(final boolean manual) {
        if (checking || pool == null) return;
        checking = true;
        pool.execute(new Runnable() {
            public void run() {
                PowerManager.WakeLock wl = null;
                try {
                    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qzone:check");
                        wl.acquire(90_000L);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    org.json.JSONObject r = Checker.run(MonitorService.this);
                    android.util.Log.i("QzoneWatch", "check 完成 ok=" + r.optBoolean("ok")
                            + " new=" + r.optInt("new_count") + " err=" + r.optString("error"));
                } catch (Throwable t) {
                    android.util.Log.e("QzoneWatch", "check 抛异常", t);
                } finally {
                    if (wl != null && wl.isHeld()) {
                        try { wl.release(); } catch (Throwable ignored) {}
                    }
                    checking = false;
                    try {
                        Store s = new Store(MonitorService.this);
                        long interval = s.interval() * 60_000L;
                        updateNotification(s.lastCheckAt(), interval);
                        Scheduler.schedule(MonitorService.this);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private void updateNotification(long lastCheckAt, long interval) {
        try {
            String text;
            if (lastCheckAt <= 0) {
                text = "等待第一次检查";
            } else {
                long mins = (System.currentTimeMillis() - lastCheckAt) / 60_000L;
                long gap = interval / 60_000L;
                text = "上次检查 " + (mins <= 0 ? "刚刚" : mins + " 分钟前") + " · 每 " + gap + " 分钟";
            }
            // 这段 tick 跑在主线程（和界面共用 Looper）。文案没变就别再 notify，
            // 否则每 20 秒一次跨进程调用，滚动时正好撞上就是一次掉帧。
            if (text.equals(lastNoteText)) return;
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTI_ID, buildNotification(text));
            lastNoteText = text;
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(String text) {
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
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            if (ui != null) ui.removeCallbacksAndMessages(null);
            if (pool != null) pool.shutdownNow();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
