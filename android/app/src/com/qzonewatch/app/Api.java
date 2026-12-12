package com.qzonewatch.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * QQ 空间接口层：说说列表 + 评论详情。
 *
 * 只读取当前 Cookie 有权看到的内容。这里做的是「穷举网页端实际存在的读取入口」：
 * 同一个数据有好几种调用方式，某一种被拒不代表全部被拒，所以逐个试，
 * 谁成功了就记下策略名，失败时把每一步的真实结果带回去给界面显示。
 */
public class Api {

    static final String UA =
            "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    /** 说说列表的多个入口 */
    static final String[] MSGLIST_HOSTS = {
            "https://user.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
            "https://h5.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
            "https://taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6"
    };

    /** 评论详情的多个入口 */
    static final String[] MSGDETAIL_HOSTS = {
            "https://user.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msgdetail_v6",
            "https://h5.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msgdetail_v6"
    };

    /** 其它模块，用于权限探测 */
    static final String PHOTO_HOST =
            "https://user.qzone.qq.com/proxy/domain/photo.qzone.qq.com/fcgi-bin/fcg_list_album_v3";
    static final String BOARD_HOST =
            "https://user.qzone.qq.com/proxy/domain/m.qzone.qq.com/cgi-bin/new/get_msgb";
    static final String PROFILE_HOST =
            "https://user.qzone.qq.com/proxy/domain/base.qzone.qq.com/cgi-bin/user/cgi_userinfo_get_all";

    private static final Pattern AT_RE =
            Pattern.compile("@\\{uin:(\\d+),nick:([^,}]+)[^}]*\\}");
    private static final Pattern EM_RE =
            Pattern.compile("\\[em\\][^\\[]*?\\[/em\\]");

    /** 访问被拒时接口会回的 code */
    static boolean isDenyCode(int code) {
        return code == -3000 || code == -10000 || code == -4001 || code == 10000
                || code == -400 || code == -1;
    }

    /** 探测用：响应 code 正常就算这个模块能打开，内容为空不算没权限。 */
    static boolean apiOk(JSONObject root) {
        if (root == null) return false;
        if (!root.has("code") && !root.has("ret") && !root.has("data")) return false;
        int code = root.optInt("code", root.optInt("ret", 0));
        if (isDenyCode(code)) return false;
        return code == 0 || code == 200;
    }

    static String probeNote(JSONObject root) {
        int code = root == null ? -1 : root.optInt("code", root.optInt("ret", 0));
        if (root != null && (code == 0 || code == 200)) return "返回为空";
        return "code " + code;
    }

    public static class ApiException extends Exception {
        public ApiException(String msg) { super(msg); }
    }

