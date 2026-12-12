"""QQ 空间抓取层（v2）。

三件事：
1. **多账号**：每个账号一套 Cookie，互不干扰；同一目标可以由「任意一个能读到它的账号」来读。
2. **权限探测**：对 (账号, 目标) 组合做能力矩阵探测，明确告诉你「说说读不到」到底卡在哪一步。
3. **评论**：支持分页、楼中楼回复、点赞，全部在本地界面里看，不用跳网页。

关于「仅好友可见」——
这是服务端按 (登录 uin, 目标 uin) 判定的访问控制，客户端没有参数能把非好友变成好友。
本模块的做法是穷举网页端实际存在的读取入口逐个尝试，并把每一步的结果如实报出来：
能读到就返回；读不到就说清楚卡在哪一步、哪几个模块反而是开的（说说锁了但相册/留言板常开着，
这种权限设置不一致在空间里非常普遍）。不假装成功，也不编造内容。
"""

import json
import re
import time
from datetime import datetime

import httpcompat

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)

# 说说列表：同一接口的多个入口，按顺序尝试
MSGLIST_HOSTS = [
    "https://user.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
    "https://h5.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
    "https://taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
]

MSGDETAIL_HOSTS = [
    "https://user.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msgdetail_v6",
    "https://h5.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msgdetail_v6",
]

# 其它模块：说说锁了，这些不一定是锁的
PHOTO_HOST = "https://user.qzone.qq.com/proxy/domain/photo.qzone.qq.com/fcgi-bin/fcg_list_album_v3"
BOARD_HOST = "https://user.qzone.qq.com/proxy/domain/m.qzone.qq.com/cgi-bin/new/get_msgb"
PROFILE_HOST = "https://user.qzone.qq.com/proxy/domain/base.qzone.qq.com/cgi-bin/user/cgi_userinfo_get_all"

JSONP_RE = re.compile(r"^[\s\w$.]*\((.*)\)[\s;]*$", re.S)
AT_RE = re.compile(r"@\{uin:(\d+),nick:([^,}]+)[^}]*\}")
EM_RE = re.compile(r"\[em\][^\[]*?\[/em\]")

# 访问被拒时接口会回的 code
DENY_CODES = {-3000, -10000, -4001, 10000, -400, -1}


class QzoneError(Exception):
    """抓取失败，message 直接展示给用户。"""

    def __init__(self, message, detail=""):
        super().__init__(message)
        self.message = message
        self.detail = detail


# ---------------------------------------------------------------------------
# Cookie / 签名
# ---------------------------------------------------------------------------
def parse_cookie(raw):
    """把浏览器复制的一整串 Cookie 解析成字典。"""
    cookies = {}
    if not raw:
        return cookies
    text = str(raw).replace("\r", ";").replace("\n", ";")
    text = re.sub(r"^\s*cookie\s*:\s*", "", text, flags=re.I)
    for part in text.split(";"):
        part = part.strip()
        if not part or "=" not in part:
            continue
        k, v = part.split("=", 1)
        k, v = k.strip(), v.strip().strip('"')
        if k:
            cookies[k] = v
    return cookies


def cookie_skey(raw):
    """优先 p_skey（空间专用），其次 skey。"""
    c = parse_cookie(raw) if isinstance(raw, str) else (raw or {})
    return c.get("p_skey") or c.get("skey") or ""


def cookie_uin(raw):
    """登录账号自己的 QQ 号。

    空间 Cookie 里是 uin=o0123456789 这种形式：o 是前缀，数字段还做了补零。
    真实 QQ 号要去掉 o 和前导零，否则拼出来的接口参数是错的。
    """
    c = parse_cookie(raw) if isinstance(raw, str) else (raw or {})
    for k in ("uin", "p_uin", "ptui_loginuin", "p_uin_o"):
        v = (c.get(k) or "").strip().strip('"')
        if not v:
            continue
        if v[:1] in ("o", "O"):
            v = v[1:]
        v = v.lstrip("0") or v
        if re.fullmatch(r"\d{5,12}", v):
            return v
    return ""


