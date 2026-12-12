"""推送通道：把新动态发到手机/微信/任意 webhook。

支持的地址会自动识别，直接粘贴完整 URL 即可：
- Server 酱  https://sctapi.ftqq.com/xxx.send
- Bark       https://api.day.app/xxxxx
- 企业微信机器人  https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=xxx
- 钉钉机器人   https://oapi.dingtalk.com/robot/send?access_token=xxx
- 飞书机器人   https://open.feishu.cn/open-apis/bot/v2/hook/xxx
- 其它任意地址：POST JSON {"title": ..., "content": ..., "link": ...}
"""

import json

import httpcompat

TIMEOUT = 12


def detect_channel(url):
    u = (url or "").lower()
    if "sctapi.ftqq.com" in u or "sc.ftqq.com" in u:
        return "serverchan"
    if "api.day.app" in u or "bark" in u:
        return "bark"
    if "qyapi.weixin.qq.com" in u:
        return "wecom"
    if "oapi.dingtalk.com" in u:
        return "dingtalk"
    if "open.feishu.cn" in u:
        return "feishu"
    if "pushplus" in u:
        return "pushplus"
    return "json"


def _post(url, **kwargs):
    session = httpcompat.new_session()
    payload = kwargs.pop("json", None)
    if payload is not None and not httpcompat.HAVE_REQUESTS:
        # 标准库那层没有 json= 这个参数，手动序列化
        kwargs["data"] = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        kwargs.setdefault("headers", {})
        kwargs["headers"] = dict(kwargs["headers"] or {})
        kwargs["headers"]["Content-Type"] = "application/json; charset=utf-8"
    elif payload is not None:
        kwargs["json"] = payload
    resp = session.post(url, timeout=TIMEOUT, **kwargs)
    text = (resp.text or "")[:200]
    if resp.status_code >= 400:
        raise RuntimeError(f"HTTP {resp.status_code}: {text}")
    try:
        data = resp.json()
    except Exception:
        return True, text or "ok"
    # 各家成功码不统一：企微/钉钉/飞书/Server酱用 0，Bark/pushplus 用 200
    code = data.get("errcode", data.get("code", 0))
    if code not in (0, "0", 200, "200", None):
        raise RuntimeError(f"返回错误：{data.get('errmsg') or data.get('message') or text}")
    return True, text or "ok"


def send(url, title, content, link=""):
    """发一条推送，返回 (是否成功, 说明)。"""
    if not url:
        return False, "没有配置推送地址"

    channel = detect_channel(url)
    full = content + (f"\n{link}" if link else "")

    try:
        if channel == "serverchan":
            return _post(url, data={"title": title, "desp": full})

        if channel == "bark":
            base = url.rstrip("/")
            payload = {"title": title, "body": content, "group": "QQ空间监控"}
            if link:
                payload["url"] = link
            return _post(base, json=payload)

        if channel == "wecom":
            md = f"**{title}**\n{full}"
            return _post(url, json={"msgtype": "markdown", "markdown": {"content": md}})

        if channel == "dingtalk":
            return _post(
                url,
                json={
                    "msgtype": "markdown",
                    "markdown": {"title": title, "text": f"**{title}**\n\n{full}"},
                },
            )

        if channel == "feishu":
            return _post(
                url,
                json={"msg_type": "text", "content": {"text": f"{title}\n{full}"}},
            )

        if channel == "pushplus":
            return _post(
                url,
                json={"title": title, "content": full, "template": "txt"},
            )

        # 通用 JSON webhook
        return _post(url, json={"title": title, "content": content, "link": link})

    except Exception as e:
        if httpcompat.is_request_error(e):
            return False, f"网络错误：{e}"
        return False, str(e)


def format_post(qq, post, nickname=""):
    """把一条动态排成推送正文。"""
    when = (post.get("created_at") or "").replace("T", " ")[:16]
    who = nickname or f"QQ {qq}"
    lines = [f"【新动态】{who}", when, ""]
    text = (post.get("text") or "").strip()
    lines.append(text if text else "（只发了图片，没有文字）")
    if post.get("images"):
        lines.append("")
        lines.append(f"附图 {len(post['images'])} 张")
    if post.get("repost"):
        lines.append("")
        lines.append(f"转发自 {post['repost'].get('name') or ''}：{post['repost'].get('text') or ''}")
    return "\n".join(lines)
