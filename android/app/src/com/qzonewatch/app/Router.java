package com.qzonewatch.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

/** 前端发来的请求在这里分发，替代桌面版的 Flask 路由。 */
public class Router {

    public static JSONObject handle(Context ctx, String path, String body) {
        Store s = new Store(ctx);
        try {
            if ("/api/status".equals(path)) return status(ctx, s);
            if ("/api/posts".equals(path)) return posts(s);
            if ("/api/config".equals(path)) return config(ctx, s, body);
            if ("/api/check".equals(path)) return Checker.run(ctx);
            if ("/api/comments".equals(path)) return comments(s, body);
            if ("/api/posts/read".equals(path)) return markRead(s);
            if ("/api/posts/clear".equals(path)) return clear(s);
            if ("/api/notify-test".equals(path)) {
                Notifier.test(ctx);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("channel", "系统通知");
                return o;
            }
        } catch (Exception e) {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
                return o;
            } catch (Exception ignored) {
            }
        }
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", "未知接口 " + path);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject status(Context ctx, Store s) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("demo", s.cookie().length() == 0);

        JSONObject c = new JSONObject();
        c.put("target_qq", s.targetQq());
        c.put("nickname", s.nickname());
        c.put("cookie", s.cookie().length() > 0 ? "已保存（略）" : "");
        c.put("cookie_set", s.cookie().length() > 0);
        c.put("interval_minutes", s.interval());
        c.put("webhook_url", "");
        c.put("webhook_set", false);
        c.put("notify_browser", s.notifyOn());
        c.put("paused", s.paused());
        c.put("insecure", s.insecure());
        c.put("notify_granted", Notifier.isAllowed(ctx));
        c.put("platform", "android");
        o.put("config", c);

        JSONArray all = new JSONArray(s.postsJson());
        int unread = 0;
        for (int i = 0; i < all.length(); i++) {
            JSONObject p = all.optJSONObject(i);
            if (p != null && p.optBoolean("is_new", false)) unread++;
        }

        JSONObject m = new JSONObject();
        m.put("last_check", s.lastCheck());
        m.put("last_error", s.lastError());
        int ok = s.lastOk();
        m.put("last_check_ok", ok == -1 ? JSONObject.NULL : (ok == 1));
        m.put("baseline_done", s.baselineDone());
        m.put("count_new", unread);
        m.put("count_all", all.length());
        o.put("meta", m);

        o.put("next_check_in", s.cookie().length() > 0 ? Scheduler.secondsLeft(ctx) : JSONObject.NULL);

        // 运行态：界面据此判断「服务是不是真的在跑」「有没有被系统掐住」
        JSONObject run = new JSONObject();
        run.put("service_running", MonitorService.running);
        long beat = s.heartbeatAt();
        run.put("heartbeat_ago", beat > 0
                ? (System.currentTimeMillis() - beat) / 1000L : JSONObject.NULL);
        boolean batteryOk = true;
        boolean powerSave = false;
        try {
            if (ctx instanceof android.app.Activity) {
                batteryOk = MainActivity.batteryOk((android.app.Activity) ctx);
            }
            android.os.PowerManager pm =
                    (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && android.os.Build.VERSION.SDK_INT >= 21) {
                powerSave = pm.isPowerSaveMode();
            }
        } catch (Exception ignored) {
        }
        run.put("battery_ok", batteryOk);
        run.put("power_save", powerSave);
        run.put("interval_seconds", s.interval() * 60L);
        o.put("runtime", run);

        JSONArray logs = new JSONArray(s.logsJson());
        JSONArray brief = new JSONArray();
        for (int i = 0; i < logs.length() && i < 12; i++) brief.put(logs.get(i));
        o.put("logs", brief);
        return o;
    }

    private static JSONObject posts(Store s) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("demo", s.cookie().length() == 0);
        o.put("posts", new JSONArray(s.postsJson()));
        return o;
    }

    private static JSONObject config(Context ctx, Store s, String body) throws Exception {
        JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
        JSONObject o = new JSONObject();

        String newTarget = in.has("target_qq") ? in.optString("target_qq", "").trim() : null;
        if (newTarget != null) {
            if (newTarget.length() == 0 || !newTarget.matches("\\d{5,12}")) {
                o.put("ok", false);
                o.put("error", "QQ 号只能是 5-12 位数字");
                return o;
            }
            if (!newTarget.equals(s.targetQq())) {
                // 换人就把旧缓存清掉，避免混在一起
                s.setPostsJson("[]");
                s.setBaselineDone(false);
                s.setNickname("");
                Checker.addLog(s, "监控对象切换为 " + newTarget + "，已清空旧缓存", true);
            }
            s.setTargetQq(newTarget);
        }

        if (in.has("interval_minutes")) {
            int v = in.optInt("interval_minutes", 30);
            s.setInterval(v);
        }

        String cookie = in.optString("cookie", "").trim();
        if (cookie.length() > 0) {
            if (!Api.hasLoginCookie(cookie)) {
                o.put("ok", false);
                o.put("error", "这串 Cookie 里没有 skey，可能复制得不完整");
                return o;
            }
            s.setCookie(cookie);
        }
        if (in.optBoolean("clear_cookie", false)) {
            s.setCookie("");
            s.setBaselineDone(false);
        }

        if (in.has("notify_browser")) s.putFlag("notify", in.optBoolean("notify_browser", true));
        if (in.has("paused")) s.putFlag("paused", in.optBoolean("paused", false));
        if (in.has("insecure")) s.putFlag("insecure", in.optBoolean("insecure", false));

        Scheduler.schedule(ctx);
        if (s.paused() || s.cookie().length() == 0) {
            MonitorService.stop(ctx);
        } else {
            MonitorService.start(ctx);
        }
        o.put("ok", true);
        return o;
    }

    /** 拉某条说说的完整评论，并回写到缓存，下次打开还在。 */
    private static JSONObject comments(Store s, String body) throws Exception {
        JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
        String tid = in.optString("tid", "").trim();
        if (tid.length() == 0) {
            throw new Exception("缺少动态 id");
        }
        JSONObject res = Api.fetchComments(s.targetQq(), tid, s.cookie(), s.insecure());
        JSONArray arr = res.optJSONArray("comments");
        if (arr != null && arr.length() > 0) {
            JSONArray posts = new JSONArray(s.postsJson());
            for (int i = 0; i < posts.length(); i++) {
                JSONObject p = posts.optJSONObject(i);
                if (p != null && tid.equals(p.optString("id"))) {
                    p.put("comments", arr);
                    p.put("comment_count", Math.max(p.optInt("comment_count", 0), arr.length()));
                    break;
                }
            }
            s.setPostsJson(posts.toString());
        }
        return res;
    }

    private static JSONObject markRead(Store s) throws Exception {
        JSONArray old = new JSONArray(s.postsJson());
        for (int i = 0; i < old.length(); i++) {
            JSONObject p = old.optJSONObject(i);
            if (p != null) p.put("is_new", false);
        }
        s.setPostsJson(old.toString());
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static JSONObject clear(Store s) throws Exception {
        s.setPostsJson("[]");
        s.setBaselineDone(false);
        Checker.addLog(s, "已清空本地缓存", true);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }
}
