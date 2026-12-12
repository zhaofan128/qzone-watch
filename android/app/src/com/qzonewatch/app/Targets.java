package com.qzonewatch.app;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 多个监控对象。
 *
 * 元信息（昵称、上次检查、基线状态、绑定账号）统一存在 targets 这个 JSON 数组里；
 * 每个对象的动态单独存一个 key（posts_<qq>），互不覆盖，删掉一个也不影响别人。
 *
 * v2 新增 account_id：这个对象用哪个账号去读。空字符串表示「自动」——
 * 依次试账号池里的账号，用第一个能读到说说的。这就是「多账号看多对象」的落点。
 */
public class Targets {

    /** 单个对象最多留多少条，防止几个对象把 SharedPreferences 撑爆 */
    public static final int MAX_POSTS = 120;

    /** 读列表。老版本只有单对象，这里顺手迁移过来，升级不丢数据。 */
    public static JSONArray load(Store s) {
        JSONArray arr = null;
        try {
            String raw = s.str("targets", "");
            if (raw != null && raw.length() > 1) arr = new JSONArray(raw);
        } catch (Exception ignored) {
        }
        if (arr == null) arr = new JSONArray();

        if (arr.length() == 0) {
            String old = s.str("target_qq", "");
            if (old != null && old.length() > 0) {
                try {
                    JSONObject t = new JSONObject();
                    t.put("qq", old);
                    t.put("nickname", s.str("nickname", ""));
                    t.put("account_id", "");
                    t.put("enabled", true);
                    t.put("note", "");
                    t.put("baseline_done", s.flag("baseline_done", false));
                    t.put("last_check", s.str("last_check", ""));
                    t.put("last_check_at", s.lastCheckAt());
                    t.put("last_error", s.str("last_error", ""));
                    t.put("last_ok", s.lastOk());
                    arr.put(t);

                    // 老的动态挪到这个对象名下
                    String oldPosts = s.postsJson();
                    if (oldPosts != null && oldPosts.length() > 2) {
                        s.put("posts_" + old, oldPosts);
                    }
                    s.setPostsJson("[]");
                    s.put("targets", arr.toString());
                } catch (Exception ignored) {
                }
            }
        }

        // 补齐新字段，老数据也能直接用
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;
            try {
                if (!t.has("account_id")) t.put("account_id", "");
                if (!t.has("note")) t.put("note", "");
                if (!t.has("strategy")) t.put("strategy", "");
                if (!t.has("probe")) t.put("probe", JSONObject.NULL);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    public static void save(Store s, JSONArray arr) {
        s.put("targets", arr == null ? "[]" : arr.toString());
    }

    public static JSONObject find(JSONArray arr, String qq) {
        if (arr == null || qq == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t != null && qq.equals(t.optString("qq"))) return t;
        }
        return null;
    }

    /** 添加对象。参数有问题时抛 IllegalArgumentException。 */
    public static JSONObject add(Store s, String qq, String accountId, String note) {
        qq = qq == null ? "" : qq.trim();
        if (!qq.matches("\\d{5,12}")) {
            throw new IllegalArgumentException("QQ 号只能是 5-12 位数字");
        }
        JSONArray arr = load(s);
        if (find(arr, qq) != null) {
            throw new IllegalArgumentException("这个 QQ 已经在列表里了");
        }
        if (accountId != null && accountId.length() > 0) {
            if (Accounts.find(Accounts.load(s), accountId) == null) {
                throw new IllegalArgumentException("指定的账号不存在");
            }
        }
        try {
            JSONObject t = new JSONObject();
            t.put("qq", qq);
            t.put("nickname", "");
            t.put("account_id", accountId == null ? "" : accountId);
            t.put("enabled", true);
            t.put("note", note == null ? "" : note.trim());
            t.put("baseline_done", false);
            t.put("last_check", "");
            t.put("last_check_at", 0);
            t.put("last_error", "");
            t.put("last_ok", -1);
            t.put("strategy", "");
            t.put("probe", JSONObject.NULL);
            arr.put(t);
            save(s, arr);
            return t;
        } catch (Exception e) {
            throw new IllegalArgumentException("保存失败：" + e.getMessage());
        }
    }

    public static void update(Store s, String qq, JSONObject patch) {
        JSONArray arr = load(s);
        JSONObject t = find(arr, qq);
        if (t == null) throw new IllegalArgumentException("监控对象不存在");
        try {
            if (patch.has("nickname")) t.put("nickname", patch.optString("nickname", ""));
            if (patch.has("note")) t.put("note", patch.optString("note", ""));
            if (patch.has("account_id")) t.put("account_id", patch.optString("account_id", ""));
            if (patch.has("enabled")) t.put("enabled", patch.optBoolean("enabled", true));
            if (patch.has("probe")) t.put("probe", patch.opt("probe"));
            save(s, arr);
        } catch (Exception e) {
            throw new IllegalArgumentException("更新失败：" + e.getMessage());
        }
    }

    public static void remove(Store s, String qq) {
        JSONArray arr = load(s);
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;
            if (qq.equals(t.optString("qq"))) continue;
            out.put(t);
        }
        save(s, out);
        s.remove("posts_" + qq);
    }

    public static JSONArray posts(Store s, String qq) {
        try {
            return new JSONArray(s.str("posts_" + qq, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public static void setPosts(Store s, String qq, JSONArray arr) {
        s.put("posts_" + qq, arr == null ? "[]" : arr.toString());
    }

    public static int countNew(Store s, String qq) {
        JSONArray arr = posts(s, qq);
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null && p.optBoolean("is_new", false)) n++;
        }
        return n;
    }

    /** 把拉到的全量评论写回缓存，下次打开直接就有。 */
    public static boolean setComments(Store s, String qq, String tid,
                                      JSONArray comments, int total, boolean full) {
        JSONArray arr = posts(s, qq);
        boolean hit = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p == null) continue;
            if (!tid.equals(p.optString("id"))) continue;
            try {
                p.put("comments", comments == null ? new JSONArray() : comments);
                p.put("comments_full", full);
                p.put("comment_count",
                        Math.max(Math.max(total, comments == null ? 0 : comments.length()),
                                p.optInt("comment_count", 0)));
                hit = true;
            } catch (Exception ignored) {
            }
            break;
        }
        if (hit) setPosts(s, qq, arr);
        return hit;
    }

    /** 第一个对象的 QQ，给「只有一个对象」的场景兜底用 */
    public static String firstQq(Store s) {
        JSONArray arr = load(s);
        if (arr.length() == 0) return "";
        JSONObject t = arr.optJSONObject(0);
        return t == null ? "" : t.optString("qq", "");
    }

    /** 这条说说属于哪个对象。评论接口没带 qq 时用它反查。 */
    public static String findOwner(Store s, String tid) {
        JSONArray arr = load(s);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;
            String qq = t.optString("qq", "");
            if (qq.length() == 0) continue;
            JSONArray posts = posts(s, qq);
            for (int j = 0; j < posts.length(); j++) {
                JSONObject p = posts.optJSONObject(j);
                if (p != null && tid.equals(p.optString("id"))) return qq;
            }
        }
        return "";
    }
}
