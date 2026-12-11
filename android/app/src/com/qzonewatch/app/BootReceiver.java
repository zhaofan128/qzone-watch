package com.qzonewatch.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机、升级、App 被重新安装后恢复定时任务和前台服务。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Context ctx = context.getApplicationContext();
        try {
            Scheduler.schedule(ctx);
        } catch (Exception ignored) {
        }
        try {
            Store s = new Store(ctx);
            if (s.cookie().length() > 0 && !s.paused()) {
                MonitorService.start(ctx);
            }
        } catch (Exception ignored) {
        }
    }
}