def hash33(text):
    """QQ 空间 g_tk 算法：hash33，对 skey 做 33 进制滚动哈希。"""
    h = 5381
    for ch in text or "":
        h += (h << 5) + ord(ch)
    return h & 0x7FFFFFFF


# ---------------------------------------------------------------------------
# 文本清洗
# ---------------------------------------------------------------------------
def clean_text(s):
    """把空间那套标记转成能读的纯文本。

    @{uin:123,nick:张三,who:1}  →  @张三
    [em]e100[/em]               →  去掉（表情码对阅读是噪音）
    """
    if not s:
        return ""
    t = str(s)
    t = EM_RE.sub("", t)
    t = AT_RE.sub(lambda m: "@" + m.group(2), t)
    for a, b in (
        ("&amp;", "&"), ("&quot;", '"'), ("&lt;", "<"), ("&gt;", ">"),
        ("&#39;", "'"), ("&apos;", "'"), ("&nbsp;", " "), ("&#160;", " "),
    ):
        t = t.replace(a, b)
    t = re.sub(r"<br\s*/?>", "\n", t, flags=re.I)
    return t.strip()


def _ts_to_iso(ts):
    try:
        ts = int(ts)
    except Exception:
        return ""
    if ts <= 0:
        return ""
    return datetime.fromtimestamp(ts).astimezone().isoformat(timespec="seconds")


def _pick(d, *keys, default=None):
    for k in keys:
        if isinstance(d, dict) and d.get(k) not in (None, "", []):
            return d[k]
    return default


def _num(d, *keys, default=0):
    for k in keys:
        if isinstance(d, dict):
            try:
                v = d.get(k)
                if v is not None and v != "":
                    return int(v)
            except Exception:
                continue
    return default


def _api_ok(d):
    """探测用：响应 code 正常就算这个模块能打开，内容为空不算没权限。"""
    if not isinstance(d, dict):
        return False
    if "code" not in d and "ret" not in d and "data" not in d:
        return False
    try:
        code = int(d.get("code", d.get("ret", 0)) or 0)
    except Exception:
        code = 0
    if code in DENY_CODES:
        return False
    return code in (0, 200)


def _probe_note(d):
    try:
        code = int((d or {}).get("code", (d or {}).get("ret", 0)) or 0)
    except Exception:
        code = 0
    return "返回为空" if code in (0, 200) else f"code {code}"


def _unwrap_jsonp(text):
    text = (text or "").strip()
    if not text:
        raise QzoneError("接口返回为空", "empty body")
    if text[0] in "{[":
        try:
            return json.loads(text)
        except Exception:
            pass
    m = JSONP_RE.match(text)
    if m:
        try:
            return json.loads(m.group(1))
        except Exception:
            pass
    i, j = text.find("{"), text.rfind("}")
    if i >= 0 and j > i:
        try:
            return json.loads(text[i : j + 1])
        except Exception as e:
            raise QzoneError("返回内容无法解析，接口可能已变更", str(e))
    raise QzoneError("返回内容无法解析，接口可能已变更", text[:300])


# ---------------------------------------------------------------------------
# 请求
# ---------------------------------------------------------------------------
class Client:
    """一次抓取会话：复用连接，记录每个请求的去向，方便诊断。"""

    def __init__(self, cookie, timeout=15):
        self.raw_cookie = cookie or ""
        self.cookies = parse_cookie(self.raw_cookie)
        self.skey = cookie_skey(self.cookies)
        self.uin = cookie_uin(self.cookies)
        self.gtk = hash33(self.skey) if self.skey else 0
        self.timeout = timeout
        self.trace = []
        self.s = httpcompat.new_session()
        self.s.headers.update({
            "User-Agent": UA,
            "Accept": "*/*",
            "Accept-Language": "zh-CN,zh;q=0.9",
        })
        if self.cookies:
            self.s.cookies.update(self.cookies)

    def ok(self):
        return bool(self.skey)

    def get(self, url, params=None, referer=None, tag=""):
        headers = {}
        if referer:
            headers["Referer"] = referer
        try:
            r = self.s.get(url, params=params, headers=headers,
                           timeout=self.timeout, allow_redirects=True)
        except Exception as e:
            if not httpcompat.is_request_error(e):
                raise
            self.trace.append({"tag": tag, "url": url, "error": str(e)})
            raise QzoneError("网络请求失败，请检查本机网络或代理", str(e))
        self.trace.append({"tag": tag, "url": url, "status": r.status_code})
        return r

    def post(self, url, data=None, params=None, referer=None, tag=""):
        headers = {}
        if referer:
            headers["Referer"] = referer
            headers["Origin"] = "https://user.qzone.qq.com"
        try:
            r = self.s.post(url, data=data, params=params, headers=headers,
                            timeout=self.timeout, allow_redirects=True)
        except Exception as e:
            if not httpcompat.is_request_error(e):
                raise
            self.trace.append({"tag": tag, "url": url, "error": str(e)})
            raise QzoneError("网络请求失败，请检查本机网络或代理", str(e))
        self.trace.append({"tag": tag, "url": url, "status": r.status_code})
        return r


