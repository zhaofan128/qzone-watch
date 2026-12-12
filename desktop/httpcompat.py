"""HTTP 兼容层。

优先用 requests（有就用，连接复用、Cookie 处理更省心）；
没装 requests 时回退到标准库 urllib，保证 `python3 app.py` 在任何机器上都能直接跑起来，
不用先 pip install 一堆东西。

只实现本项目用到的部分：Session.get / Session.post、cookies 字典、status_code、text。
"""

from __future__ import annotations

import gzip
import io
import json
import urllib.error
import urllib.parse
import urllib.request

try:  # pragma: no cover - 取决于运行环境
    import requests as _requests

    HAVE_REQUESTS = True
except Exception:  # pragma: no cover
    _requests = None
    HAVE_REQUESTS = False


class RequestException(Exception):
    pass


class _Response:
    def __init__(self, status_code, text, headers=None, url=""):
        self.status_code = status_code
        self.text = text
        self.headers = headers or {}
        self.url = url

    def json(self):
        return json.loads(self.text)

    def __repr__(self):
        return f"<Response {self.status_code} {len(self.text)}b>"


class _StdlibSession:
    """requests.Session 的最小替代。"""

    def __init__(self):
        self.headers = {}
        self.cookies = {}
        self._opener = urllib.request.build_opener()

    # ---- 内部 ----
    def _cookie_header(self):
        if not self.cookies:
            return ""
        return "; ".join(f"{k}={v}" for k, v in self.cookies.items())

    def _absorb(self, resp):
        """把响应的 Set-Cookie 收进 self.cookies，保持会话连续。"""
        try:
            raw = resp.headers.get_all("Set-Cookie") or []
        except Exception:
            raw = []
        for line in raw:
            first = line.split(";", 1)[0]
            if "=" in first:
                k, v = first.split("=", 1)
                k, v = k.strip(), v.strip()
                if k:
                    self.cookies[k] = v

    def _do(self, method, url, params=None, data=None, headers=None, timeout=15):
        if params:
            qs = urllib.parse.urlencode(params, doseq=True)
            url = url + ("&" if "?" in url else "?") + qs

        body = None
        hdrs = dict(self.headers)
        if headers:
            hdrs.update({k: v for k, v in headers.items() if v is not None})

        if data is not None:
            if isinstance(data, dict):
                body = urllib.parse.urlencode(data, doseq=True).encode("utf-8")
                hdrs.setdefault(
                    "Content-Type", "application/x-www-form-urlencoded; charset=UTF-8"
                )
            elif isinstance(data, str):
                body = data.encode("utf-8")
            else:
                body = data

        ck = self._cookie_header()
        if ck:
            hdrs["Cookie"] = ck
        hdrs.setdefault("Accept-Encoding", "gzip, deflate")

        req = urllib.request.Request(url, data=body, headers=hdrs, method=method)

        try:
            with self._opener.open(req, timeout=timeout) as resp:
                self._absorb(resp)
                raw = resp.read()
                enc = (resp.headers.get("Content-Encoding") or "").lower()
                if "gzip" in enc:
                    try:
                        raw = gzip.decompress(raw)
                    except Exception:
                        pass
                text = _decode(raw, resp.headers.get("Content-Type", ""))
                return _Response(resp.status, text, dict(resp.headers), url)
        except urllib.error.HTTPError as e:
            self._absorb(e)
            try:
                raw = e.read()
            except Exception:
                raw = b""
            enc = (e.headers.get("Content-Encoding") or "").lower() if e.headers else ""
            if "gzip" in enc:
                try:
                    raw = gzip.decompress(raw)
                except Exception:
                    pass
            # HTTPError 也带响应体，接口把错误写在 body 里，必须回传
            return _Response(e.code, _decode(raw, ""), dict(e.headers or {}), url)
        except urllib.error.URLError as e:
            raise RequestException(str(e.reason if hasattr(e, "reason") else e))
        except Exception as e:
            raise RequestException(str(e))

    def get(self, url, params=None, headers=None, timeout=15, allow_redirects=True):
        return self._do("GET", url, params=params, headers=headers, timeout=timeout)

    def post(self, url, data=None, params=None, headers=None, timeout=15,
             allow_redirects=True):
        return self._do("POST", url, params=params, data=data, headers=headers,
                        timeout=timeout)

    def close(self):
        try:
            self._opener.close()
        except Exception:
            pass


def _decode(raw, content_type):
    charset = "utf-8"
    low = (content_type or "").lower()
    if "charset=" in low:
        charset = low.split("charset=", 1)[1].split(";")[0].strip() or "utf-8"
    for enc in (charset, "utf-8", "gb18030", "latin-1"):
        try:
            return raw.decode(enc, "replace")
        except Exception:
            continue
    return str(raw)


def new_session():
    """返回一个 requests.Session 或等价对象。"""
    if HAVE_REQUESTS:
        return _requests.Session()
    return _StdlibSession()


def is_request_error(exc):
    """判断异常是不是网络层错误（两种实现都认）。"""
    if HAVE_REQUESTS and isinstance(exc, _requests.RequestException):
        return True
    return isinstance(exc, (RequestException, OSError, urllib.error.URLError))
