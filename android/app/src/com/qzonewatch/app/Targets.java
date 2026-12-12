package com.qzonewatch.app;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 多个监控对象。
 *
 * 元信息（昵称、上次检查、基线状态）统一存在 targets 这个 JSON 数组里；
 * 每个对象的动态单独存一个 key（posts_<qq>），互不覆盖，删掉一个也不影响别人。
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
                    t.put("enabled", true);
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

    public static JSONObject add(Store s, String qq) {
        JSONArray arr = load(s);
        JSONObject t = find(arr, qq);
        if (t != null) return t;
        try {
            t = new JSONObject();
            t.put("qq", qq);
            t.put("nickname", "");
            t.put("enabled", true);
            t.put("baseline_done", false);
            t.put("last_check", "");
            t.put("last_check_at", 0);
            t.put("last_error", "");
            t.put("last_ok", -1);
            arr.put(t);
            save(s, arr);
        } catch (Exception ignored) {
        }
        return t;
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

    /** 第一个对象的 QQ，给「只有一个对象」的场景兜底用 */
    public static String firstQq(Store s) {
        JSONArray arr = load(s);
        if (arr.length() == 0) return "";
        JSONObject t = arr.optJSONObject(0);
        return t == null ? "" : t.optString("qq", "");
    }
}