def _referer(target_qq, tid=None):
    if tid:
        return f"https://user.qzone.qq.com/{target_qq}/mood/{tid}"
    return f"https://user.qzone.qq.com/{target_qq}"


# ---------------------------------------------------------------------------
# 解析：说说
# ---------------------------------------------------------------------------
def _parse_images(item):
    out = []
    pics = _pick(item, "pic", "pics", default=[]) or []
    if not isinstance(pics, list):
        return out
    for p in pics:
        if not isinstance(p, dict):
            continue
        url = _pick(p, "url3", "url2", "url1", "url", "pic_id") or ""
        url = str(url)
        if url.startswith("//"):
            url = "https:" + url
        elif url.startswith("http://"):
            url = "https://" + url[7:]
        if not url.startswith("http"):
            continue
        thumb = _pick(p, "url1", "url2", default=url) or url
        thumb = str(thumb)
        if thumb.startswith("//"):
            thumb = "https:" + thumb
        elif thumb.startswith("http://"):
            thumb = "https://" + thumb[7:]
        out.append({
            "url": url,
            "thumb": thumb,
            "is_video": bool(_num(p, "is_video", default=0)),
            "video_url": _pick(p, "video_url", "videourl", default="") or "",
        })
    return out


def _parse_comment_node(c, reply_to=""):
    """一条评论（或一条楼中楼回复）。"""
    if not isinstance(c, dict):
        return None
    raw = _pick(c, "content", "con", default="") or ""
    text = clean_text(raw)
    if not text:
        return None
    name = str(_pick(c, "name", "nickname", "nick", default="") or "").strip()
    if not name:
        name = "QQ " + str(_pick(c, "uin", default="")) if _pick(c, "uin") else "好友"
    # 内容里已经带了 @某人 时，不要再补「回复 上级：」，
    # 否则会出现「回复 张三：@张三 ……」这种名字重复两遍的情况。
    m = AT_RE.search(str(raw))
    mentioned = (m.group(2) or "").strip() if m else ""
    target_name = mentioned or reply_to or str(
        _pick(c, "reply_name", "replyname", "rieger", default="") or ""
    ).strip()
    if target_name and not mentioned and not text.startswith("回复") and not text.startswith("@"):
        text = f"回复 {target_name}：{text}"
    return {
        "id": str(_pick(c, "tid", "id", "commentid", default="") or ""),
        "name": name,
        "uin": str(_pick(c, "uin", default="") or ""),
        "text": text,
        "at": _ts_to_iso(_pick(c, "createTime", "create_time", "time", default=0)),
        "ts": _num(c, "createTime", "create_time", "time"),
        "reply_to": target_name,
        "replies": [],
    }


def parse_comments(container, limit=200):
    """解析评论树：顶层评论 + list_3 楼中楼。

    空间把回复放在 commentlist[i].list_3 里，不展开会看着像少了一半评论。
    """
    out = []
    if not isinstance(container, dict):
        return out
    cl = _pick(container, "commentlist", "comments", default=[]) or []
    if not isinstance(cl, list):
        return out
    for c in cl:
        if len(out) >= limit:
            break
        top = _parse_comment_node(c)
        if not top:
            continue
        replies = _pick(c, "list_3", "replyList", "replies", default=[]) or []
        if isinstance(replies, list):
            for r in replies:
                if len(out) >= limit:
                    break
                node = _parse_comment_node(r, reply_to=top["name"])
                if node:
                    top["replies"].append(node)
        out.append(top)
    return out


