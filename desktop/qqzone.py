"""QQ 空间说说列表抓取。

说明：
- 只能读取「当前 Cookie 所属账号有权看到」的内容，不做任何越权尝试。
- 官方没有开放接口，这里用的是空间网页端自己调用的列表接口，属于半公开接口，
  字段或地址随时可能变，所以做了多域名回退 + 容错解析。
"""

import json
import re
import time
from datetime import datetime, timedelta

import requests

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)

# 同一个接口的多个入口，按顺序尝试
ENDPOINTS = [
    "https://user.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
    "https://h5.qzone.qq.com/proxy/domain/taotao.qq.com/cgi-bin/emotion_cgi_msglist_v6",
]

JSONP_RE = re.compile(r"^[\s\w$.]*\((.*)\)[\s;]*$", re.S)


class QzoneError(Exception):
    """抓取失败，message 直接展示给用户。"""

    def __init__(self, message, detail=""):
        super().__init__(message)
        self.message = message
        self.detail = detail


def parse_cookie(raw):
    """把浏览器复制的一整串 Cookie 解析成字典。"""
    cookies = {}
    if not raw:
        return cookies
    text = raw.replace("\r", ";").replace("\n", ";")
    # 允许用户直接粘贴 "Cookie: xxx=yyy; ..." 这种形式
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


def hash33(text):
    """QQ 空间 g_tk 算法：hash33，对 skey 做 33 进制滚动哈希。"""
    h = 5381
    for ch in text or "":
        h += (h << 5) + ord(ch)
    return h & 0x7FFFFFFF


def _unwrap_jsonp(text):
    text = (text or "").strip()
    if not text:
        raise QzoneError("接口返回为空", "empty body")
    if text[0] in "{[":
        return json.loads(text)
    m = JSONP_RE.match(text)
    if m:
        return json.loads(m.group(1))
    # 兜底：截取第一个 { 到最后一个 }
    i, j = text.find("{"), text.rfind("}")
    if i >= 0 and j > i:
        return json.loads(text[i : j + 1])
    raise QzoneError("返回内容无法解析，接口可能已变更", text[:300])


def _pick(d, *keys, default=None):
    for k in keys:
        if isinstance(d, dict) and d.get(k) not in (None, "", []):
            return d[k]
    return default


def _ts_to_iso(ts):
    try:
        ts = int(ts)
    except Exception:
        return ""
    if ts <= 0:
        return ""
    return datetime.fromtimestamp(ts).astimezone().isoformat(timespec="seconds")


def _normalize(item, target_qq):
    """把空间接口返回的一条说说，转成前端好用的结构。"""
    tid = str(_pick(item, "tid", "id", default=""))
    content = _pick(item, "content", "summary", default="") or ""
    content = _html_unescape(str(content))

    images = []
    pics = _pick(item, "pic", "pics", default=[]) or []
    if isinstance(pics, list):
        for p in pics:
            if not isinstance(p, dict):
                continue
            # 优先用大图，其次中图
            url = (
                _pick(p, "url3", "url2", "url1", "url", "pic_id")
                or ""
            )
            if not url:
                continue
            if not str(url).startswith("http"):
                continue
            images.append(
                {
                    "url": url,
                    "thumb": _pick(p, "url1", "url2", default=url) or url,
                    "is_video": bool(int(p.get("is_video") or 0)),
                }
            )

    comments = []
    for c in (_pick(item, "commentlist", "comments", default=[]) or []):
        if not isinstance(c, dict):
            continue
        ctext = _html_unescape(str(_pick(c, "content", default="") or ""))
        if not ctext:
            continue
        comments.append(
            {
                "name": _pick(c, "name", "nickname", default="好友"),
                "text": ctext,
                "at": _ts_to_iso(_pick(c, "createTime", "create_time", default=0)),
            }
        )

    # 转发/引用内容
    rt = _pick(item, "rt_con", "rtcon", default=None)
    repost = None
    if isinstance(rt, dict) and rt.get("content"):
        repost = {
            "name": _pick(rt, "name", "nickname", default=""),
            "text": _html_unescape(str(rt["content"])),
        }

    created_ts = _pick(item, "created_time", "createTime", "create_time", default=0)
    created_at = _ts_to_iso(created_ts)
    if not created_at:
        created_at = datetime.now().astimezone().isoformat(timespec="seconds")

    return {
        "id": tid,
        "text": content,
        "created_at": created_at,
        "created_ts": int(created_ts or 0),
        "images": images,
        "comments": comments,
        "comment_count": int(_pick(item, "cmtnum", "comment_count", default=len(comments)) or 0),
        "like_count": int(_pick(item, "likenum", "like_count", default=0) or 0),
        "forward_count": int(_pick(item, "fwdnum", "forward_count", default=0) or 0),
        "repost": repost,
        "url": f"https://user.qzone.qq.com/{target_qq}/mood/{tid}" if tid else f"https://user.qzone.qq.com/{target_qq}",
        "source": "qzone",
    }


