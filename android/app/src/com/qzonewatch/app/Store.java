package com.qzonewatch.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 配置与缓存的本地存储，等价于桌面版的 data/state.json。
 *
 * v2 的账号池放在 Accounts 里（accounts 这个 key），
 * 这里的 cookie()/setCookie() 只保留给老版本迁移和 WebView 取登录态用。
 */
public class Store {
    private static final String NAME = "qzone_watch";
    private static final Object REV_LOCK = new Object();
    private final SharedPreferences sp;

    public Store(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    /**
     * 数据版本号。动态或监控对象一有写入就 +1。
     *
     * 前端每 20 秒轮询一次，带着上次的版本号来；版本没变就直接回一个几字节的
     * 「没变化」，不用把几百 KB 的动态 JSON 重新序列化、传给 WebView、再解析一遍。
     * 这是滑动时周期性卡顿的主要来源之一。
     */
    public long dataRev() {
        return sp.getLong("data_rev", 0L);
    }

    public void bumpDataRev() {
        synchronized (REV_LOCK) {
            sp.edit().putLong("data_rev", sp.getLong("data_rev", 0L) + 1L).apply();
        }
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

    /**
     * 「当前登录态」。
     *
     * v2 起真实数据在 Accounts 里，这个方法返回第一个可用账号的 Cookie，
     * 给 WebView（看评论原文）和登录页复用，保持向后兼容。
     *
     * 注意：这里必须直接读原始 JSON，绝不能走 Accounts.load()——
     * 那会触发迁移逻辑，而迁移又要调本方法取旧 Cookie，无限递归直接爆栈
     * （启动即闪退的根因就是它）。
     */
    public String cookie() {
        try {
            String raw = str(Accounts.KEY, "");
            if (raw != null && raw.length() > 2) {
                org.json.JSONArray arr = new org.json.JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject a = arr.optJSONObject(i);
                    if (a == null) continue;
                    if (!a.optBoolean("enabled", true)) continue;
                    String ck = a.optString("cookie", "");
                    if (ck.length() > 0) return ck;
                }
            }
        } catch (Exception ignored) {
        }
        return str("cookie", "");
    }

    /** 兼容老接口：写进 legacy key，下次 Accounts.load 会自动迁移成账号。 */
    public void setCookie(String v) { put("cookie", v); }

    public int interval() {
        int v = num("interval", 30);
        return v < 5 ? 5 : (v > 1440 ? 1440 : v);
    }
    public void setInterval(int v) { putNum("interval", v); }

    public boolean paused() { return flag("paused", false); }
    public boolean notifyOn() { return flag("notify", true); }

    /** 指定账号读不到时，是否自动换其它账号重试。 */
    public boolean autoFallback() { return flag("auto_fallback", true); }
    public void setAutoFallback(boolean v) { putFlag("auto_fallback", v); }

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

    /** 是否还有可用账号（有 Cookie 且启用）。 */
    public boolean hasUsableAccount() {
        return Accounts.countUsable(this) > 0;
    }
}