def flatten_comments(tree):
    """评论树拍平成一维列表，前端直接顺序渲染。"""
    out = []
    for c in tree or []:
        out.append({
            "name": c.get("name", ""),
            "uin": c.get("uin", ""),
            "text": c.get("text", ""),
            "at": c.get("at", ""),
            "reply_to": c.get("reply_to", ""),
            "depth": 0,
        })
        for r in c.get("replies") or []:
            out.append({
                "name": r.get("name", ""),
                "uin": r.get("uin", ""),
                "text": r.get("text", ""),
                "at": r.get("at", ""),
                "reply_to": r.get("reply_to", ""),
                "depth": 1,
            })
    return out


def _normalize_post(item, target_qq, source="qzone"):
    """把空间接口返回的一条说说，转成前端好用的结构。"""
    tid = str(_pick(item, "tid", "id", default="") or "")
    if not tid:
        return None

    created_ts = _num(item, "created_time", "createTime", "create_time")
    created_at = _ts_to_iso(created_ts) or datetime.now().astimezone().isoformat(timespec="seconds")

    rt = _pick(item, "rt_con", "rtcon", default=None)
    repost = None
    if isinstance(rt, dict) and rt.get("content"):
        repost = {
            "name": str(_pick(rt, "name", "nickname", default="") or ""),
            "text": clean_text(rt.get("content")),
        }

    tree = parse_comments(item)
    flat = flatten_comments(tree)

    return {
        "id": tid,
        "text": clean_text(_pick(item, "content", "summary", default="") or ""),
        "created_at": created_at,
        "created_ts": created_ts,
        "images": _parse_images(item),
        "comments": flat,
        "comments_full": False,
        "comment_count": max(_num(item, "cmtnum", "comment_count"), len(flat)),
        "like_count": _num(item, "likenum", "like_count"),
        "forward_count": _num(item, "fwdnum", "forward_count"),
        "repost": repost,
        "url": f"https://user.qzone.qq.com/{target_qq}/mood/{tid}",
        "source": source,
        "raw_tid": tid,
    }


# ---------------------------------------------------------------------------
# 说说列表
# ---------------------------------------------------------------------------
def fetch_moods(target_qq, cookie, num=30, timeout=15, client=None, uin_mode="target", pos=0):
    """拉目标 QQ 的说说列表，返回 (posts, nickname, meta)。

    uin_mode:
      target   —— uin=目标（网页版标准调用，鉴权按登录账号判）
      self     —— uin=自己 & hostuin=目标（部分接口版本认这个组合）
    pos: 从第几条开始，用于首次建立基线时往回多翻几页。
    """
    cli = client or Client(cookie, timeout)
    if not cli.ok():
        raise QzoneError(
            "Cookie 里找不到 skey / p_skey，登录态无效，请重新复制",
            "no skey in cookie",
        )

    target_qq = str(target_qq or "").strip()
    if not re.fullmatch(r"\d{5,12}", target_qq):
        raise QzoneError("目标 QQ 号格式不对，应该是 5-12 位数字", f"got {target_qq!r}")

    last_err = None
    for host in MSGLIST_HOSTS:
        params = {
            "uin": target_qq if uin_mode == "target" else (cli.uin or target_qq),
            "ftype": 0,
            "sort": 0,
            "pos": max(0, int(pos or 0)),
            "num": num,
            "replynum": 30,
            "g_tk": cli.gtk,
            "callback": "_preloadCallback",
            "code_version": 1,
            "format": "jsonp",
            "need_private_comment": 1,
        }
        if uin_mode == "self":
            params["hostuin"] = target_qq

        try:
            r = cli.get(host, params=params, referer=_referer(target_qq), tag="msglist")
        except QzoneError as e:
            last_err = e
            continue

        if r.status_code != 200:
            last_err = QzoneError(
                f"接口返回 HTTP {r.status_code}，可能被风控限制了，稍后再试",
                r.text[:300],
            )
            continue

        try:
            data = _unwrap_jsonp(r.text)
        except QzoneError as e:
            last_err = e
            continue

        code = data.get("code", data.get("ret", 0))
        message = data.get("message") or data.get("msg") or ""
        msglist = data.get("msglist")
        if msglist is None:
            msglist = data.get("data") if isinstance(data.get("data"), list) else None

        if code not in (0, None, 200) and not msglist:
            try:
                code_int = int(code)
            except (TypeError, ValueError):
                code_int = 0
            if code_int in DENY_CODES:
                raise QzoneError(
                    "没有访问权限：对方把说说设成了「仅好友可见」或更严，当前账号读不到。"
                    "给这个对象换一个是他好友的账号再试。",
                    f"code={code} {message}",
                )
            last_err = QzoneError(f"接口返回错误：{message or code}", str(data)[:300])
            continue

        if msglist is None:
            last_err = QzoneError("没有解析到说说列表，接口可能已变更", str(data)[:300])
            continue

        # 昵称必须取自说说的作者信息。
        # 接口顶层的 nickname 在部分账号组合下是「登录账号」的昵称，
        # 直接用它会把目标显示成正在看的那个号。
        nickname = ""
        posts = []
        for item in msglist:
            if not isinstance(item, dict):
                continue
            if not nickname:
                author = str(_pick(item, "uin", default="") or "").strip()
                nm = str(_pick(item, "name", default="") or "").strip()
                if nm and (not author or author == target_qq):
                    nickname = nm
            p = _normalize_post(item, target_qq)
            if p:
                posts.append(p)

        if not nickname:
            nickname = str(data.get("hostname") or "").strip()

        meta = {
            "code": code,
            "message": message,
            "has_more": bool(_num(data, "hasmore", default=0)),
            "total": _num(data, "total", default=len(posts)),
            "uin_mode": uin_mode,
            "nickname": nickname,
            "host": host,
        }
        return posts, nickname, meta

    raise last_err or QzoneError("抓取失败，原因未知")


