package com.qzonewatch.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 检查一轮：逐个监控对象抓取、比对新增、写缓存、发通知。 */
public class Checker {

    private static final int MAX_LOGS = 40;

    private static final Object LOCK = new Object();
    private static long lastDoneAt = 0L;
    private static String lastResult = null;

    /**
     * 串行 + 去重。
     * 前台服务的循环、AlarmManager 的闹钟、界面上的「立即检查」可能同时打到这儿，
     * 没有去重就会同一批动态弹两三次通知。3 秒内的重复调用直接复用上次结果。
     */
    public static JSONObject run(Context ctx) {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (lastResult != null && now - lastDoneAt < 3000L) {
                try {
                    return new JSONObject(lastResult);
                } catch (Exception ignored) {
                }
            }
            JSONObject res = runOnce(ctx);
            lastResult = res.toString();
            lastDoneAt = System.currentTimeMillis();
            return res;
        }
    }

    private static JSONObject runOnce(Context ctx) {
        Store s = new Store(ctx);
        JSONObject res = new JSONObject();
        JSONArray targets = Targets.load(s);
        String cookie = s.cookie();

        if (targets.length() == 0) {
            return fail(s, res, "还没有添加监控对象");
        }
        if (cookie == null || cookie.length() == 0) {
            return fail(s, res, "还没有登录，请先点「登录 QQ 空间」");
        }

        int totalNew = 0;
        int totalCount = 0;
        int okCount = 0;
        boolean anyBaseline = false;
        String firstErr = "";
        JSONArray detail = new JSONArray();

        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            if (!t.optBoolean("enabled", true)) continue;
            if (t.optString("qq", "").length() == 0) continue;

            JSONObject one = checkOne(ctx, s, t, cookie);
            detail.put(one);

            totalNew += one.optInt("new", 0);
            totalCount += one.optInt("count", 0);
            if (one.optBoolean("ok", false)) {
                okCount++;
            } else if (firstErr.length() == 0) {
                firstErr = one.optString("error", "");
            }
            if (one.optBoolean("baseline", false)) anyBaseline = true;
        }

        Targets.save(s, targets);

        // 只要有一个对象成功，就算这一轮跑通了；全失败才把界面打成「检查失败」
        s.setResult(okCount > 0, okCount == 0 ? firstErr : "");

        try {
            res.put("ok", okCount > 0);
            res.put("error", okCount == 0 ? firstErr : "");
            res.put("new_count", totalNew);
            res.put("baseline", anyBaseline);
            res.put("count", totalCount);
            res.put("targets", detail);
        } catch (Exception ignored) {
        }
        return res;
    }

    /** 单个对象。失败只影响自己，不打断其它对象。 */
    private static JSONObject checkOne(Context ctx, Store s, JSONObject t, String cookie) {
        String qq = t.optString("qq", "");
        String who = t.optString("nickname", "");
        if (who.length() == 0) who = qq;
        JSONObject res = new JSONObject();

        try {
            JSONObject data = Api.fetch(qq, cookie, s.insecure());
            JSONArray fresh = data.optJSONArray("posts");
            String nickname = data.optString("nickname", "");
            if (nickname.length() > 0) t.put("nickname", nickname);
            if (nickname.length() == 0) nickname = who;
            if (fresh == null) fresh = new JSONArray();

            boolean baseline = !t.optBoolean("baseline_done", false);
            List<JSONObject> incoming = new ArrayList<JSONObject>();
            for (int i = 0; i < fresh.length(); i++) {
                JSONObject p = fresh.optJSONObject(i);
                if (p != null) incoming.add(p);
            }

            Map<String, JSONObject> old = new HashMap<String, JSONObject>();
            JSONArray cached = Targets.posts(s, qq);
            for (int i = 0; i < cached.length(); i++) {
                JSONObject p = cached.optJSONObject(i);
                if (p != null) old.put(p.optString("id"), p);
            }

            List<JSONObject> merged = new ArrayList<JSONObject>();
            List<JSONObject> newly = new ArrayList<JSONObject>();

            for (JSONObject p : incoming) {
                String id = p.optString("id");
                JSONObject prev = old.get(id);
                if (prev == null) {
                    p.put("is_new", !baseline);
                    p.put("first_seen_at", Times.nowIso());
                    newly.add(p);
                } else {
                    p.put("is_new", prev.optBoolean("is_new", false));
                    p.put("first_seen_at", prev.optString("first_seen_at", Times.nowIso()));
                }
                p.put("target_qq", qq);
                p.put("target_nickname", nickname);
                merged.add(p);
            }
            // 本轮没抓到、但缓存里有的（被删或超出 30 条），保留
            for (JSONObject p : old.values()) {
                if (p == null) continue;
                boolean found = false;
                for (JSONObject m : merged) {
                    if (m.optString("id").equals(p.optString("id"))) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    p.put("target_qq", qq);
                    p.put("target_nickname", nickname);
                    merged.add(p);
                }
            }

            Collections.sort(merged, new Comparator<JSONObject>() {
                public int compare(JSONObject a, JSONObject b) {
                    return b.optString("created_at").compareTo(a.optString("created_at"));
                }
            });

            JSONArray out = new JSONArray();
            for (int i = 0; i < merged.size() && i < Targets.MAX_POSTS; i++) out.put(merged.get(i));
            Targets.setPosts(s, qq, out);

            t.put("baseline_done", true);
            t.put("last_check", Times.nowIso());
            t.put("last_check_at", System.currentTimeMillis());
            t.put("last_ok", 1);
            t.put("last_error", "");

            if (baseline) {
                addLog(s, who + "：首次读取完成，共 " + out.length() + " 条（作为基线）", true);
            } else {
                addLog(s, who + "：检查完成，共 " + fresh.length() + " 条，新增 " + newly.size() + " 条", true);
                if (newly.size() > 0 && s.notifyOn()) {
                    if (!Notifier.isAllowed(ctx)) {
                        addLog(s, "有新动态，但系统没允许通知，去「提醒」里开启", false);
                    } else {
                        // 每个对象最多弹 3 条，避免刷屏
                        int n = Math.min(3, newly.size());
                        for (int i = 0; i < n; i++) {
                            Notifier.notifyNew(ctx, newly.get(i), qq, nickname);
                        }
                    }
                }
            }

            res.put("ok", true);
            res.put("qq", qq);
            res.put("nickname", nickname);
            res.put("new", newly.size());
            res.put("count", fresh.length());
            res.put("baseline", baseline);
            return res;

        } catch (Exception e) {
            String msg;
            if (e instanceof Api.ApiException) {
                msg = e.getMessage();
            } else {
                msg = "未预期的错误：" + e.getMessage();
            }

            try {
                t.put("last_check", Times.nowIso());
                t.put("last_check_at", System.currentTimeMillis());
                t.put("last_ok", 0);
                t.put("last_error", msg);
            } catch (Exception ignored) {
            }
            addLog(s, who + "：检查失败：" + msg, false);

            try {
                res.put("ok", false);
                res.put("qq", qq);
                res.put("nickname", who);
                res.put("error", msg);
                res.put("new", 0);
                res.put("count", 0);
            } catch (Exception ignored) {
            }
            return res;
        }
    }

    private static JSONObject fail(Store s, JSONObject res, String msg) {
        s.setResult(false, msg);
        addLog(s, "检查失败：" + msg, false);
        try {
            res.put("ok", false);
            res.put("error", msg);
            res.put("new_count", 0);
            res.put("count", 0);
        } catch (Exception ignored) {
        }
        return res;
    }

    public static void addLog(Store s, String message, boolean ok) {
        try {
            JSONArray logs = new JSONArray(s.logsJson());
            JSONArray out = new JSONArray();
            JSONObject entry = new JSONObject();
            entry.put("at", Times.nowIso());
            entry.put("message", message);
            entry.put("ok", ok);
            entry.put("count", 1);
            out.put(entry);

            // 和上一条重复就合并计数
            if (logs.length() > 0) {
                JSONObject top = logs.optJSONObject(0);
                if (top != null && message.equals(top.optString("message"))) {
                    entry.put("count", top.optInt("count", 1) + 1);
                    out = new JSONArray();
                    out.put(entry);
                    for (int i = 1; i < logs.length(); i++) out.put(logs.get(i));
                    s.setLogsJson(out.toString());
                    return;
                }
            }
            for (int i = 0; i < logs.length() && i < MAX_LOGS - 1; i++) out.put(logs.get(i));
            s.setLogsJson(out.toString());
        } catch (Exception ignored) {
        }
    }
}
