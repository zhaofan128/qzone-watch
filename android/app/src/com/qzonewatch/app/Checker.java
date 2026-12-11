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

/** 检查一次：抓取、比对新增、写缓存、发通知。 */
public class Checker {

    private static final int MAX_POSTS = 200;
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
        String qq = s.targetQq();
        String cookie = s.cookie();

        try {
            if (qq == null || qq.length() == 0) {
                return fail(s, res, "还没有填 QQ 号");
            }
            if (cookie == null || cookie.length() == 0) {
                return fail(s, res, "还没有登录，请先点「登录 QQ 空间」");
            }

            JSONObject data = Api.fetch(qq, cookie, s.insecure());
            JSONArray fresh = data.optJSONArray("posts");
            String nickname = data.optString("nickname", "");
            if (nickname.length() > 0 && !nickname.equals(s.nickname())) s.setNickname(nickname);
            if (fresh == null) fresh = new JSONArray();

            boolean baseline = !s.baselineDone();
            List<JSONObject> incoming = new ArrayList<JSONObject>();
            for (int i = 0; i < fresh.length(); i++) {
                JSONObject p = fresh.optJSONObject(i);
                if (p != null) incoming.add(p);
            }

            // 读取已有缓存
            Map<String, JSONObject> old = new HashMap<String, JSONObject>();
            JSONArray cached = new JSONArray(s.postsJson());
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
                merged.add(p);
            }
            // 本轮没抓到、但缓存里有的（被删或超出 30 条），保留
            for (JSONObject p : old.values()) {
                if (p == null) continue;
                boolean found = false;
                for (JSONObject m : merged) {
                    if (m.optString("id").equals(p.optString("id"))) { found = true; break; }
                }
                if (!found) merged.add(p);
            }

            Collections.sort(merged, new Comparator<JSONObject>() {
                public int compare(JSONObject a, JSONObject b) {
                    return b.optString("created_at").compareTo(a.optString("created_at"));
                }
            });

            JSONArray out = new JSONArray();
            for (int i = 0; i < merged.size() && i < MAX_POSTS; i++) out.put(merged.get(i));
            s.setPostsJson(out.toString());
            s.setBaselineDone(true);
            s.setResult(true, "");

            if (baseline) {
                addLog(s, "首次读取完成，共 " + out.length() + " 条（作为基线）", true);
            } else {
                addLog(s, "检查完成，共 " + fresh.length() + " 条，新增 " + newly.size() + " 条", true);
                if (newly.size() > 0 && s.notifyOn()) {
                    if (!Notifier.isAllowed(ctx)) {
                        addLog(s, "有新动态，但系统没允许通知，去「提醒」里开启", false);
                    } else {
                        // 最多弹 3 条，避免刷屏
                        int n = Math.min(3, newly.size());
                        for (int i = 0; i < n; i++) {
                            Notifier.notifyNew(ctx, newly.get(i), qq, s.nickname());
                        }
                    }
                }
            }

            res.put("ok", true);
            res.put("error", "");
            res.put("new_count", newly.size());
            res.put("baseline", baseline);
            res.put("count", fresh.length());
            return res;

        } catch (Api.ApiException e) {
            return fail(s, res, e.getMessage());
        } catch (Exception e) {
            return fail(s, res, "未预期的错误：" + e.getMessage());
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