# ---------------------------------------------------------------------------
# 评论
# ---------------------------------------------------------------------------
def fetch_comments(target_qq, tid, cookie, pos=0, num=50, timeout=15, client=None):
    """拉一条说说的完整评论。

    关键参数：uin 必须是「登录账号自己」，hostuin 才是被看的那个 QQ。
    两个都填目标 QQ 时接口只回 code=0、commentlist 为空——这是评论一直拉不到的根因。

    返回 {comments: [...], total: n, has_more: bool, raw_count: n}
    """
    cli = client or Client(cookie, timeout)
    if not cli.ok():
        raise QzoneError("登录态无效，请重新登录", "no skey")

    target_qq = str(target_qq or "").strip()
    tid = str(tid or "").strip()
    if not tid:
        raise QzoneError("缺少动态 id", "no tid")
    self_uin = cli.uin or target_qq
    referer = _referer(target_qq, tid)
    last_err = ""

    def _extract(root):
        """解析详情响应。

        返回 (tree, node, code, message, ok)。
        ok=False 表示这次响应根本没资格判断「有没有评论」——
        典型是 code=-3000「请先登录空间」，此时 tree 为空不代表 0 条，
        直接当成 0 条会把「没权限」误报成「这条没有评论」，比报错更误导。
        """
        code = root.get("code", root.get("ret", 0))
        try:
            code_int = int(code)
        except (TypeError, ValueError):
            code_int = 0
        message = str(root.get("message") or root.get("msg") or "")

        candidates = [root]
        d = root.get("data")
        if isinstance(d, dict):
            candidates.append(d)
            if isinstance(d.get("data"), dict):
                candidates.append(d["data"])

        for node in candidates:
            tree = parse_comments(node)
            if tree:
                return tree, node, code_int, message, True

        # 没有评论正文：只有当接口「明确给了评论字段或计数」时，才算确认 0 条
        for node in candidates:
            if not isinstance(node, dict):
                continue
            has_field = any(k in node for k in ("commentlist", "comments", "cmtnum"))
            if has_field and code_int in (0, 200):
                return [], node, code_int, message, True

        return [], candidates[-1] if candidates else root, code_int, message, False

    for host in MSGDETAIL_HOSTS:
        # 1) POST 表单：参数最全，能带出私密评论
        try:
            form = {
                "tid": tid,
                "uin": self_uin,
                "hostuin": target_qq,
                "t1_source": 1,
                "not_trunc_con": 1,
                "code_version": 1,
                "format": "json",
                "need_private_comment": 1,
                "pos": pos,
                "num": num,
                "qzreferrer": f"https://user.qzone.qq.com/{self_uin}",
                "g_tk": cli.gtk,
            }
            r = cli.post(host, data=form, params={"g_tk": cli.gtk},
                         referer=referer, tag="msgdetail_post")
            if r.status_code == 200:
                root = _unwrap_jsonp(r.text)
                tree, node, code_int, message, trustworthy = _extract(root)
                total = max(
                    _num(root, "cmtnum"),
                    _num(node, "cmtnum") if isinstance(node, dict) else 0,
                    len(tree),
                )
                if trustworthy and (tree or total == 0):
                    flat = flatten_comments(tree)
                    return {
                        "comments": flat,
                        "tree": tree,
                        "total": total,
                        "raw_count": len(flat),
                        "has_more": pos + len(flat) < total,
                        "pos": pos,
                    }
                if not trustworthy:
                    if code_int in DENY_CODES:
                        last_err = message or "登录态失效或没有访问权限"
                    else:
                        last_err = message or "接口没给出评论正文"
        except QzoneError as e:
            last_err = e.message
        except Exception as e:
            last_err = f"网络请求失败：{e}"

        # 2) GET jsonp：老接口实现只认这一种
        try:
            params = {
                "uin": self_uin,
                "hostuin": target_qq,
                "tid": tid,
                "format": "jsonp",
                "g_tk": cli.gtk,
                "callback": "_preloadCallback",
                "code_version": 1,
                "need_private_comment": 1,
                "pos": pos,
                "num": num,
            }
            r = cli.get(host, params=params, referer=referer, tag="msgdetail_get")
            if r.status_code == 200:
                root = _unwrap_jsonp(r.text)
                tree, node, code_int, message, trustworthy = _extract(root)
                total = max(
                    _num(root, "cmtnum"),
                    _num(node, "cmtnum") if isinstance(node, dict) else 0,
                    len(tree),
                )
                if trustworthy and (tree or total == 0):
                    flat = flatten_comments(tree)
                    return {
                        "comments": flat,
                        "tree": tree,
                        "total": total,
                        "raw_count": len(flat),
                        "has_more": pos + len(flat) < total,
                        "pos": pos,
                    }
                if not trustworthy and not last_err:
                    last_err = message or "接口没给出评论正文"
        except Exception:
            pass

    raise QzoneError(
        last_err or "接口没有返回评论内容，这条可能设了评论权限",
        "msgdetail failed",
    )


