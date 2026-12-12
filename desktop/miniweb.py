"""极薄的 Web 框架兼容层。

项目原本要求 `pip install flask`，但 Android 版的卖点就是「纯原生、零依赖」，
桌面版装不上 pip 的环境（很多精简系统、公司电脑）就直接跑不起来。
这里用标准库实现 Flask 用到的那个子集：装了 flask 就用 flask，没装就用它。

支持：
  Flask(static_folder=..., static_url_path=...)
  @app.route / @app.get / @app.post / @app.delete，路径支持 <name> 占位
  jsonify(...)              —— 返回 (response, 400) 这种元组也认
  request.get_json(silent=True) / request.args.get(k, type=int)
  send_from_directory(dir, name)
  app.run(host, port, threaded=True, use_reloader=False, debug=False)
"""

from __future__ import annotations

import json
import mimetypes
import os
import re
import socketserver
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, HTTPServer

try:  # pragma: no cover
    from flask import Flask as _Flask  # noqa: F401

    HAVE_FLASK = True
except Exception:  # pragma: no cover
    _Flask = None
    HAVE_FLASK = False


class _Args:
    """request.args 的替身：支持 .get(k)、.get(k, type=int)、[]。"""

    def __init__(self, pairs):
        self._d = {}
        for k, v in pairs:
            self._d.setdefault(k, []).append(v)

    def get(self, key, default=None, type=None):
        vals = self._d.get(key)
        if not vals:
            return default
        raw = vals[-1]
        if type is None:
            return raw
        try:
            return type(raw)
        except (TypeError, ValueError):
            return default

    def __getitem__(self, key):
        return self._d[key][-1]

    def __contains__(self, key):
        return key in self._d

    def to_dict(self):
        return {k: v[-1] for k, v in self._d.items()}


class _Request:
    def __init__(self, method, path, query, headers, body):
        self.method = method
        self.path = path
        self.args = _Args(urllib.parse.parse_qsl(query, keep_blank_values=True))
        self.headers = headers
        self.data = body
        self._json = None
        self._json_parsed = False

    def get_json(self, silent=False, force=False):
        if self._json_parsed:
            return self._json
        self._json_parsed = True
        raw = (self.data or b"").decode("utf-8", "replace").strip()
        if not raw:
            self._json = None
            return None
        try:
            self._json = json.loads(raw)
        except Exception:
            if silent:
                self._json = None
            else:
                raise
        return self._json


class _Response:
    def __init__(self, body=b"", status=200, headers=None, content_type=None):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.body = body
        self.status = status
        self.headers = dict(headers or {})
        if content_type:
            self.headers["Content-Type"] = content_type


class _Json:
    def __init__(self, obj, status=200):
        self.obj = obj
        self.status = status


def jsonify(obj=None, **kwargs):
    if obj is None:
        obj = kwargs
    return _Json(obj)


def send_from_directory(directory, filename, **kwargs):
    safe = os.path.basename(filename)
    full = os.path.join(directory, safe)
    if not os.path.isfile(full):
        return _Response(b"Not Found", 404, content_type="text/plain; charset=utf-8")
    ctype = mimetypes.guess_type(full)[0] or "application/octet-stream"
    if ctype.startswith("text/") or ctype in ("application/javascript", "application/json"):
        ctype += "; charset=utf-8"
    with open(full, "rb") as f:
        data = f.read()
    return _Response(data, 200, content_type=ctype)


# 当前请求（线程本地，每个请求线程各有一份）
_local = threading.local()


class _RequestProxy:
    """模块级单例：`request.args` 这种写法要能直接取到当前请求的值。

    用 property 挂在类上是拿不到的（拿到的是 property 对象本身），
    所以这里做成一个实例，属性访问时才去线程本地取当前请求。
    """

    @staticmethod
    def _cur():
        return getattr(_local, "req", None) or _Request("GET", "/", "", {}, b"")

    def get_json(self, silent=False, force=False):
        return self._cur().get_json(silent=silent, force=force)

    def get(self, key, default=None, type=None):
        return self._cur().args.get(key, default, type)

    @property
    def args(self):
        return self._cur().args

    @property
    def method(self):
        return self._cur().method

    @property
    def path(self):
        return self._cur().path

    @property
    def headers(self):
        return self._cur().headers

    @property
    def data(self):
        return self._cur().data


request = _RequestProxy()


_PATTERN_CACHE = {}


def _compile(rule):
    """把 /api/targets/<qq> 编成正则，返回 (regex, 参数名列表)。"""
    if rule in _PATTERN_CACHE:
        return _PATTERN_CACHE[rule]
    names = []

    def repl(m):
        names.append(m.group(1))
        return r"(?P<" + m.group(1) + r">[^/]+)"

    pattern = re.sub(r"<(?:[a-zA-Z_]+:)?([a-zA-Z_][a-zA-Z0-9_]*)>", repl, rule)
    compiled = (re.compile("^" + pattern + "$"), names)
    _PATTERN_CACHE[rule] = compiled
    return compiled


