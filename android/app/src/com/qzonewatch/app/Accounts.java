package com.qzonewatch.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 多个 QQ 账号。
 *
 * 为什么要多账号：QQ 空间的「仅好友可见」是按 (登录账号, 目标) 这一对判定的。
 * 一个账号读不到的目标，换一个恰好是对方好友的账号就能读到。
 * 所以这里维护一个账号池，每个监控对象可以指定用哪个账号，也可以留空让程序自动挑。
 *
 * 存储：accounts 是一个 JSON 数组，整存整取（量很小，不值得拆 key）。
 */
public class Accounts {

    static final String KEY = "accounts";

    /** 账号上限，防止 SharedPreferences 被撑爆 */
    static final int MAX_ACCOUNTS = 12;

    /**
     * 迁移重入标记。
     * migrateLegacy 读旧 Cookie 走 Store.cookie()，后者绝不能再回到 Accounts.load()——
     * Store.cookie() 已改为直读原始 JSON；这里是第二道保险，防未来改动绕回去。
     */
    private static final ThreadLocal<Boolean> MIGRATING = new ThreadLocal<Boolean>();

    public static JSONArray load(Store s) {
        try {
            String raw = s.str(KEY, "");
            if (raw != null && raw.length() > 1) {
                JSONArray arr = new JSONArray(raw);
                if (arr.length() > 0) return arr;
            }
        } catch (Exception ignored) {
        }
        if (Boolean.TRUE.equals(MIGRATING.get())) return new JSONArray();
        MIGRATING.set(Boolean.TRUE);
        try {
            return migrateLegacy(s);
        } finally {
            MIGRATING.set(Boolean.FALSE);
        }
    }

    /** 老版本只有一条全局 Cookie，升级时自动变成第一个账号，不丢登录态。 */
    private static JSONArray migrateLegacy(Store s) {
        JSONArray arr = new JSONArray();
        try {
            String cookie = s.cookie();
            if (cookie == null || cookie.length() == 0) return arr;

            JSONObject a = new JSONObject();
            String uin = Api.selfUin(cookie);
            a.put("id", newId());
            a.put("label", uin.length() > 0 ? "账号 " + uin : "账号 1");
            a.put("cookie", cookie);
            a.put("uin", uin);
            a.put("enabled", true);
            a.put("note", "");
            a.put("created_at", Times.nowIso());
            a.put("last_ok", JSONObject.NULL);
            a.put("last_error", "");
            a.put("last_used_at", "");
            arr.put(a);
            save(s, arr);
        } catch (Exception ignored) {
        }
        return arr;
    }

    static String newId() {
        return "a" + Long.toHexString(System.currentTimeMillis())
                + Integer.toHexString((int) (Math.random() * 0xFFFF));
    }

    public static void save(Store s, JSONArray arr) {
        s.put(KEY, arr == null ? "[]" : arr.toString());
    }