def fetch_likes(target_qq, tid, cookie, num=50, timeout=15, client=None):
    """点赞列表。拿不到就返回空列表，不算错误。"""
    cli = client or Client(cookie, timeout)
    if not cli.ok():
        return []
    url = ("https://user.qzone.qq.com/proxy/domain/taotao.qq.com"
           "/cgi-bin/emotion_cgi_likelist_v6")
    params = {
        "uin": cli.uin or target_qq,
        "hostuin": target_qq,
        "tid": tid,
        "num": num,
        "g_tk": cli.gtk,
        "format": "jsonp",
        "callback": "_preloadCallback",
    }
    try:
        r = cli.get(url, params=params, referer=_referer(target_qq, tid), tag="likelist")
        if r.status_code != 200:
            return []
        data = _unwrap_jsonp(r.text)
        node = data.get("data") if isinstance(data.get("data"), dict) else data
        arr = _pick(node, "likelist", "list", default=[]) or []
        out = []
        for it in arr:
            if isinstance(it, dict):
                nm = str(_pick(it, "name", "nickname", default="") or "").strip()
                if nm:
                    out.append({"name": nm, "uin": str(_pick(it, "uin", default="") or "")})
        return out
    except Exception:
        return []


# ---------------------------------------------------------------------------
# 权限探测矩阵
# ---------------------------------------------------------------------------
def probe_target(target_qq, cookie, timeout=15):
    """探测「这个账号能不能读这个目标」，逐项返回结果。

    返回 {
      moods: bool, comments: bool, album: bool, board: bool, profile: bool,
      nickname: str, code, message, hint, strategy, trace: [...]
    }
    """
    report = {
        "moods": False,
        "album": False,
        "board": False,
        "profile": False,
        "nickname": "",
        "code": None,
        "message": "",
        "hint": "",
        "strategy": "",
        "album_note": "",
        "board_note": "",
        "profile_note": "",
        "probed_at": datetime.now().astimezone().isoformat(timespec="seconds"),
        "trace": [],
    }

    try:
        cli = Client(cookie, timeout)
    except Exception as e:
        report["hint"] = f"Cookie 解析失败：{e}"
        return report

    if not cli.ok():
        report["hint"] = "Cookie 里没有 skey，请重新登录"
        return report

    # 1) 标准路径
    try:
        posts, nickname, meta = fetch_moods(target_qq, cookie, num=5, timeout=timeout, client=cli)
        report["moods"] = True
        report["nickname"] = nickname or report["nickname"]
        report["code"] = meta.get("code")
        report["strategy"] = "msglist_v6/uin=target"
    except QzoneError as e:
        report["message"] = e.message
        report["hint"] = e.message
        # 2) 换 uin=self & hostuin=target 再试一次
        try:
            posts, nickname, meta = fetch_moods(
                target_qq, cookie, num=5, timeout=timeout, client=cli, uin_mode="self"
            )
            report["moods"] = True
            report["nickname"] = nickname or report["nickname"]
            report["code"] = meta.get("code")
            report["strategy"] = "msglist_v6/uin=self&hostuin=target"
            report["hint"] = ""
        except QzoneError as e2:
            report["message"] = e2.message
            report["hint"] = e2.message

    # 3) 其它模块：说说锁了，这些不一定锁
    self_uin = cli.uin or target_qq

    # 相册：uin 必须是登录账号，hostUin 才是目标；appid/source/plat 不能省
    try:
        params = {
            "g_tk": cli.gtk,
            "t": int(time.time() * 1000),
            "callback": "_preloadCallback",
            "callbackFun": "shine",
            "hostUin": target_qq,
            "uin": self_uin,
            "appid": 4,
            "inCharset": "utf-8",
            "outCharset": "utf-8",
            "source": "qzone",
            "plat": "qzone",
            "format": "jsonp",
            "notice": 0,
            "filter": 1,
            "handset": 4,
            "pageNumModeSort": 40,
            "pageNumModeClass": 15,
            "needUserInfo": 1,
            "idcNum": 4,
            "mode": 2,
            "pageStart": 0,
            "pageNum": 10,
        }
        r = cli.get(PHOTO_HOST, params=params, referer=_referer(target_qq), tag="album")
        if r.status_code == 200:
            d = _unwrap_jsonp(r.text)
            node = d.get("data") if isinstance(d.get("data"), dict) else d
            # code 正常、且返回了相册结构就算能打开；没有相册不等于没权限
            node_ok = isinstance(node, dict) and any(
                k in node for k in ("albumlist", "albums", "total", "albumCount", "nickname")
            )
            ok = _api_ok(d) and node_ok
            report["album"] = ok
            if not ok:
                report["album_note"] = _probe_note(d)
            if not report["nickname"]:
                report["nickname"] = str(_pick(node, "nickname", "name", default="") or "")
    except Exception as e:
        report["album_note"] = str(e)[:120]

    # 留言板：uin=登录账号，hostUin=目标，字段是 commentList
    try:
        params = {
            "uin": self_uin,
            "hostUin": target_qq,
            "start": 0,
            "num": 5,
            "format": "jsonp",
            "callback": "_preloadCallback",
            "inCharset": "utf-8",
            "outCharset": "utf-8",
            "ref": "qzone",
            "g_tk": cli.gtk,
            "hostword": 0,
            "iNotice": 0,
        }
        r = cli.get(BOARD_HOST, params=params, referer=_referer(target_qq), tag="board")
        if r.status_code == 200:
            d = _unwrap_jsonp(r.text)
            node = d.get("data") if isinstance(d.get("data"), dict) else d
            node_ok = isinstance(node, dict) and any(
                k in node for k in ("commentList", "items", "total", "authorInfo", "nickname")
            )
            ok = _api_ok(d) and node_ok
            report["board"] = ok
            if not ok:
                report["board_note"] = _probe_note(d)
            if not report["nickname"]:
                author = node.get("authorInfo") if isinstance(node, dict) else None
                if isinstance(author, dict):
                    report["nickname"] = str(
                        _pick(author, "nickname", "nick", default="") or ""
                    )
    except Exception as e:
        report["board_note"] = str(e)[:120]

    # 个人档：uin=目标，vuin=登录账号，fupdate=1
    try:
        params = {
            "uin": target_qq,
            "vuin": self_uin,
            "fupdate": 1,
            "g_tk": cli.gtk,
            "format": "jsonp",
            "callback": "_preloadCallback",
        }
        r = cli.get(PROFILE_HOST, params=params, referer=_referer(target_qq), tag="profile")
        if r.status_code == 200:
            d = _unwrap_jsonp(r.text)
            node = d.get("data") if isinstance(d.get("data"), dict) else d
            nm = str(_pick(node, "nickname", "name", default="") or "")
            ok = _api_ok(d) and bool(nm or (isinstance(node, dict) and node.get("uin")))
            report["profile"] = ok
            if not ok:
                report["profile_note"] = _probe_note(d)
            if nm and not report["nickname"]:
                report["nickname"] = nm
    except Exception as e:
        report["profile_note"] = str(e)[:120]

    # 4) 组织人话
    if report["moods"]:
        report["hint"] = ""
    else:
        bits = []
        if report["album"]:
            bits.append("相册是开的")
        if report["board"]:
            bits.append("留言板是开的")
        if report["profile"]:
            bits.append("个人档能读")
        tail = ("（" + "、".join(bits) + "，说说被单独锁了）") if bits else ""
        report["hint"] = (
            "说说读不到：对方把说说设成了「仅好友可见」或更严，服务端按登录账号判定，"
            "换一个是他好友的账号就能读到。" + tail
        )

    report["trace"] = cli.trace[-12:]
    return report