class Flask:
    def __init__(self, import_name, static_folder=None, static_url_path="/static"):
        self.import_name = import_name
        self.static_folder = static_folder
        self.static_url_path = (static_url_path or "/static").rstrip("/")
        self.config = {}
        self.routes = []          # [(method, rule, view)]
        self.view_functions = {}

    # ---- 注册 ----
    def route(self, rule, methods=None):
        def deco(fn):
            for m in (methods or ["GET"]):
                self.routes.append((m.upper(), rule, fn))
            return fn

        return deco

    def get(self, rule):
        return self.route(rule, ["GET"])

    def post(self, rule):
        return self.route(rule, ["POST"])

    def delete(self, rule):
        return self.route(rule, ["DELETE"])

    def put(self, rule):
        return self.route(rule, ["PUT"])

    # ---- 分发 ----
    def _match(self, method, path):
        allowed = False
        for m, rule, fn in self.routes:
            regex, names = _compile(rule)
            hit = regex.match(path)
            if not hit:
                continue
            if m != method and not (method == "HEAD" and m == "GET"):
                allowed = True
                continue
            kwargs = {n: urllib.parse.unquote(hit.group(n)) for n in names}
            return fn, kwargs, False
        return None, {}, allowed

    def _dispatch(self, req):
        path = req.path
        # 静态资源
        if self.static_folder and path.startswith(self.static_url_path + "/"):
            name = path[len(self.static_url_path) + 1 :]
            return send_from_directory(self.static_folder, name)

        fn, kwargs, allowed = self._match(req.method, path)
        if fn is None:
            if allowed:
                return _Response(b"Method Not Allowed", 405,
                                 content_type="text/plain; charset=utf-8")
            return _Response(b"Not Found", 404, content_type="text/plain; charset=utf-8")

        result = fn(**kwargs)

        status = 200
        if isinstance(result, tuple):
            result, status = result[0], result[1]

        if isinstance(result, _Json):
            body = json.dumps(result.obj, ensure_ascii=False).encode("utf-8")
            return _Response(body, status, content_type="application/json; charset=utf-8")
        if isinstance(result, _Response):
            result.status = status if status != 200 else result.status
            return result
        if isinstance(result, (dict, list)):
            body = json.dumps(result, ensure_ascii=False).encode("utf-8")
            return _Response(body, status, content_type="application/json; charset=utf-8")
        if isinstance(result, bytes):
            return _Response(result, status, content_type="text/html; charset=utf-8")
        return _Response(str(result), status, content_type="text/html; charset=utf-8")

    # ---- 运行 ----
    def run(self, host="127.0.0.1", port=8000, debug=False, threaded=True,
            use_reloader=False, **kwargs):
        application = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            server_version = "QzoneWatch"

            def log_message(self, fmt, *args):
                pass  # 别把每个请求都刷到终端

            def _handle(self):
                parsed = urllib.parse.urlsplit(self.path)
                length = int(self.headers.get("Content-Length") or 0)
                body = self.rfile.read(length) if length > 0 else b""
                req = _Request(self.command, parsed.path, parsed.query,
                               dict(self.headers), body)
                _local.req = req
                try:
                    resp = application._dispatch(req)
                except Exception as e:
                    import traceback

                    traceback.print_exc()
                    payload = json.dumps(
                        {"ok": False, "error": f"{type(e).__name__}: {e}"},
                        ensure_ascii=False,
                    ).encode("utf-8")
                    resp = _Response(payload, 500,
                                     content_type="application/json; charset=utf-8")
                try:
                    self.send_response(resp.status)
                    for k, v in resp.headers.items():
                        self.send_header(k, v)
                    self.send_header("Content-Length", str(len(resp.body)))
                    self.end_headers()
                    if self.command != "HEAD":
                        self.wfile.write(resp.body)
                except (BrokenPipeError, ConnectionResetError):
                    pass

            do_GET = _handle
            do_POST = _handle
            do_DELETE = _handle
            do_PUT = _handle
            do_HEAD = _handle

        class Server(socketserver.ThreadingMixIn, HTTPServer):
            daemon_threads = True
            allow_reuse_address = True

        httpd = Server((host, port), Handler)
        try:
            httpd.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            httpd.server_close()


def make_app(*args, **kwargs):
    """有 flask 用 flask，没有就用本模块的实现。"""
    if HAVE_FLASK:
        return _Flask(*args, **kwargs)
    return Flask(*args, **kwargs)
