package com.qzonewatch.app;

import android.content.Context;
import android.content.SharedPreferences;

/** 配置与缓存的本地存储，等价于桌面版的 data/state.json。 */
public class Store {
    private static final String NAME = "qzone_watch";
    private final SharedPreferences sp;

    public Store(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public String str(String k, String def) {
        return sp.getString(k, def);
    }

    public void put(String k, String v) {
        sp.edit().putString(k, v).apply();
    }

    public int num(String k, int def) {
        return sp.getInt(k, def);
    }

    public void putNum(String k, int v) {
        sp.edit().putInt(k, v).apply();
    }

    public boolean flag(String k, boolean def) {
        return sp.getBoolean(k, def);
    }

    public void putFlag(String k, boolean v) {
        sp.edit().putBoolean(k, v).apply();
    }

    public void remove(String k) {
        sp.edit().remove(k).apply();
    }

    // ---- 常用字段 ----
    public String targetQq() { return str("target_qq", ""); }
    public void setTargetQq(String v) { put("target_qq", v); }

    public String cookie() { return str("cookie", ""); }
    public void setCookie(String v) { put("cookie", v); }

    public int interval() {
        int v = num("interval", 30);
        return v < 5 ? 5 : (v > 1440 ? 1440 : v);
    }
    public void setInterval(int v) { putNum("interval", v); }

    public boolean paused() { return flag("paused", false); }
    public boolean notifyOn() { return flag("notify", true); }

    /** 兼容模式：跳过证书校验，仅在代理/VPN 导致证书错误时手动开启。 */
    public boolean insecure() { return flag("insecure", false); }
    public String nickname() { return str("nickname", ""); }
    public void setNickname(String v) { put("nickname", v); }

    public boolean baselineDone() { return flag("baseline_done", false); }
    public void setBaselineDone(boolean v) { putFlag("baseline_done", v); }

    public String lastCheck() { return str("last_check", ""); }
    public String lastError() { return str("last_error", ""); }
    public int lastOk() { return num("last_ok", -1); }

    public void setResult(boolean ok, String err) {
        put("last_check", Times.nowIso());
        put("last_error", ok ? "" : (err == null ? "未知错误" : err));
        putNum("last_ok", ok ? 1 : 0);
        sp.edit().putLong("last_check_at", System.currentTimeMillis()).apply();
    }

    /** 上次检查的毫秒时间戳，用于按「上次 + 间隔」精确排下一次。 */
    public long lastCheckAt() { return sp.getLong("last_check_at", 0L); }

    /** 前台服务心跳，用来判断保活服务是否还活着。 */
    public long heartbeatAt() { return sp.getLong("heartbeat_at", 0L); }
    public void beat() { sp.edit().putLong("heartbeat_at", System.currentTimeMillis()).apply(); }

    public long nextRunAt() { return sp.getLong("next_run_at", 0L); }
    public void setNextRunAt(long v) { sp.edit().putLong("next_run_at", v).apply(); }

    public String postsJson() { return str("posts", "[]"); }
    public void setPostsJson(String v) { put("posts", v); }

    public String logsJson() { return str("logs", "[]"); }
    public void setLogsJson(String v) { put("logs", v); }
}