# ---------------------------------------------------------------------------
# 演示数据
# ---------------------------------------------------------------------------
def demo_posts(target_qq="100000000"):
    """演示数据：只在没有配置 Cookie 时用于展示界面，不写入存储文件。"""
    now = datetime.now().astimezone()

    def ago(**kw):
        from datetime import timedelta

        return (now - timedelta(**kw)).isoformat(timespec="seconds")

    return [
        {
            "id": "demo-3",
            "is_new": True,
            "text": "有人昨天说十一点一定睡，结果一点半还在给我发「你睡了吗」。",
            "created_at": ago(hours=3),
            "images": [],
            "comments": [
                {"name": "阿哲", "text": "哈哈哈哈这不就是她", "at": ago(hours=2), "depth": 0},
                {"name": "小满", "text": "回复 阿哲：笑死，抓包现场", "at": ago(hours=1), "depth": 1},
            ],
            "comment_count": 2,
            "like_count": 14,
            "forward_count": 0,
            "repost": None,
            "url": f"https://user.qzone.qq.com/{target_qq}",
            "source": "demo",
        },
        {
            "id": "demo-2",
            "text": "今天路过那家店，还是点了你爱吃的那款。坐下来才发现对面没人，",
            "created_at": ago(days=1, hours=2),
            "images": [],
            "comments": [],
            "comment_count": 0,
            "like_count": 9,
            "forward_count": 0,
            "repost": None,
            "url": f"https://user.qzone.qq.com/{target_qq}",
            "source": "demo",
        },
        {
            "id": "demo-1",
            "text": "翻相册翻到凌晨。原来不知不觉存了这么多乱七八糟的截图，全是你说过的话。",
            "created_at": ago(days=2, hours=5),
            "images": [],
            "comments": [{"name": "小满", "text": "这人恋爱脑犯了", "at": ago(days=2, hours=4), "depth": 0}],
            "comment_count": 1,
            "like_count": 22,
            "forward_count": 0,
            "repost": None,
            "url": f"https://user.qzone.qq.com/{target_qq}",
            "source": "demo",
        },
    ]