    // ==================================================================
    // Cookie
    // ==================================================================
    public static String findSkey(String cookie) {
        if (cookie == null) return "";
        String pskey = "";
        String skey = "";
        for (String part : cookie.split(";")) {
            String p = part.trim();
            int i = p.indexOf('=');
            if (i <= 0) continue;
            String k = p.substring(0, i).trim();
            String v = p.substring(i + 1).trim();
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() > 1) {
                v = v.substring(1, v.length() - 1);
            }
            if (v.length() == 0) continue;
            if ("p_skey".equals(k)) pskey = v;
            else if ("skey".equals(k)) skey = v;
        }
        return pskey.length() > 0 ? pskey : skey;
    }

    public static boolean hasLoginCookie(String cookie) {
        return findSkey(cookie).length() > 0;
    }

    /**
     * 登录账号自己的 QQ 号。
     *
     * 空间 Cookie 里存的是 uin=o0123456789：o 是前缀，数字段还补了零。
     * 真实 QQ 号要去掉前缀和前导零，否则拼进接口参数就是错的。
     */
    public static String selfUin(String cookie) {
        if (cookie == null) return "";
        for (String part : cookie.split(";")) {
            String p = part.trim();
            int i = p.indexOf('=');
            if (i <= 0) continue;
            String k = p.substring(0, i).trim();
            if (!"uin".equals(k) && !"p_uin".equals(k) && !"ptui_loginuin".equals(k)) continue;
            String v = p.substring(i + 1).trim().replace("\"", "");
            if (v.startsWith("o") || v.startsWith("O")) v = v.substring(1);
            int z = 0;
            while (z < v.length() - 1 && v.charAt(z) == '0') z++;
            v = v.substring(z);
            if (v.matches("\\d{5,12}")) return v;
        }
        return "";
    }

    /** hash33：QQ 空间用它把 skey 换算成 g_tk。 */
    public static int hash33(String s) {
        int h = 5381;
        for (int i = 0; i < s.length(); i++) {
            h += (h << 5) + s.charAt(i);
        }
        return h & 0x7FFFFFFF;
    }

    // ==================================================================
    // HTTP
    // ==================================================================
    private static javax.net.ssl.SSLSocketFactory trustAllFactory() throws Exception {
        javax.net.ssl.TrustManager[] tm = new javax.net.ssl.TrustManager[]{
                new javax.net.ssl.X509TrustManager() {
                    public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {
                    }

                    public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {
                    }

                    public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                        return new java.security.cert.X509Certificate[0];
                    }
                }
        };
        javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(null, tm, new java.security.SecureRandom());
        return ctx.getSocketFactory();
    }

    private static String get(String urlStr, String cookie, String referer, boolean insecure)
            throws Exception {
        return request(urlStr, null, cookie, referer, insecure);
    }

    private static String post(String urlStr, String form, String cookie, String referer,
                              boolean insecure) throws Exception {
        return request(urlStr, form, cookie, referer, insecure);
    }

    private static String request(String urlStr, String form, String cookie, String referer,
                                  boolean insecure) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(form == null ? "GET" : "POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Referer", referer);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            conn.setRequestProperty("Cookie", cookie);
            conn.setInstanceFollowRedirects(true);
            if (form != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type",
                        "application/x-www-form-urlencoded; charset=UTF-8");
            }

            if (insecure && conn instanceof javax.net.ssl.HttpsURLConnection) {
                javax.net.ssl.HttpsURLConnection https = (javax.net.ssl.HttpsURLConnection) conn;
                https.setSSLSocketFactory(trustAllFactory());
                https.setHostnameVerifier(new javax.net.ssl.HostnameVerifier() {
                    public boolean verify(String host, javax.net.ssl.SSLSession session) {
                        return true;
                    }
                });
            }

            if (form != null) {
                conn.getOutputStream().write(form.getBytes("UTF-8"));
            }

            int code = conn.getResponseCode();
            if (code != 200) {
                throw new ApiException("接口返回 HTTP " + code + "，可能被风控限制了，稍后再试");
            }
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            reader.close();
            return sb.toString();
        } catch (javax.net.ssl.SSLException e) {
            if (insecure) {
                throw new ApiException("网络连接被中断了，换个网络再试试。");
            }
            throw new ApiException(
                    "证书校验没通过，通常是代理或 VPN 干扰。可以在下方「提醒」里打开「兼容模式」再试一次。");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject unwrap(String text) throws Exception {
        if (text == null || text.trim().length() == 0) {
            throw new ApiException("接口返回为空，稍后再试");
        }
        String t = text.trim();
        if (t.startsWith("{")) return new JSONObject(t);
        int i = t.indexOf('(');
        int j = t.lastIndexOf(')');
        if (i >= 0 && j > i) return new JSONObject(t.substring(i + 1, j));
        int a = t.indexOf('{');
        int b = t.lastIndexOf('}');
        if (a >= 0 && b > a) return new JSONObject(t.substring(a, b + 1));
        throw new ApiException("返回内容无法解析，接口可能已变更");
    }

    // ==================================================================
    // 文本清洗
    // ==================================================================
    /** 空间那套标记转纯文本：@{uin:1,nick:张三} → @张三，[em]e100[/em] → 去掉。 */
    static String clean(String s) {
        if (s == null) return "";
        String t = EM_RE.matcher(s).replaceAll("");
        Matcher m = AT_RE.matcher(t);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String nick = m.group(2);
            if (nick == null) nick = "";
            m.appendReplacement(sb, Matcher.quoteReplacement("@" + nick));
        }
        m.appendTail(sb);
        t = sb.toString();
        t = t.replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<")
             .replace("&gt;", ">").replace("&#39;", "'").replace("&apos;", "'")
             .replace("&nbsp;", " ").replace("&#160;", " ");
        t = t.replaceAll("(?i)<br\\s*/?>", "\n");
        return t.trim();
    }

    static String picUrl(String u) {
        if (u == null || u.length() == 0) return "";
        if (u.startsWith("//")) return "https:" + u;
        if (u.startsWith("http://")) return "https://" + u.substring(7);
        return u;
    }

    /** 从原始内容里取第一个 @ 提及的昵称（空间的原生提及是 @{uin:..,nick:..}）。 */
    static String mentionName(String raw) {
        if (raw == null || raw.length() == 0) return "";
        Matcher m = AT_RE.matcher(raw);
        if (!m.find()) return "";
        String n = m.group(2);
        return n == null ? "" : n.trim();
    }

    // ==================================================================
    // 说说列表
    // ==================================================================
    /**
     * 拉取说说列表。
     *
     * @param uinMode "target" = uin 填目标（网页版标准调用）；
     *                "self"   = uin 填自己 + hostuin 填目标（部分接口版本认这个）
     * @param pos     从第几条开始，用于首次建立基线时往回多翻几页
     * @return {posts: JSONArray, nickname: String, strategy: String, code: int}
     */
    public static JSONObject fetch(String qq, String cookie, boolean insecure, String uinMode)
            throws Exception {
        return fetch(qq, cookie, insecure, uinMode, 0);
    }

    public static JSONObject fetch(String qq, String cookie, boolean insecure, String uinMode, int pos)
            throws Exception {
        String skey = findSkey(cookie);
        if (skey.length() == 0) {
            throw new ApiException("登录状态里找不到 skey，请重新登录");
        }
        int gtk = hash33(skey);
        String self = selfUin(cookie);
        ApiException last = null;

        for (String base : MSGLIST_HOSTS) {
            try {
                StringBuilder url = new StringBuilder(base);
                url.append("?uin=").append(URLEncoder.encode(
                        "self".equals(uinMode) && self.length() > 0 ? self : qq, "UTF-8"));
                if ("self".equals(uinMode)) {
                    url.append("&hostuin=").append(URLEncoder.encode(qq, "UTF-8"));
                }
                url.append("&ftype=0&sort=0&pos=").append(Math.max(0, pos))
                   .append("&num=30&replynum=50")
                   .append("&g_tk=").append(gtk)
                   .append("&callback=_preloadCallback&code_version=1&format=jsonp")
                   .append("&need_private_comment=1");

                String body = get(url.toString(), cookie,
                        "https://user.qzone.qq.com/" + qq, insecure);
                JSONObject root = unwrap(body);

                int code = root.optInt("code", root.optInt("ret", 0));
                String msg = root.optString("message", root.optString("msg", ""));
                JSONArray list = root.optJSONArray("msglist");
                if (list == null) list = root.optJSONArray("data");

                if (code != 0 && code != 200 && (list == null || list.length() == 0)) {
                    if (isDenyCode(code)) {
                        throw new ApiException(
                                "没有访问权限：对方把说说设成了「仅好友可见」或更严，当前账号读不到。"
                                        + "给这个对象换一个是他好友的账号再试。");
                    }
                    last = new ApiException("接口返回错误："
                            + (msg.length() > 0 ? msg : String.valueOf(code)));
                    continue;
                }
                if (list == null) {
                    last = new ApiException("没有解析到说说列表，接口可能已变更");
                    continue;
                }

                // 昵称必须从说说的作者信息里取。
                // 接口顶层的 nickname 在部分账号组合下是「登录账号」的昵称，
                // 直接拿来当目标昵称会变成「用 A 的号看 B，B 显示成 A 的名字」。
                String nickname = "";
                JSONArray posts = new JSONArray();
                for (int i = 0; i < list.length(); i++) {
                    JSONObject item = list.optJSONObject(i);
                    if (item == null) continue;
                    if (nickname.length() == 0) {
                        String author = item.optString("uin", "").trim();
                        String nm = item.optString("name", "").trim();
                        if (nm.length() > 0 && (author.length() == 0 || author.equals(qq))) {
                            nickname = nm;
                        }
                    }
                    JSONObject p = normalize(item, qq);
                    if (p != null) posts.put(p);
                }
                if (nickname.length() == 0) {
                    nickname = root.optString("hostname", "").trim();
                }
                JSONObject out = new JSONObject();
                out.put("posts", posts);
                out.put("nickname", nickname);
                out.put("code", code);
                out.put("strategy", "msglist_v6/uin=" + uinMode);
                return out;

            } catch (ApiException e) {
                String m = e.getMessage();
                if (m != null && (m.contains("没有访问权限") || m.contains("登录态失效")
                        || m.contains("证书") || m.contains("被中断"))) {
                    throw e;
                }
                last = e;
            } catch (Exception e) {
                last = new ApiException("网络请求失败：" + e.getMessage());
            }
        }
        throw (last != null ? last : new ApiException("抓取失败，原因未知"));
    }

    /** 默认策略：先按标准调用，被拒再换 uin=self。 */
    public static JSONObject fetch(String qq, String cookie, boolean insecure) throws Exception {
        return fetch(qq, cookie, insecure, 0);
    }

    /** 从 pos 开始拉一页，鉴权策略与首页保持一致。 */
    public static JSONObject fetch(String qq, String cookie, boolean insecure, int pos)
            throws Exception {
        try {
            return fetch(qq, cookie, insecure, "target", pos);
        } catch (ApiException e) {
            String m = e.getMessage();
            if (m != null && m.contains("没有访问权限")) {
                // 换个调用形态再试一次，有些账号组合只认这一种
                return fetch(qq, cookie, insecure, "self", pos);
            }
            throw e;
        }
    }

    // ==================================================================
    // 评论
    // ==================================================================
    /**
     * 拉一条说说的完整评论。
     *
     * 关键参数：uin 必须是「登录账号自己」，hostuin 才是被看的那个 QQ。
     * 两个都填目标 QQ 时接口只回 code=0、commentlist 为空——这是评论一直拉不到的根因。
     *
     * @return {comments: JSONArray(拍平), tree: JSONArray(带 replies), total, has_more, pos}
     */
    public static JSONObject fetchComments(String qq, String tid, String cookie,
                                           boolean insecure, int pos, int num)
            throws Exception {
        String skey = findSkey(cookie);
        if (skey.length() == 0) {
            throw new ApiException("登录状态里找不到 skey，请重新登录");
        }
        int gtk = hash33(skey);
        String self = selfUin(cookie);
        if (self.length() == 0) self = qq;

        String referer = "https://user.qzone.qq.com/" + qq + "/mood/" + tid;
        String lastErr = "";

        for (String base : MSGDETAIL_HOSTS) {
            // 1) POST 表单：参数最全，能带出私密评论
            try {
                String form = "tid=" + URLEncoder.encode(tid, "UTF-8")
                        + "&uin=" + URLEncoder.encode(self, "UTF-8")
                        + "&hostuin=" + URLEncoder.encode(qq, "UTF-8")
                        + "&t1_source=1&not_trunc_con=1&code_version=1"
                        + "&format=json&need_private_comment=1"
                        + "&pos=" + pos + "&num=" + num
                        + "&qzreferrer=" + URLEncoder.encode(
                                "https://user.qzone.qq.com/" + self, "UTF-8")
                        + "&g_tk=" + gtk;
                JSONObject root = unwrap(post(base + "?g_tk=" + gtk, form, cookie, referer, insecure));
                JSONObject res = extractComments(root, pos);
                if (res != null) return res;
                lastErr = root.optString("message", root.optString("msg", "接口没给出评论正文"));
            } catch (ApiException e) {
                lastErr = e.getMessage();
            } catch (Exception e) {
                lastErr = "网络请求失败：" + e.getMessage();
            }

            // 2) GET jsonp：老接口实现只认这一种
            try {
                String url = base
                        + "?uin=" + URLEncoder.encode(self, "UTF-8")
                        + "&hostuin=" + URLEncoder.encode(qq, "UTF-8")
                        + "&tid=" + URLEncoder.encode(tid, "UTF-8")
                        + "&format=jsonp&g_tk=" + gtk
                        + "&callback=_preloadCallback&code_version=1"
                        + "&need_private_comment=1&pos=" + pos + "&num=" + num;
                JSONObject root = unwrap(get(url, cookie, referer, insecure));
                JSONObject res = extractComments(root, pos);
                if (res != null) return res;
                if (lastErr.length() == 0) {
                    lastErr = root.optString("message", "接口没给出评论正文");
                }
            } catch (Exception ignored) {
            }
        }

        throw new ApiException(lastErr.length() > 0
                ? lastErr : "接口没有返回评论内容，这条可能设了评论权限");
    }

    /**
     * 解析详情响应。返回 null 表示「这次响应没资格判断有没有评论」——
     * 典型是 code=-3000「请先登录空间」：此时空列表不代表 0 条，
     * 当成 0 条会把「没权限」误报成「这条没有评论」，比报错更误导人。
     */
    private static JSONObject extractComments(JSONObject root, int pos) {
        if (root == null) return null;

        int code = root.optInt("code", root.optInt("ret", 0));
        String msg = root.optString("message", root.optString("msg", ""));

        List<JSONObject> candidates = new ArrayList<JSONObject>();
        candidates.add(root);
        JSONObject d = root.optJSONObject("data");
        if (d != null) {
            candidates.add(d);
            JSONObject sub = d.optJSONObject("data");
            if (sub != null) candidates.add(sub);
        }

        // 有正文就先返回正文
        for (JSONObject node : candidates) {
            JSONArray tree = parseCommentTree(node);
            if (tree.length() > 0) return packComments(tree, node, root, pos);
        }

        // 没有正文：只有接口明确给了评论字段或计数、且 code 正常，才算确认 0 条
        for (JSONObject node : candidates) {
            boolean hasField = node.has("commentlist") || node.has("comments") || node.has("cmtnum");
            if (hasField && (code == 0 || code == 200)) {
                return packComments(new JSONArray(), node, root, pos);
            }
        }

        if (isDenyCode(code) || msg.length() > 0) return null;
        return null;
    }

    private static JSONObject packComments(JSONArray tree, JSONObject node,
                                           JSONObject root, int pos) {
        JSONArray flat = flatten(tree);
        int total = Math.max(tree.length(), flat.length());
        try {
            int a = root.optInt("cmtnum", -1);
            int b = node == null ? -1 : node.optInt("cmtnum", -1);
            total = Math.max(total, Math.max(a, b));
        } catch (Exception ignored) {
        }
        try {
            JSONObject out = new JSONObject();
            out.put("comments", flat);
            out.put("tree", tree);
            out.put("total", total);
            out.put("has_more", pos + flat.length() < total);
            out.put("pos", pos);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析评论树：顶层评论 + list_3 楼中楼。 */
    static JSONArray parseCommentTree(JSONObject item) {
        JSONArray out = new JSONArray();
        if (item == null) return out;
        JSONArray cl = item.optJSONArray("commentlist");
        if (cl == null || cl.length() == 0) cl = item.optJSONArray("comments");
        if (cl == null) return out;

        for (int i = 0; i < cl.length(); i++) {
            JSONObject c = cl.optJSONObject(i);
            if (c == null) continue;
            JSONObject top = commentNode(c, "");
            if (top == null) continue;
            try {
                JSONArray replies = c.optJSONArray("list_3");
                if (replies == null) replies = c.optJSONArray("replyList");
                if (replies == null) replies = c.optJSONArray("replies");
                if (replies != null) {
                    JSONArray out2 = new JSONArray();
                    for (int j = 0; j < replies.length(); j++) {
                        JSONObject r = commentNode(replies.optJSONObject(j),
                                top.optString("name", ""));
                        if (r != null) out2.put(r);
                    }
                    top.put("replies", out2);
                } else {
                    top.put("replies", new JSONArray());
                }
            } catch (Exception ignored) {
            }
            out.put(top);
        }
        return out;
    }

    private static JSONObject commentNode(JSONObject c, String replyTo) {
        if (c == null) return null;
        String raw = c.optString("content", c.optString("con", ""));
        String ct = clean(raw);
        if (ct.length() == 0) return null;
        try {
            JSONObject o = new JSONObject();
            String name = c.optString("name", c.optString("nickname", ""));
            if (name.length() == 0) {
                String uin = c.optString("uin", "");
                name = uin.length() > 0 ? ("QQ " + uin) : "好友";
            }
            o.put("name", name);
            o.put("uin", c.optString("uin", ""));

            // 内容里已经带了 @某人 时，不要再补「回复 上级：」，
            // 否则会出现「回复 张三：@张三 ……」这种名字重复两遍的情况。
            String mentioned = mentionName(raw);
            String target = mentioned.length() > 0 ? mentioned : replyTo;
            if (target.length() == 0) {
                target = c.optString("reply_name", c.optString("replyname", "")).trim();
            }
            if (target.length() > 0 && mentioned.length() == 0
                    && !ct.startsWith("回复") && !ct.startsWith("@")) {
                ct = "回复 " + target + "：" + ct;
            }
            o.put("text", ct);
            o.put("reply_to", target);
            o.put("at", Times.iso(c.optLong("createTime", c.optLong("create_time", 0))));
            o.put("depth", replyTo.length() > 0 ? 1 : 0);
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    /** 评论树拍平成一维，前端顺序渲染即可。 */
    static JSONArray flatten(JSONArray tree) {
        JSONArray out = new JSONArray();
        if (tree == null) return out;
        for (int i = 0; i < tree.length(); i++) {
            JSONObject c = tree.optJSONObject(i);
            if (c == null) continue;
            try {
                JSONObject flat = new JSONObject(c.toString());
                flat.remove("replies");
                flat.put("depth", 0);
                out.put(flat);
            } catch (Exception ignored) {
            }
            JSONArray replies = c.optJSONArray("replies");
            if (replies == null) continue;
            for (int j = 0; j < replies.length(); j++) {
                JSONObject r = replies.optJSONObject(j);
                if (r == null) continue;
                try {
                    JSONObject flat = new JSONObject(r.toString());
                    flat.remove("replies");
                    flat.put("depth", 1);
                    out.put(flat);
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    // ==================================================================
    // 点赞
    // ==================================================================
    public static JSONArray fetchLikes(String qq, String tid, String cookie, boolean insecure) {
        try {
            String skey = findSkey(cookie);
            if (skey.length() == 0) return new JSONArray();
            int gtk = hash33(skey);
            String self = selfUin(cookie);
            if (self.length() == 0) self = qq;

            String url = "https://user.qzone.qq.com/proxy/domain/taotao.qq.com"
                    + "/cgi-bin/emotion_cgi_likelist_v6"
                    + "?uin=" + URLEncoder.encode(self, "UTF-8")
                    + "&hostuin=" + URLEncoder.encode(qq, "UTF-8")
                    + "&tid=" + URLEncoder.encode(tid, "UTF-8")
                    + "&num=50&g_tk=" + gtk
                    + "&format=jsonp&callback=_preloadCallback";
            JSONObject root = unwrap(get(url, cookie,
                    "https://user.qzone.qq.com/" + qq + "/mood/" + tid, insecure));
            JSONObject node = root.optJSONObject("data");
            if (node == null) node = root;
            JSONArray arr = node.optJSONArray("likelist");
            if (arr == null) arr = node.optJSONArray("list");
            if (arr == null) return new JSONArray();

            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String nm = it.optString("name", it.optString("nickname", ""));
                if (nm.length() == 0) continue;
                JSONObject o = new JSONObject();
                o.put("name", nm);
                o.put("uin", it.optString("uin", ""));
                out.put(o);
            }
            return out;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    // ==================================================================
    // 权限探测
    // ==================================================================
    /**
     * 探测「这个账号能不能读这个目标」，逐模块给结果。
     *
     * 说说锁了不代表别的模块也锁——相册、留言板常常是开的。
     * 这个矩阵能明确告诉用户卡在哪一步，而不是笼统地「读不到」。
     */
    public static JSONObject probe(String qq, String cookie, boolean insecure) {
        JSONObject r = new JSONObject();
        try {
            r.put("moods", false);
            r.put("album", false);
            r.put("board", false);
            r.put("profile", false);
            r.put("nickname", "");
            r.put("code", JSONObject.NULL);
            r.put("message", "");
            r.put("hint", "");
            r.put("strategy", "");
            r.put("album_note", "");
            r.put("board_note", "");
            r.put("profile_note", "");
            r.put("probed_at", Times.nowIso());
        } catch (Exception ignored) {
        }

        String skey = findSkey(cookie);
        if (skey.length() == 0) {
            put(r, "hint", "Cookie 里没有 skey，请重新登录");
            return r;
        }
        int gtk = hash33(skey);
        String self = selfUin(cookie);
        if (self.length() == 0) self = qq;
        String referer = "https://user.qzone.qq.com/" + qq;

        // 1) 说说：标准调用 → self 模式
        try {
            JSONObject data = fetch(qq, cookie, insecure, "target");
            put(r, "moods", true);
            put(r, "nickname", data.optString("nickname", ""));
            put(r, "strategy", data.optString("strategy", ""));
            put(r, "code", data.optInt("code", 0));
        } catch (Exception e) {
            put(r, "message", e.getMessage());
            put(r, "hint", e.getMessage());
            try {
                JSONObject data = fetch(qq, cookie, insecure, "self");
                put(r, "moods", true);
                put(r, "nickname", data.optString("nickname", ""));
                put(r, "strategy", data.optString("strategy", ""));
                put(r, "hint", "");
            } catch (Exception ignored) {
            }
        }

        // 2) 相册：uin 必须是登录账号，hostUin 才是目标；appid/source/plat 不能省
        try {
            String url = PHOTO_HOST
                    + "?g_tk=" + gtk
                    + "&t=" + System.currentTimeMillis()
                    + "&callback=_preloadCallback&callbackFun=shine"
                    + "&hostUin=" + URLEncoder.encode(qq, "UTF-8")
                    + "&uin=" + URLEncoder.encode(self, "UTF-8")
                    + "&appid=4&inCharset=utf-8&outCharset=utf-8"
                    + "&source=qzone&plat=qzone&format=jsonp"
                    + "&notice=0&filter=1&handset=4"
                    + "&pageNumModeSort=40&pageNumModeClass=15"
                    + "&needUserInfo=1&idcNum=4&mode=2"
                    + "&pageStart=0&pageNum=10";
            JSONObject root = unwrap(get(url, cookie, referer, insecure));
            JSONObject node = root.optJSONObject("data");
            if (node == null) node = root;
            // code 正常、且返回了相册结构就算能打开；没有相册不等于没权限
            boolean ok = apiOk(root) && (node.has("albumlist") || node.has("albums")
                    || node.has("total") || node.has("albumCount") || node.has("nickname"));
            put(r, "album", ok);
            if (!ok) put(r, "album_note", probeNote(root));
            String nm = node.optString("nickname", node.optString("name", ""));
            if (nm.length() > 0 && r.optString("nickname").length() == 0) {
                put(r, "nickname", nm);
            }
        } catch (Exception e) {
            put(r, "album_note", String.valueOf(e.getMessage()));
        }

        // 3) 留言板：uin=登录账号，hostUin=目标，字段是 commentList
        try {
            String url = BOARD_HOST
                    + "?uin=" + URLEncoder.encode(self, "UTF-8")
                    + "&hostUin=" + URLEncoder.encode(qq, "UTF-8")
                    + "&start=0&num=5"
                    + "&format=jsonp&callback=_preloadCallback"
                    + "&inCharset=utf-8&outCharset=utf-8"
                    + "&ref=qzone&g_tk=" + gtk
                    + "&hostword=0&iNotice=0";
            JSONObject root = unwrap(get(url, cookie, referer, insecure));
            JSONObject node = root.optJSONObject("data");
            if (node == null) node = root;
            boolean ok = apiOk(root) && (node.has("commentList") || node.has("items")
                    || node.has("total") || node.has("authorInfo") || node.has("nickname"));
            put(r, "board", ok);
            if (!ok) put(r, "board_note", probeNote(root));
            JSONObject author = node.optJSONObject("authorInfo");
            String nm = author == null ? "" : author.optString("nickname", author.optString("nick", ""));
            if (nm.length() == 0) nm = node.optString("nickname", "");
            if (nm.length() > 0 && r.optString("nickname").length() == 0) {
                put(r, "nickname", nm);
            }
        } catch (Exception e) {
            put(r, "board_note", String.valueOf(e.getMessage()));
        }

        // 4) 个人档：uin=目标，vuin=登录账号，fupdate=1
        try {
            String url = PROFILE_HOST
                    + "?uin=" + URLEncoder.encode(qq, "UTF-8")
                    + "&vuin=" + URLEncoder.encode(self, "UTF-8")
                    + "&fupdate=1&g_tk=" + gtk
                    + "&format=jsonp&callback=_preloadCallback";
            JSONObject root = unwrap(get(url, cookie, referer, insecure));
            JSONObject node = root.optJSONObject("data");
            if (node == null) node = root;
            String nm = node.optString("nickname", node.optString("name", ""));
            boolean ok = apiOk(root) && (nm.length() > 0 || node.has("uin"));
            put(r, "profile", ok);
            if (!ok) put(r, "profile_note", probeNote(root));
            if (nm.length() > 0 && r.optString("nickname").length() == 0) {
                put(r, "nickname", nm);
            }
        } catch (Exception e) {
            put(r, "profile_note", String.valueOf(e.getMessage()));
        }

        // 5) 组织人话
        if (r.optBoolean("moods", false)) {
            put(r, "hint", "");
        } else {
            StringBuilder tail = new StringBuilder();
            if (r.optBoolean("album", false)) tail.append("相册是开的");
            if (r.optBoolean("board", false)) {
                if (tail.length() > 0) tail.append("、");
                tail.append("留言板是开的");
            }
            if (r.optBoolean("profile", false)) {
                if (tail.length() > 0) tail.append("、");
                tail.append("个人档能读");
            }
            String hint = "说说读不到：对方把说说设成了「仅好友可见」或更严，服务端按登录账号判定，"
                    + "换一个是他好友的账号就能读到。";
            if (tail.length() > 0) hint += "（" + tail + "，说说被单独锁了）";
            put(r, "hint", hint);
        }
        return r;
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }

    // ==================================================================
    // 单条说说
    // ==================================================================
    static JSONObject normalize(JSONObject item, String qq) {
        try {
            String tid = item.optString("tid", item.optString("id", ""));
            if (tid.length() == 0) return null;

            JSONObject p = new JSONObject();
            p.put("id", tid);
            p.put("text", clean(item.optString("content", "")));
            long ts = item.optLong("created_time", item.optLong("createTime", 0));
            p.put("created_at", Times.iso(ts));
            p.put("created_ts", ts);

            JSONArray images = new JSONArray();
            JSONArray pics = item.optJSONArray("pic");
            if (pics != null) {
                for (int i = 0; i < pics.length(); i++) {
                    JSONObject o = pics.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("url3", o.optString("url2", o.optString("url1", "")));
                    u = picUrl(u);
                    if (u.length() == 0) continue;
                    JSONObject im = new JSONObject();
                    im.put("url", u);
                    // 缩略图优先 url1（小图），没有再退到 url2；
                    // 都拿不到才用大图，避免列表里直接解码原图。
                    String thumb = o.optString("url1", "");
                    if (thumb.length() == 0) thumb = o.optString("url2", "");
                    if (thumb.length() == 0) thumb = u;
                    im.put("thumb", picUrl(thumb));
                    im.put("is_video", o.optInt("is_video", 0) == 1);
                    images.put(im);
                }
            }
            p.put("images", images);

            // 列表接口只带一部分评论；点开时再走详情接口补齐
            JSONArray tree = parseCommentTree(item);
            JSONArray flat = flatten(tree);
            p.put("comments", flat);
            p.put("comments_full", false);
            int cmtnum = item.optInt("cmtnum", item.optInt("comment_num", 0));
            p.put("comment_count", Math.max(cmtnum, flat.length()));
            p.put("like_count", item.optInt("likenum", 0));
            p.put("forward_count", item.optInt("fwdnum", 0));

            JSONObject rt = item.optJSONObject("rt_con");
            if (rt != null && rt.optString("content", "").length() > 0) {
                JSONObject r = new JSONObject();
                r.put("name", rt.optString("name", ""));
                r.put("text", clean(rt.optString("content", "")));
                p.put("repost", r);
            } else {
                p.put("repost", JSONObject.NULL);
            }

            p.put("url", "https://user.qzone.qq.com/" + qq + "/mood/" + tid);
            p.put("source", "qzone");
            return p;
        } catch (Exception e) {
            return null;
        }
    }
}