def _html_unescape(s):
    if not s:
        return s
    try:
        from html import unescape

        return unescape(s)
    except Exception:
        return s


def fetch_moods(target_qq, cookie_raw, num=30, timeout=15):
    """拉取目标 QQ 的说说列表，返回 (posts, nickname)。

    失败抛 QzoneError，message 是给用户看的中文提示。
    """
    cookies = parse_cookie(cookie_raw)
    if not cookies:
        raise QzoneError("还没有填写 Cookie", "cookie empty")

    skey = cookies.get("p_skey") or cookies.get("skey") or cookies.get("p_skey_')") or ""
    if not skey:
        raise QzoneError(
            "Cookie 里找不到 skey / p_skey，登录态无效，请重新复制",
            "no skey in cookie",
        )
    gtk = hash33(skey)

    last_err = None
    for url in ENDPOINTS:
        params = {
            "uin": str(target_qq),
            "ftype": 0,
            "sort": 0,
            "pos": 0,
            "num": num,
            "replynum": 20,
            "g_tk": gtk,
            "callback": "_preloadCallback",
            "code_version": 1,
            "format": "jsonp",
            "need_private_comment": 1,
        }
        headers = {
            "User-Agent": UA,
            "Referer": f"https://user.qzone.qq.com/{target_qq}",
            "Origin": "https://user.qzone.qq.com",
            "Accept": "*/*",
            "Accept-Language": "zh-CN,zh;q=0.9",
        }
        try:
            resp = requests.get(
                url,
                params=params,
                headers=headers,
                cookies=cookies,
                timeout=timeout,
                allow_redirects=True,
            )
        except requests.RequestException as e:
            last_err = QzoneError("网络请求失败，请检查本机网络或代理", str(e))
            continue

        if resp.status_code != 200:
            last_err = QzoneError(
                f"接口返回 HTTP {resp.status_code}，可能被风控限制了，稍后再试",
                resp.text[:300],
            )
            continue

        try:
            data = _unwrap_jsonp(resp.text)
        except QzoneError as e:
            last_err = e
            continue
        except Exception as e:
            last_err = QzoneError("接口返回格式异常，可能已改版", str(e))
            continue

        code = data.get("code", data.get("ret", 0))
        message = data.get("message") or data.get("msg") or ""
        msglist = data.get("msglist") or data.get("data") or []

        if code not in (0, None) and not msglist:
            if code in (-3000, -10000, 10000, -4001):
                raise QzoneError(
                    "登录态失效或没有访问权限。请重新从浏览器复制最新 Cookie；"
                    "如果该账号设置了「仅好友可见」，用于登录的账号必须是它的好友。",
                    f"code={code} {message}",
                )
            last_err = QzoneError(f"接口返回错误：{message or code}", str(data)[:300])
            continue

        if not isinstance(msglist, list):
            last_err = QzoneError("没有解析到说说列表，接口可能已变更", str(data)[:300])
            continue

        # 昵称可能在返回里
        nickname = ""
        for key in ("nickname", "name", "hostname"):
            if data.get(key):
                nickname = str(data[key])
                break

        posts = []
        for item in msglist:
            if not isinstance(item, dict):
                continue
            p = _normalize(item, target_qq)
            if p["id"]:
                posts.append(p)

        return posts, nickname

    raise last_err or QzoneError("抓取失败，原因未知")


def demo_posts(target_qq="100000000"):
    """演示数据：只在没有配置 Cookie 时用于展示界面，不写入存储文件。"""
    now = datetime.now().astimezone()

    def ago(**kw):
        return (now - timedelta(**kw)).isoformat(timespec="seconds")

    return [
        {
            "id": "demo-3",
            "is_new": True,
            "text": "有人昨天说十一点一定睡，结果一点半还在给我发「你睡了吗」。",
            "created_at": ago(hours=3),
            "images": [],
            "comments": [
                {"name": "阿哲", "text": "哈哈哈哈这不就是她", "at": ago(hours=2)},
                {"name": "小满", "text": "笑死，抓包现场", "at": ago(hours=1)},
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
            "comments": [{"name": "小满", "text": "这人恋爱脑犯了", "at": ago(days=2, hours=4)}],
            "comment_count": 1,
            "like_count": 22,
            "forward_count": 0,
            "repost": None,
            "url": f"https://user.qzone.qq.com/{target_qq}",
            "source": "demo",
        },
    ]
