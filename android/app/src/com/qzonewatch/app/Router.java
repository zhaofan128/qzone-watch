package com.qzonewatch.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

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

        JSONArray targets = Targets.load(s);
        JSONArray list = targetList(s, targets);

        int unread = 0;
        int all = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject t = list.optJSONObject(i);
            if (t == null) continue;
            unread += t.optInt("count_new", 0);
            all += t.optInt("count_all", 0);
        }

        JSONObject c = new JSONObject();
        c.put("targets", list);
        c.put("target_qq", targets.length() > 0 ? targets.optJSONObject(0).optString("qq") : "");
        c.put("nickname", targets.length() > 0 ? targets.optJSONObject(0).optString("nickname") : "");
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

        JSONObject m = new JSONObject();
        m.put("last_check", s.lastCheck());
        m.put("last_error", s.lastError());
        int ok = s.lastOk();
        m.put("last_check_ok", ok == -1 ? JSONObject.NULL : (ok == 1));
        m.put("baseline_done", s.baselineDone());
        m.put("count_new", unread);
        m.put("count_all", all);
        m.put("count_targets", list.length());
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

    /** 监控对象列表，带各自的未读数和上次检查状态 */
    private static JSONArray targetList(Store s, JSONArray targets) throws Exception {
        JSONArray out = new JSONArray();
        if (targets == null) return out;
        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;

            JSONArray posts = Targets.posts(s, qq);
            JSONObject item = new JSONObject();
            item.put("qq", qq);
            item.put("nickname", t.optString("nickname", ""));
            item.put("enabled", t.optBoolean("enabled", true));
            item.put("count_all", posts.length());
            item.put("count_new", Targets.countNew(s, qq));
            item.put("last_check", t.optString("last_check", ""));
            int ok = t.optInt("last_ok", -1);
            item.put("last_check_ok", ok == -1 ? JSONObject.NULL : (ok == 1));
            item.put("last_error", t.optString("last_error", ""));
            out.put(item);
        }
        return out;
    }

    /** 所有对象的动态合并成一个列表，每条带上来源 */
    private static JSONObject posts(Store s) throws Exception {
        JSONArray targets = Targets.load(s);
        List<JSONObject> all = new ArrayList<JSONObject>();

        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;
            String nick = t.optString("nickname", "");
            if (nick.length() == 0) nick = qq;

            JSONArray arr = Targets.posts(s, qq);
            for (int j = 0; j < arr.length(); j++) {
                JSONObject p = arr.optJSONObject(j);
                if (p == null) continue;
                p.put("target_qq", qq);
                p.put("target_nickname", nick);
                all.add(p);
            }
        }

        Collections.sort(all, new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                return b.optString("created_at").compareTo(a.optString("created_at"));
            }
        });

        JSONArray out = new JSONArray();
        for (int i = 0; i < all.size() && i < 200; i++) out.put(all.get(i));

        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("demo", s.cookie().length() == 0);
        o.put("posts", out);
        return o;
    }

    private static JSONObject config(Context ctx, Store s, String body) throws Exception {
        JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
        JSONObject o = new JSONObject();

        // —— 添加监控对象 ——
        if (in.has("add_target")) {
            String qq = in.optString("add_target", "").trim();
            if (!qq.matches("\\d{5,12}")) {
                o.put("ok", false);
                o.put("error", "QQ 号只能是 5-12 位数字");
                return o;
            }
            JSONArray before = Targets.load(s);
            if (Targets.find(before, qq) != null) {
                o.put("ok", false);
                o.put("error", "这个 QQ 已经在列表里了");
                return o;
            }
            Targets.add(s, qq);
            Checker.addLog(s, "添加监控对象 " + qq + "，等下一次检查建立基线", true);
        }

        // —— 移除监控对象 ——
        if (in.has("remove_target")) {
            String qq = in.optString("remove_target", "").trim();
            if (qq.length() > 0) {
                Targets.remove(s, qq);
                Checker.addLog(s, "已移除监控对象 " + qq, true);
            }
        }

        // 兼容老前端：只传 target_qq 时，列表为空就当成新增
        if (in.has("target_qq")) {
            String qq = in.optString("target_qq", "").trim();
            if (qq.length() > 0) {
                if (!qq.matches("\\d{5,12}")) {
                    o.put("ok", false);
                    o.put("error", "QQ 号只能是 5-12 位数字");
                    return o;
                }
                if (Targets.load(s).length() == 0) Targets.add(s, qq);
            }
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

    /** 拉某条说说的完整评论，并回写到对应对象的缓存。 */
    private static JSONObject comments(Store s, String body) throws Exception {
        JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
        String tid = in.optString("tid", "").trim();
        String qq = in.optString("qq", "").trim();
        if (qq.length() == 0) qq = Targets.firstQq(s);
        if (tid.length() == 0) {
            throw new Exception("缺少动态 id");
        }
        if (qq.length() == 0) {
            throw new Exception("还没有监控对象");
        }

        JSONObject res = Api.fetchComments(qq, tid, s.cookie(), s.insecure());
        JSONArray arr = res.optJSONArray("comments");
        if (arr != null && arr.length() > 0) {
            JSONArray posts = Targets.posts(s, qq);
            for (int i = 0; i < posts.length(); i++) {
                JSONObject p = posts.optJSONObject(i);
                if (p != null && tid.equals(p.optString("id"))) {
                    p.put("comments", arr);
                    p.put("comment_count", Math.max(p.optInt("comment_count", 0), arr.length()));
                    break;
                }
            }
            Targets.setPosts(s, qq, posts);
        }
        return res;
    }

    private static JSONObject markRead(Store s) throws Exception {
        JSONArray targets = Targets.load(s);
        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;

            JSONArray old = Targets.posts(s, qq);
            for (int j = 0; j < old.length(); j++) {
                JSONObject p = old.optJSONObject(j);
                if (p != null) p.put("is_new", false);
            }
            Targets.setPosts(s, qq, old);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static JSONObject clear(Store s) throws Exception {
        JSONArray targets = Targets.load(s);
        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;
            Targets.setPosts(s, qq, new JSONArray());
            t.put("baseline_done", false);
        }
        Targets.save(s, targets);
        s.setBaselineDone(false);
        Checker.addLog(s, "已清空本地缓存", true);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }
}
