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
            // ---- 状态 ----
            if ("/api/status".equals(path)) return status(ctx, s);

            // ---- 动态 ----
            if ("/api/posts".equals(path)) return posts(s, body);
            if ("/api/check".equals(path)) return Checker.run(ctx);
            if ("/api/posts/read".equals(path)) return markRead(s, body);
            if ("/api/posts/clear".equals(path)) return clear(s, body);

            // ---- 评论 ----
            if ("/api/comments".equals(path)) return comments(s, body);
            if ("/api/likes".equals(path)) return likes(s, body);

            // ---- 账号池 ----
            if ("/api/accounts".equals(path)) return accounts(s, body);
            if ("/api/accounts/update".equals(path)) return accountUpdate(s, body);
            if ("/api/accounts/remove".equals(path)) return accountRemove(s, body);
            if ("/api/accounts/test".equals(path)) return accountTest(s, body);

            // ---- 监控对象 ----
            if ("/api/targets".equals(path)) return targets(s, body);
            if ("/api/targets/update".equals(path)) return targetUpdate(s, body);
            if ("/api/targets/remove".equals(path)) return targetRemove(s, body);
            if ("/api/targets/probe".equals(path)) return targetProbe(s, body);

            // ---- 设置 ----
            if ("/api/config".equals(path)) return config(ctx, s, body);
            if ("/api/notify-test".equals(path)) {
                Notifier.test(ctx);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("channel", "系统通知");
                return o;
            }
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            return err(String.valueOf(e.getMessage()));
        }
        return err("未知接口 " + path);
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "未知错误" : msg);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject parse(String body) {
        try {
            return new JSONObject(body == null || body.length() == 0 ? "{}" : body);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // ==================================================================
    // 状态
    // ==================================================================
    private static JSONObject status(Context ctx, Store s) throws Exception {
        JSONObject o = new JSONObject();
        int usable = Accounts.countUsable(s);
        o.put("ok", true);
        o.put("demo", usable == 0);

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
        c.put("accounts", accountList(s));
        c.put("account_count", Accounts.load(s).length());
        c.put("account_usable", usable);
        c.put("target_qq", targets.length() > 0 ? targets.optJSONObject(0).optString("qq") : "");
        c.put("nickname", targets.length() > 0 ? targets.optJSONObject(0).optString("nickname") : "");
        c.put("cookie", usable > 0 ? "已保存（略）" : "");
        c.put("cookie_set", usable > 0);
        c.put("interval_minutes", s.interval());
        c.put("webhook_url", "");
        c.put("webhook_set", false);
        c.put("notify_browser", s.notifyOn());
        c.put("paused", s.paused());
        c.put("insecure", s.insecure());
        c.put("auto_fallback", s.autoFallback());
        c.put("notify_granted", Notifier.isAllowed(ctx));
        c.put("platform", "android");
        o.put("config", c);

        JSONObject m = new JSONObject();
        m.put("last_check", s.lastCheck());
        m.put("last_error", s.lastError());
        int okv = s.lastOk();
        m.put("last_check_ok", okv == -1 ? JSONObject.NULL : (okv == 1));
        m.put("baseline_done", s.baselineDone());
        m.put("count_new", unread);
        m.put("count_all", all);
        m.put("count_targets", list.length());
        m.put("count_accounts", Accounts.load(s).length());
        o.put("meta", m);

        o.put("next_check_in", usable > 0 ? Scheduler.secondsLeft(ctx) : JSONObject.NULL);
        o.put("report", new JSONArray(Checker.lastReport()));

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

    /** 账号列表（不含 Cookie 原文，只给「有没有」） */
    private static JSONArray accountList(Store s) throws Exception {
        JSONArray arr = Accounts.load(s);
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a == null) continue;
            JSONObject item = new JSONObject();
            item.put("id", a.optString("id", ""));
            item.put("label", a.optString("label", "账号"));
            item.put("uin", a.optString("uin", ""));
            item.put("enabled", a.optBoolean("enabled", true));
            item.put("note", a.optString("note", ""));
            item.put("cookie_set", a.optString("cookie", "").length() > 0);
            item.put("cookie", a.optString("cookie", "").length() > 0 ? "已保存（略）" : "");
            item.put("last_ok", a.opt("last_ok"));
            item.put("last_error", a.optString("last_error", ""));
            item.put("last_used_at", a.optString("last_used_at", ""));
            out.put(item);
        }
        return out;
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
            int newCount = 0;
            for (int j = 0; j < posts.length(); j++) {
                JSONObject p = posts.optJSONObject(j);
                if (p != null && p.optBoolean("is_new", false)) newCount++;
            }
            JSONObject item = new JSONObject();
            item.put("qq", qq);
            item.put("nickname", t.optString("nickname", ""));
            item.put("account_id", t.optString("account_id", ""));
            item.put("note", t.optString("note", ""));
            item.put("enabled", t.optBoolean("enabled", true));
            item.put("count_all", posts.length());
            // 未读数直接从刚解析好的数组里数，别再调 Targets.countNew 把整包 JSON 解析第二遍
            item.put("count_new", newCount);
            item.put("last_check", t.optString("last_check", ""));
            int okv = t.optInt("last_ok", -1);
            item.put("last_check_ok", okv == -1 ? JSONObject.NULL : (okv == 1));
            item.put("last_error", t.optString("last_error", ""));
            item.put("strategy", t.optString("strategy", ""));
            item.put("last_account_label", t.optString("last_account_label", ""));
            item.put("probe", t.opt("probe"));
            out.put(item);
        }
        return out;
    }

    // ==================================================================
    // 动态
    // ==================================================================
    private static JSONObject posts(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String only = in.optString("qq", "").trim();
        JSONArray targets = Targets.load(s);

        // 前端带着上次的版本号来：没变化就只回一个几十字节的响应。
        // 不这么做的话，每 20 秒都要把最多 200 条动态序列化成 JSON、
        // 跨 bridge 传进 WebView 再解析一次，滚动时正好撞上就是一次明显掉帧。
        JSONObject o = new JSONObject();
        long rev = s.dataRev();
        if (in.optLong("rev", -1L) == rev) {
            o.put("ok", true);
            o.put("rev", rev);
            o.put("changed", false);
            return o;
        }

        List<JSONObject> all = new ArrayList<JSONObject>();

        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;
            if (only.length() > 0 && !only.equals(qq)) continue;

            String nick = t.optString("nickname", "");
            if (nick.length() == 0) nick = qq;
            String note = t.optString("note", "");

            JSONArray arr = Targets.posts(s, qq);
            for (int j = 0; j < arr.length(); j++) {
                JSONObject p = arr.optJSONObject(j);
                if (p == null) continue;
                p.put("target_qq", qq);
                p.put("target_nickname", nick);
                p.put("target_note", note);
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

        o.put("ok", true);
        o.put("demo", Accounts.countUsable(s) == 0);
        o.put("posts", out);
        o.put("rev", rev);
        o.put("changed", true);
        return o;
    }

    // ==================================================================
    // 评论
    // ==================================================================
    private static JSONObject comments(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String tid = in.optString("tid", "").trim();
        String qq = in.optString("qq", "").trim();
        int pos = in.optInt("pos", 0);
        int num = Math.min(100, Math.max(10, in.optInt("num", 50)));

        if (tid.length() == 0) throw new IllegalArgumentException("缺少动态 id");
        if (qq.length() == 0) qq = Targets.findOwner(s, tid);
        if (qq.length() == 0) throw new IllegalArgumentException("找不到这条动态属于哪个对象");

        JSONObject target = Targets.find(Targets.load(s), qq);
        if (target == null) {
            target = new JSONObject();
            target.put("qq", qq);
            target.put("account_id", "");
        }

        // 第一页且缓存里已有全量评论，直接给缓存
        if (pos == 0) {
            JSONArray cached = Targets.posts(s, qq);
            for (int i = 0; i < cached.length(); i++) {
                JSONObject p = cached.optJSONObject(i);
                if (p == null) continue;
                if (!tid.equals(p.optString("id"))) continue;
                if (p.optBoolean("comments_full", false)) {
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("comments", p.optJSONArray("comments"));
                    o.put("total", p.optInt("comment_count", 0));
                    o.put("has_more", false);
                    o.put("pos", 0);
                    o.put("from_cache", true);
                    return o;
                }
                break;
            }
        }

        List<JSONObject> candidates = Accounts.candidates(s, target, s.autoFallback());
        if (candidates.isEmpty()) throw new IllegalArgumentException("还没有可用账号");

        List<String> errors = new ArrayList<String>();
        for (JSONObject acc : candidates) {
            try {
                JSONObject res = Api.fetchComments(qq, tid, acc.optString("cookie", ""),
                        s.insecure(), pos, num);
                if (pos == 0) {
                    Targets.setComments(s, qq, tid,
                            res.optJSONArray("comments"),
                            res.optInt("total", 0),
                            !res.optBoolean("has_more", false));
                }
                res.put("ok", true);
                res.put("from_cache", false);
                res.put("account_label", acc.optString("label", acc.optString("uin", "")));
                return res;
            } catch (Exception e) {
                String m = (e instanceof Api.ApiException)
                        ? e.getMessage() : ("网络请求失败：" + e.getMessage());
                errors.add(m);
            }
        }

        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("error", errors.isEmpty() ? "接口没有返回评论内容" : errors.get(errors.size() - 1));
        JSONArray tried = new JSONArray();
        for (String m : errors) tried.put(m);
        o.put("tried", tried);
        return o;
    }

    private static JSONObject likes(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String qq = in.optString("qq", "").trim();
        String tid = in.optString("tid", "").trim();
        if (qq.length() == 0) qq = Targets.findOwner(s, tid);
        if (qq.length() == 0 || tid.length() == 0) {
            throw new IllegalArgumentException("缺少参数");
        }
        JSONObject target = Targets.find(Targets.load(s), qq);
        if (target == null) {
            target = new JSONObject();
            target.put("qq", qq);
        }
        JSONArray out = new JSONArray();
        for (JSONObject acc : Accounts.candidates(s, target, s.autoFallback())) {
            out = Api.fetchLikes(qq, tid, acc.optString("cookie", ""), s.insecure());
            if (out.length() > 0) break;
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("likes", out);
        return o;
    }

    // ==================================================================
    // 账号池
    // ==================================================================
    private static JSONObject accounts(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        JSONObject o = new JSONObject();

        if (in.has("add")) {
            JSONObject add = in.optJSONObject("add");
            if (add == null) add = in;
            Accounts.add(s, add.optString("cookie", ""),
                    add.optString("label", ""), add.optString("note", ""));
            Checker.addLog(s, "已添加账号", true);
        }

        o.put("ok", true);
        o.put("accounts", accountList(s));
        return o;
    }

    private static JSONObject accountUpdate(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String id = in.optString("id", "");
        if (id.length() == 0) throw new IllegalArgumentException("缺少账号 id");
        Accounts.update(s, id, in);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("accounts", accountList(s));
        return o;
    }

    private static JSONObject accountRemove(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String id = in.optString("id", "");
        if (id.length() == 0) throw new IllegalArgumentException("缺少账号 id");
        Accounts.remove(s, id);
        Checker.addLog(s, "已移除账号", true);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("accounts", accountList(s));
        o.put("targets", targetList(s, Targets.load(s)));
        return o;
    }

    /** 用某个账号试读所有对象，看它到底能读几个。 */
    private static JSONObject accountTest(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String id = in.optString("id", "");
        JSONObject acc = Accounts.find(Accounts.load(s), id);
        if (acc == null) throw new IllegalArgumentException("账号不存在");

        JSONArray targets = Targets.load(s);
        JSONArray results = new JSONArray();
        int okCount = 0;
        String firstErr = "";

        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            if (!t.optBoolean("enabled", true)) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;

            JSONObject r = new JSONObject();
            r.put("qq", qq);
            try {
                JSONObject data = Api.fetch(qq, acc.optString("cookie", ""), s.insecure());
                r.put("ok", true);
                r.put("nickname", data.optString("nickname", ""));
                r.put("count", data.optJSONArray("posts") == null
                        ? 0 : data.optJSONArray("posts").length());
                okCount++;
            } catch (Exception e) {
                String m = (e instanceof Api.ApiException)
                        ? e.getMessage() : String.valueOf(e.getMessage());
                r.put("ok", false);
                r.put("error", m);
                if (firstErr.length() == 0) firstErr = m;
            }
            results.put(r);
        }

        Accounts.setResult(s, id, okCount > 0, okCount > 0 ? "" : firstErr);

        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("results", results);
        o.put("usable", okCount > 0);
        o.put("ok_count", okCount);
        return o;
    }

    // ==================================================================
    // 监控对象
    // ==================================================================
    private static JSONObject targets(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        JSONObject o = new JSONObject();

        if (in.has("add")) {
            JSONObject add = in.optJSONObject("add");
            if (add == null) add = in;
            String qq = add.optString("qq", add.optString("add_target", "")).trim();
            Targets.add(s, qq, add.optString("account_id", ""), add.optString("note", ""));
            Checker.addLog(s, "添加监控对象 " + qq + "，等下一次检查建立基线", true);
        }

        // 兼容老前端：只传 add_target
        if (in.has("add_target")) {
            String qq = in.optString("add_target", "").trim();
            if (qq.length() > 0 && Targets.find(Targets.load(s), qq) == null) {
                Targets.add(s, qq, "", "");
            }
        }

        o.put("ok", true);
        o.put("targets", targetList(s, Targets.load(s)));
        o.put("accounts", accountList(s));
        return o;
    }

    private static JSONObject targetUpdate(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String qq = in.optString("qq", "");
        if (qq.length() == 0) throw new IllegalArgumentException("缺少 QQ 号");
        Targets.update(s, qq, in);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("targets", targetList(s, Targets.load(s)));
        return o;
    }

    private static JSONObject targetRemove(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String qq = in.optString("qq", "").trim();
        if (qq.length() == 0) throw new IllegalArgumentException("缺少 QQ 号");
        Targets.remove(s, qq);
        Checker.addLog(s, "已移除监控对象 " + qq, true);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("targets", targetList(s, Targets.load(s)));
        return o;
    }

    /** 探测这个对象到底能不能读，以及卡在哪一步。 */
    private static JSONObject targetProbe(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String qq = in.optString("qq", "").trim();
        if (qq.length() == 0) throw new IllegalArgumentException("缺少 QQ 号");

        JSONObject target = Targets.find(Targets.load(s), qq);
        if (target == null) throw new IllegalArgumentException("监控对象不存在");

        List<JSONObject> accounts = Accounts.candidates(s, target, true);
        if (accounts.isEmpty()) throw new IllegalArgumentException("还没有可用账号");

        JSONArray attempts = new JSONArray();
        JSONObject best = null;

        for (JSONObject acc : accounts) {
            JSONObject r = Api.probe(qq, acc.optString("cookie", ""), s.insecure());
            r.put("account_id", acc.optString("id", ""));
            r.put("account_label", acc.optString("label", acc.optString("uin", "")));
            attempts.put(r);
            Accounts.setResult(s, acc.optString("id", ""),
                    r.optBoolean("moods", false), r.optString("hint", ""));
            if (r.optBoolean("moods", false)) {
                best = r;
                break;
            }
        }

        JSONObject chosen = best != null ? best : attempts.optJSONObject(0);

        JSONObject patch = new JSONObject();
        patch.put("probe", chosen);
        if (chosen != null && chosen.optString("nickname", "").length() > 0) {
            patch.put("nickname", chosen.optString("nickname", ""));
        }
        Targets.update(s, qq, patch);

        if (best != null) {
            Checker.addLog(s, qq + "：可读（账号 "
                    + best.optString("account_label", "") + "）", true);
        } else if (chosen != null) {
            Checker.addLog(s, qq + "：读不到 · " + chosen.optString("hint", ""), false);
        }

        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("readable", best != null);
        o.put("report", chosen == null ? new JSONObject() : chosen);
        o.put("attempts", attempts);
        return o;
    }

    // ==================================================================
    // 设置
    // ==================================================================
    private static JSONObject config(Context ctx, Store s, String body) throws Exception {
        JSONObject in = parse(body);

        if (in.has("interval_minutes")) {
            s.setInterval(in.optInt("interval_minutes", 30));
        }
        // 老前端直接传 cookie：当成新增账号
        String cookie = in.optString("cookie", "").trim();
        if (cookie.length() > 0) {
            if (!Api.hasLoginCookie(cookie)) {
                throw new IllegalArgumentException("这串 Cookie 里没有 skey，可能复制得不完整");
            }
            try {
                Accounts.add(s, cookie, "", "");
            } catch (IllegalArgumentException e) {
                // 已经在池子里就不算错
                if (e.getMessage() == null || !e.getMessage().contains("已经在列表里")) throw e;
            }
        }
        if (in.optBoolean("clear_cookie", false)) {
            JSONArray arr = Accounts.load(s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a != null) a.put("enabled", false);
            }
            Accounts.save(s, arr);
        }

        if (in.has("notify_browser")) s.putFlag("notify", in.optBoolean("notify_browser", true));
        if (in.has("paused")) s.putFlag("paused", in.optBoolean("paused", false));
        if (in.has("insecure")) s.putFlag("insecure", in.optBoolean("insecure", false));
        if (in.has("auto_fallback")) s.setAutoFallback(in.optBoolean("auto_fallback", true));

        Scheduler.schedule(ctx);
        if (s.paused() || Accounts.countUsable(s) == 0) {
            MonitorService.stop(ctx);
        } else {
            MonitorService.start(ctx);
        }
        return ok();
    }

    private static JSONObject markRead(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String only = in.optString("qq", "").trim();
        JSONArray targets = Targets.load(s);
        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;
            if (only.length() > 0 && !only.equals(qq)) continue;

            JSONArray old = Targets.posts(s, qq);
            for (int j = 0; j < old.length(); j++) {
                JSONObject p = old.optJSONObject(j);
                if (p != null) p.put("is_new", false);
            }
            Targets.setPosts(s, qq, old);
        }
        return ok();
    }

    private static JSONObject clear(Store s, String body) throws Exception {
        JSONObject in = parse(body);
        String only = in.optString("qq", "").trim();
        JSONArray targets = Targets.load(s);
        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;
            if (only.length() > 0 && !only.equals(qq)) continue;
            Targets.setPosts(s, qq, new JSONArray());
            t.put("baseline_done", false);
        }
        Targets.save(s, targets);
        s.setBaselineDone(false);
        Checker.addLog(s, "已清空本地缓存", true);
        return ok();
    }
}
