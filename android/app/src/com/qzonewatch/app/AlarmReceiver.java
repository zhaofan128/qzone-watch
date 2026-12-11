package com.qzonewatch.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

/** 定时触发的检查。用 goAsync 让广播存活到请求结束。 */
public class AlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        final Context ctx = context.getApplicationContext();
        final Store store = new Store(ctx);
        if (store.paused()) {
            Scheduler.schedule(ctx);
            return;
        }
        if (store.cookie().length() == 0) {
            Scheduler.schedule(ctx);
            return;
        }

        final PendingResult pending = goAsync();
        final PowerManager.WakeLock[] wl = new PowerManager.WakeLock[1];
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl[0] = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qzone:check");
                wl[0].acquire(60000);
            }
        } catch (Exception ignored) {
        }

        new Thread(new Runnable() {
            public void run() {
                try {
                    Checker.run(ctx);
                } catch (Throwable ignored) {
                } finally {
                    Scheduler.schedule(ctx);
                    if (wl[0] != null && wl[0].isHeld()) {
                        try { wl[0].release(); } catch (Exception ignored) {}
                    }
                    pending.finish();
                }
            }
        }).start();
    }
}