    public static JSONObject find(JSONArray arr, String id) {
        if (arr == null || id == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a != null && id.equals(a.optString("id"))) return a;
        }
        return null;
    }

    public static JSONObject byUin(JSONArray arr, String uin) {
        if (arr == null || uin == null || uin.length() == 0) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a != null && uin.equals(a.optString("uin"))) return a;
        }
        return null;
    }

    /** 添加账号。返回新账号；参数有问题时抛 IllegalArgumentException。 */
    public static JSONObject add(Store s, String cookie, String label, String note) {
        cookie = cookie == null ? "" : cookie.trim();
        if (cookie.length() == 0) throw new IllegalArgumentException("Cookie 不能为空");
        if (!Api.hasLoginCookie(cookie)) {
            throw new IllegalArgumentException("这串 Cookie 里没有 skey / p_skey，复制得不完整");
        }

        JSONArray arr = load(s);
        if (arr.length() >= MAX_ACCOUNTS) {
            throw new IllegalArgumentException("最多 " + MAX_ACCOUNTS + " 个账号，先删掉不用的");
        }

        String uin = Api.selfUin(cookie);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a == null) continue;
            if (cookie.equals(a.optString("cookie"))) {
                throw new IllegalArgumentException("这个账号已经在列表里了");
            }
            if (uin.length() > 0 && uin.equals(a.optString("uin"))) {
                throw new IllegalArgumentException("QQ " + uin + " 已经在列表里了，改原来那条即可");
            }
        }

        JSONObject a = new JSONObject();
        try {
            a.put("id", newId());
            a.put("label", label != null && label.trim().length() > 0
                    ? label.trim()
                    : ("账号 " + (uin.length() > 0 ? uin : String.valueOf(arr.length() + 1))));
            a.put("cookie", cookie);
            a.put("uin", uin);
            a.put("enabled", true);
            a.put("note", note == null ? "" : note.trim());
            a.put("created_at", Times.nowIso());
            a.put("last_ok", JSONObject.NULL);
            a.put("last_error", "");
            a.put("last_used_at", "");
            arr.put(a);
            save(s, arr);
        } catch (Exception e) {
            throw new IllegalArgumentException("保存账号失败：" + e.getMessage());
        }
        return a;
    }

    public static void update(Store s, String id, JSONObject patch) {
        JSONArray arr = load(s);
        JSONObject a = find(arr, id);
        if (a == null) throw new IllegalArgumentException("账号不存在");
        try {
            if (patch.has("label") && patch.optString("label").trim().length() > 0) {
                a.put("label", patch.optString("label").trim());
            }
            if (patch.has("note")) a.put("note", patch.optString("note", "").trim());
            if (patch.has("enabled")) a.put("enabled", patch.optBoolean("enabled", true));
            if (patch.has("cookie")) {
                String ck = patch.optString("cookie", "").trim();
                if (ck.length() > 0) {
                    if (!Api.hasLoginCookie(ck)) {
                        throw new IllegalArgumentException("这串 Cookie 里没有 skey / p_skey");
                    }
                    a.put("cookie", ck);
                    String uin = Api.selfUin(ck);
                    if (uin.length() > 0) a.put("uin", uin);
                    a.put("last_ok", JSONObject.NULL);
                    a.put("last_error", "");
                }
            }
            save(s, arr);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("更新失败：" + e.getMessage());
        }
    }

    public static void remove(Store s, String id) {
        JSONArray arr = load(s);
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a == null) continue;
            if (id.equals(a.optString("id"))) continue;
            out.put(a);
        }
        save(s, out);

        // 绑在这个账号上的对象改成「自动」，不然会一直读不到
        JSONArray targets = Targets.load(s);
        boolean changed = false;
        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t != null && id.equals(t.optString("account_id"))) {
                try {
                    t.put("account_id", "");
                    changed = true;
                } catch (Exception ignored) {
                }
            }
        }
        if (changed) Targets.save(s, targets);
    }

    public static void setResult(Store s, String id, boolean ok, String error) {
        JSONArray arr = load(s);
        JSONObject a = find(arr, id);
        if (a == null) return;
        try {
            a.put("last_ok", ok);
            a.put("last_error", ok ? "" : (error == null ? "未知错误" : error));
            a.put("last_used_at", Times.nowIso());
            save(s, arr);
        } catch (Exception ignored) {
        }
    }

    /**
     * 给一个监控对象排出「按顺序尝试」的账号列表。
     *
     * 指定了 account_id 就用它打头；开启自动换号时把其余账号也排上。
     * 这就是「一个账号读不到，换另一个号试试」的落点。
     */
    public static List<JSONObject> candidates(Store s, JSONObject target, boolean autoFallback) {
        List<JSONObject> usable = new ArrayList<JSONObject>();
        JSONArray arr = load(s);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a == null) continue;
            if (!a.optBoolean("enabled", true)) continue;
            if (a.optString("cookie", "").length() == 0) continue;
            usable.add(a);
        }
        if (usable.isEmpty()) return usable;

        String want = target == null ? "" : target.optString("account_id", "");
        if (want.length() == 0) {
            return autoFallback ? usable : new ArrayList<JSONObject>(usable.subList(0, 1));
        }

        JSONObject chosen = null;
        List<JSONObject> rest = new ArrayList<JSONObject>();
        for (JSONObject a : usable) {
            if (want.equals(a.optString("id"))) chosen = a;
            else rest.add(a);
        }
        if (chosen == null) {
            return autoFallback ? usable : new ArrayList<JSONObject>(usable.subList(0, 1));
        }
        List<JSONObject> out = new ArrayList<JSONObject>();
        out.add(chosen);
        if (autoFallback) out.addAll(rest);
        return out;
    }

    public static int countUsable(Store s) {
        JSONArray arr = load(s);
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a != null && a.optBoolean("enabled", true)
                    && a.optString("cookie", "").length() > 0) n++;
        }
        return n;
    }
}
