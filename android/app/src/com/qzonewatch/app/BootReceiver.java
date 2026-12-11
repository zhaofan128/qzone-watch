package com.qzonewatch.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机或升级后恢复定时任务。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            Scheduler.schedule(context.getApplicationContext());
        } catch (Exception ignored) {
        }
    }
}
