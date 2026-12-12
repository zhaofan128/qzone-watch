package com.qzonewatch.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 检查一轮：逐个监控对象抓取、比对新增、写缓存、发通知。
 *
 * v2 的账号策略：每个对象先按它绑定的账号试；读不到且开着「自动换号」时，
 * 依次换其它账号重试。所以同一个目标可以被「恰好是它好友的那个号」读到，
 * 而用户不需要手动配对——配错了也能自动兜住。
 */
public class Checker {

    private static final int MAX_LOGS = 40;

    private static final Object LOCK = new Object();
    private static long lastDoneAt = 0L;
    private static String lastResult = null;

    /** 上一轮每个对象的结果，供界面显示「哪个号读到的」 */
    private static String lastReport = "[]";

    public static String lastReport() {
        return lastReport;
    }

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

        if (targets.length() == 0) {
            return fail(s, res, "还没有添加监控对象");
        }
        if (Accounts.countUsable(s) == 0) {
            return fail(s, res, "还没有可用账号，先添加一个 Cookie");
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

            JSONObject one = checkOne(ctx, s, t);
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
        lastReport = detail.toString();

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
    private static JSONObject checkOne(Context ctx, Store s, JSONObject t) {
        String qq = t.optString("qq", "");
        String who = t.optString("nickname", "");
        if (who.length() == 0) who = qq;
        JSONObject res = new JSONObject();

        List<JSONObject> candidates = Accounts.candidates(s, t, s.autoFallback());
        if (candidates.isEmpty()) {
            String msg = "没有可用账号";
            markFail(s, t, msg);
            addLog(s, who + "：" + msg, false);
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

        List<String> tried = new ArrayList<String>();
        String lastErr = "";

        for (JSONObject acc : candidates) {
            String accId = acc.optString("id", "");
            String accLabel = acc.optString("label", acc.optString("uin", "账号"));
            try {
                JSONObject data = Api.fetch(qq, acc.optString("cookie", ""), s.insecure());
                JSONArray fresh = data.optJSONArray("posts");
                String nickname = data.optString("nickname", "");
                String strategy = data.optString("strategy", "");

                if (nickname.length() > 0) t.put("nickname", nickname);
                if (nickname.length() == 0) nickname = who;
                if (fresh == null) fresh = new JSONArray();

                Accounts.setResult(s, accId, true, "");
                t.put("strategy", strategy);

                boolean baseline = !t.optBoolean("baseline_done", false);
                // 老版本只拉过 30 条，升级后补一次历史；新对象在建基线时本来就补
                boolean needBackfill = baseline || !t.optBoolean("backfill_v2", false);
                List<JSONObject> incoming = new ArrayList<JSONObject>();
                for (int i = 0; i < fresh.length(); i++) {
                    JSONObject p = fresh.optJSONObject(i);
                    if (p != null) incoming.add(p);
                }
                // 第一页之后进来的都是补的历史，不能当成本轮新增去发通知
                int firstPageCount = incoming.size();

                // 首次建立基线时多翻两页，别让新对象只有最近 30 条。
                // 后续增量检查只拉第一页，够覆盖新增。
                if (needBackfill) {
                    boolean backfillOk = true;
                    String mode = strategy.endsWith("self") ? "self" : "target";
                    for (int page = 1; page <= 2; page++) {
                        try {
                            JSONObject more = Api.fetch(qq, acc.optString("cookie", ""),
                                    s.insecure(), mode, page * 30);
                            JSONArray arr = more.optJSONArray("posts");
                            if (arr == null || arr.length() == 0) break;
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject p = arr.optJSONObject(i);
                                if (p != null) incoming.add(p);
                            }
                            if (arr.length() < 30) break;
                        } catch (Exception e) {
                            backfillOk = false;
                            break;
                        }
                    }
                    if (backfillOk) t.put("backfill_v2", true);
                }

                Map<String, JSONObject> old = new HashMap<String, JSONObject>();
                JSONArray cached = Targets.posts(s, qq);
                for (int i = 0; i < cached.length(); i++) {
                    JSONObject p = cached.optJSONObject(i);
                    if (p != null) old.put(p.optString("id"), p);
                }

                List<JSONObject> merged = new ArrayList<JSONObject>();
                List<JSONObject> newly = new ArrayList<JSONObject>();
                Set<String> seen = new HashSet<String>();

                for (int idx = 0; idx < incoming.size(); idx++) {
                    JSONObject p = incoming.get(idx);
                    String id = p.optString("id");
                    // 翻页补历史时接口万一忽略 pos，会把同一页返回两次；按 id 去重
                    if (id.length() == 0 || !seen.add(id)) continue;
                    boolean fromBackfill = idx >= firstPageCount;
                    JSONObject prev = old.get(id);
                    if (prev == null) {
                        p.put("is_new", !baseline && !fromBackfill);
                        p.put("first_seen_at", Times.nowIso());
                        if (!fromBackfill) newly.add(p);
                    } else {
                        p.put("is_new", prev.optBoolean("is_new", false));
                        p.put("first_seen_at",
                                prev.optString("first_seen_at", Times.nowIso()));
                        // 已经拉过全量评论的，别被列表接口的部分评论覆盖回去
                        if (prev.optBoolean("comments_full", false)
                                && prev.optJSONArray("comments") != null
                                && (p.optJSONArray("comments") == null
                                || prev.optJSONArray("comments").length()
                                >= p.optJSONArray("comments").length())) {
                            p.put("comments", prev.optJSONArray("comments"));
                            p.put("comments_full", true);
                            p.put("comment_count", Math.max(
                                    p.optInt("comment_count", 0),
                                    prev.optInt("comment_count", 0)));
                        }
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
                for (int i = 0; i < merged.size() && i < Targets.MAX_POSTS; i++) {
                    out.put(merged.get(i));
                }
                Targets.setPosts(s, qq, out);

                t.put("baseline_done", true);
                t.put("last_check", Times.nowIso());
                t.put("last_check_at", System.currentTimeMillis());
                t.put("last_ok", 1);
                t.put("last_error", "");
                t.put("last_account_id", accId);
                t.put("last_account_label", accLabel);

                if (baseline) {
                    addLog(s, who + "：首次读取完成，共 " + out.length() + " 条（作为基线）", true);
                } else {
                    addLog(s, who + "：检查完成，共 " + fresh.length() + " 条，新增 "
                            + newly.size() + " 条 · 账号 " + accLabel, true);
                    if (newly.size() > 0 && s.notifyOn()) {
                        if (!Notifier.isAllowed(ctx)) {
                            addLog(s, "有新动态，但系统没允许通知，去「提醒」里开启", false);
                        } else {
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
                res.put("count", baseline ? out.length() : fresh.length());
                res.put("baseline", baseline);
                res.put("account_id", accId);
                res.put("account_label", accLabel);
                res.put("strategy", strategy);
                if (tried.size() > 0) res.put("tried", new JSONArray(tried));
                return res;

            } catch (Exception e) {
                lastErr = (e instanceof Api.ApiException)
                        ? e.getMessage()
                        : ("未预期的错误：" + e.getMessage());
                tried.add(accLabel + "：" + lastErr);
                Accounts.setResult(s, accId, false, lastErr);
                // 权限类错误换号有意义；网络/证书错误换号没用，但也不至于更糟，
                // 交给候选列表长度自然收敛
            }
        }

        markFail(s, t, lastErr);
        addLog(s, who + "：" + (lastErr.length() > 0 ? lastErr : "读不到"), false);

        try {
            res.put("ok", false);
            res.put("qq", qq);
            res.put("nickname", who);
            res.put("error", lastErr);
            res.put("new", 0);
            res.put("count", 0);
            if (tried.size() > 0) res.put("tried", new JSONArray(tried));
        } catch (Exception ignored) {
        }
        return res;
    }

    private static void markFail(Store s, JSONObject t, String msg) {
        try {
            t.put("last_check", Times.nowIso());
            t.put("last_check_at", System.currentTimeMillis());
            t.put("last_ok", 0);
            t.put("last_error", msg == null ? "" : msg);
        } catch (Exception ignored) {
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
