package com.qzonewatch.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** QQ 空间说说列表的请求与解析。只读取当前 Cookie 有权看到的内容。 */
public class Api {

    static final String UA =
            "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    static final String[] ENDPOINTS = {
            "https://user.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
            "https://h5.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6"
    };

    private static final Pattern AT_RE =
            Pattern.compile("@\\{uin:\\d+,nick:([^,}]+)[^}]*\\}");
    private static final Pattern EM_RE =
            Pattern.compile("\\[em\\][^\\[]*\\[/em\\]");

    public static class ApiException extends Exception {
        public ApiException(String msg) { super(msg); }
    }

    // ---------------- Cookie ----------------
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

    /** 登录账号自己的 QQ 号。空间 Cookie 里存的是 uin=o0123456789 这种形式。 */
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

    // ---------------- 请求 ----------------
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

    /** 拉取说说列表，返回 {posts: JSONArray, nickname: String}。 */
    public static JSONObject fetch(String qq, String cookie, boolean insecure) throws Exception {
        String skey = findSkey(cookie);
        if (skey.length() == 0) {
            throw new ApiException("登录状态里找不到 skey，请重新登录");
        }
        int gtk = hash33(skey);
        ApiException last = null;

        for (String base : ENDPOINTS) {
            try {
                String url = base
                        + "?uin=" + URLEncoder.encode(qq, "UTF-8")
                        + "&ftype=0&sort=0&pos=0&num=30&replynum=50"
                        + "&g_tk=" + gtk
                        + "&callback=_preloadCallback&code_version=1&format=jsonp&need_private_comment=1";
                String body = get(url, cookie, "https://user.qzone.qq.com/" + qq, insecure);
                JSONObject root = unwrap(body);

                int code = root.optInt("code", 0);
                String msg = root.optString("message", root.optString("msg", ""));
                JSONArray list = root.optJSONArray("msglist");
                if (list == null) list = root.optJSONArray("data");

                if ((code != 0 && code != 200) && (list == null || list.length() == 0)) {
                    if (code == -3000 || code == -10000 || code == 10000 || code == -4001) {
                        throw new ApiException(
                                "登录态失效或没有访问权限。请重新登录；如果对方空间是「仅好友可见」，"
                                        + "登录的号必须是他的好友。");
                    }
                    last = new ApiException("接口返回错误：" + (msg.length() > 0 ? msg : String.valueOf(code)));
                    continue;
                }
                if (list == null) {
                    last = new ApiException("没有解析到说说列表，接口可能已变更");
                    continue;
                }

                JSONArray posts = new JSONArray();
                for (int i = 0; i < list.length(); i++) {
                    JSONObject item = list.optJSONObject(i);
                    if (item == null) continue;
                    JSONObject p = normalize(item, qq);
                    if (p != null) posts.put(p);
                }
                JSONObject out = new JSONObject();
                out.put("posts", posts);
                out.put("nickname", nicknameOf(root, list));
                return out;

            } catch (ApiException e) {
                String m = e.getMessage();
                if (m != null && (m.contains("登录态失效") || m.contains("证书") || m.contains("被中断"))) {
                    throw e;
                }
                last = e;
            } catch (Exception e) {
                last = new ApiException("网络请求失败：" + e.getMessage());
            }
        }
        throw (last != null ? last : new ApiException("抓取失败，原因未知"));
    }

    /**
     * 响应顶层的 nickname 是「登录账号自己」，不是被看的对象。
     * 目标昵称在 usrinfo.name，取不到就退回第一条说说的作者名，宁可为空也不能显示成自己。
     */
    private static String nicknameOf(JSONObject root, JSONArray list) {
        JSONObject usr = root.optJSONObject("usrinfo");
        if (usr == null) {
            JSONArray ua = root.optJSONArray("usrinfo");
            if (ua != null && ua.length() > 0) usr = ua.optJSONObject(0);
        }
        if (usr != null) {
            String n = usr.optString("name", "");
            if (n.length() > 0) return n;
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it == null) continue;
            String n = it.optString("name", "");
            if (n.length() > 0) return n;
        }
        return "";
    }

    /**
     * 单独拉一条说说的完整评论。
     *
     * 关键参数：uin 必须是「登录账号自己」，hostuin 才是被看的那个 QQ。
     * 两个都填目标 QQ 时接口只回 code=0、commentlist 为空——这是评论一直拉不到的根因。
     * 列表接口为了性能也只带一部分评论，所以点开评论时统一走这里补齐。
     */
    public static JSONObject fetchComments(String qq, String tid, String cookie, boolean insecure)
            throws Exception {
        String skey = findSkey(cookie);
        if (skey.length() == 0) {
            throw new ApiException("登录状态里找不到 skey，请重新登录");
        }
        int gtk = hash33(skey);
        String self = selfUin(cookie);
        if (self.length() == 0) self = qq;

        String referer = "https://user.qzone.qq.com/" + qq + "/mood/" + tid;
        String base = "https://user.qzone.qq.com/proxy/domain/taotao.qq.com"
                + "/cgi-bin/emotion_cgi_msgdetail_v6";
        String lastErr = "";

        // 先按空间网页版的做法走 POST 表单，参数最全，能带出私密评论
        try {
            String form = "tid=" + URLEncoder.encode(tid, "UTF-8")
                    + "&uin=" + URLEncoder.encode(self, "UTF-8")
                    + "&hostuin=" + URLEncoder.encode(qq, "UTF-8")
                    + "&t1_source=1&not_trunc_con=1&code_version=1"
                    + "&format=json&need_private_comment=1&pos=0&num=50"
                    + "&qzreferrer=" + URLEncoder.encode("https://user.qzone.qq.com/" + self, "UTF-8")
                    + "&g_tk=" + gtk;
            JSONObject root = unwrap(post(base + "?g_tk=" + gtk, form, cookie, referer, insecure));
            JSONArray arr = commentsOf(root);
            if (arr.length() > 0) return okComments(arr);
            if (commentCount(root) == 0) return okComments(arr); // 接口确认这条没有评论
            lastErr = root.optString("message",
                    root.optString("msg", "接口没给出评论正文"));
        } catch (ApiException e) {
            lastErr = e.getMessage();
        } catch (Exception e) {
            lastErr = "网络请求失败：" + e.getMessage();
        }

        // 再退回 GET jsonp，老接口实现只认这一种
        try {
            String url = base
                    + "?uin=" + URLEncoder.encode(self, "UTF-8")
                    + "&hostuin=" + URLEncoder.encode(qq, "UTF-8")
                    + "&tid=" + URLEncoder.encode(tid, "UTF-8")
                    + "&format=jsonp&g_tk=" + gtk
                    + "&callback=_preloadCallback&code_version=1"
                    + "&need_private_comment=1&pos=0&num=50";
            JSONArray arr = commentsOf(unwrap(get(url, cookie, referer, insecure)));
            if (arr.length() > 0) return okComments(arr);
        } catch (Exception ignored) {
        }

        throw new ApiException(lastErr.length() > 0
                ? lastErr : "接口没有返回评论内容，这条可能设了评论权限");
    }

    private static JSONObject okComments(JSONArray arr) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("comments", arr);
        out.put("count", arr.length());
        return out;
    }

    /** 详情接口的评论在 data 里，偶尔还套一层 data.data。 */
    private static JSONArray commentsOf(JSONObject root) {
        JSONArray arr = parseComments(root);
        if (arr.length() > 0) return arr;
        JSONObject data = root.optJSONObject("data");
        if (data != null) {
            arr = parseComments(data);
            if (arr.length() > 0) return arr;
            JSONObject sub = data.optJSONObject("data");
            if (sub != null) return parseComments(sub);
        }
        return new JSONArray();
    }

    private static int commentCount(JSONObject root) {
        int n = root.optInt("cmtnum", -1);
        JSONObject data = root.optJSONObject("data");
        if (n < 0 && data != null) n = data.optInt("cmtnum", -1);
        return n;
    }

    // ---------------- 解析 ----------------
    /** 兼容 commentlist / comments 两种字段名，回复关系尽量还原。 */
    private static JSONArray parseComments(JSONObject item) {
        JSONArray out = new JSONArray();
        if (item == null) return out;
        JSONArray cl = item.optJSONArray("commentlist");
        if (cl == null || cl.length() == 0) cl = item.optJSONArray("comments");
        if (cl == null) return out;

        for (int i = 0; i < cl.length(); i++) {
            JSONObject c = cl.optJSONObject(i);
            if (c == null) continue;
            addComment(out, c);
            // 评论下的回复是另一层结构，字段名 list_3；不展开会看着像少了一半评论
            JSONArray replies = c.optJSONArray("list_3");
            if (replies == null) replies = c.optJSONArray("replyList");
            if (replies != null) {
                for (int j = 0; j < replies.length(); j++) {
                    addComment(out, replies.optJSONObject(j));
                }
            }
        }
        return out;
    }

    private static void addComment(JSONArray out, JSONObject c) {
        if (c == null) return;
        String ct = clean(c.optString("content", ""));
        if (ct.length() == 0) return;
        try {
            JSONObject co = new JSONObject();
            co.put("name", c.optString("name", "好友"));
            String replyTo = c.optString("reply_name", c.optString("rieger", ""));
            if (replyTo.length() > 0 && !ct.startsWith("回复")) {
                ct = "回复 " + replyTo + "：" + ct;
            }
            co.put("text", ct);
            co.put("at", Times.iso(c.optLong("createTime", c.optLong("create_time", 0))));
            out.put(co);
        } catch (Exception ignored) {
        }
    }

    private static String clean(String s) {
        if (s == null) return "";
        String t = EM_RE.matcher(s).replaceAll("");
        Matcher m = AT_RE.matcher(t);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String nick = m.group(1);
            if (nick == null) nick = "";
            m.appendReplacement(sb, Matcher.quoteReplacement("@" + nick));
        }
        m.appendTail(sb);
        t = sb.toString();
        t = t.replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<")
             .replace("&gt;", ">").replace("&#39;", "'").replace("&nbsp;", " ");
        return t.trim();
    }

    private static String picUrl(String u) {
        if (u == null || u.length() == 0) return "";
        if (u.startsWith("//")) return "https:" + u;
        if (u.startsWith("http://")) return "https://" + u.substring(7);
        return u;
    }

    private static JSONObject normalize(JSONObject item, String qq) {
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
                    im.put("thumb", picUrl(o.optString("url1", u)));
                    im.put("is_video", o.optInt("is_video", 0) == 1);
                    images.put(im);
                }
            }
            p.put("images", images);

            JSONArray comments = parseComments(item);
            p.put("comments", comments);
            int cmtnum = item.optInt("cmtnum", item.optInt("comment_num", 0));
            p.put("comment_count", Math.max(cmtnum, comments.length()));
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
