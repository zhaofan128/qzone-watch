"""QzoneWatch · QQ 空间动态监控

本地运行的小服务：
  python3 app.py            启动网页界面（默认 http://127.0.0.1:8000）
  python3 app.py --once     只检查一次，配合系统计划任务使用

数据全部存在 data/state.json，不会上传到任何第三方。
"""

import argparse
import os
import sys
import threading
import time
from datetime import datetime
from pathlib import Path

from flask import Flask, jsonify, request, send_from_directory

import notifier
import qqzone
from storage import Store

BASE_DIR = Path(__file__).resolve().parent
DATA_FILE = BASE_DIR / "data" / "state.json"

app = Flask(__name__, static_folder=str(BASE_DIR / "static"), static_url_path="/static")
app.config["JSON_AS_ASCII"] = False

store = Store(DATA_FILE)


# --------------------------------------------------------------------------
# 监控器
# --------------------------------------------------------------------------
class Monitor:
    def __init__(self, store):
        self.store = store
        self._thread = None
        self._stop = threading.Event()
        self._check_lock = threading.Lock()
        self.next_run = 0.0
        self.running = False

    # ---------- 单次检查 ----------
    def check_once(self, reason="auto"):
        with self._check_lock:
            cfg = self.store.get_config()
            target = str(cfg.get("target_qq") or "").strip()

            if not target.isdigit():
                msg = "目标 QQ 号格式不对，应该是纯数字"
                self.store.set_check_result(False, msg)
                return {"ok": False, "error": msg, "new": []}

            if not cfg.get("cookie"):
                msg = "还没有配置登录 Cookie，无法读取空间"
                self.store.set_check_result(False, msg)
                return {"ok": False, "error": msg, "new": []}

            try:
                posts, nickname = qqzone.fetch_moods(target, cfg["cookie"])
            except qqzone.QzoneError as e:
                self.store.set_check_result(False, e.message)
                self.store.add_log("check", f"检查失败：{e.message}", ok=False)
                return {"ok": False, "error": e.message, "detail": e.detail, "new": []}
            except Exception as e:  # 兜底，避免线程死掉
                self.store.set_check_result(False, str(e))
                self.store.add_log("check", f"检查异常：{e}", ok=False)
                return {"ok": False, "error": f"未预期的错误：{e}", "new": []}

            baseline = not self.store.get_meta().get("baseline_done", False)
            # 第一次抓取只建基线，不把历史说说全当成新动态轰炸用户
            fresh = self.store.upsert_posts(posts, mark_new=not baseline)

            if nickname and nickname != cfg.get("nickname"):
                self.store.update_config({"nickname": nickname})
            if baseline:
                self.store.set_baseline_done(True)

            self.store.set_check_result(True, "")
            self.store.add_log(
                "check",
                f"检查完成，共 {len(posts)} 条"
                + ("（首次建立基线）" if baseline else f"，新增 {len(fresh)} 条"),
                ok=True,
            )

            if fresh and not baseline:
                self._push(fresh)

            return {
                "ok": True,
                "new": fresh,
                "count": len(posts),
                "baseline": baseline,
                "error": "",
            }

    def _push(self, fresh):
        cfg = self.store.get_config()
        url = (cfg.get("webhook_url") or "").strip()
        nickname = cfg.get("nickname") or ""
        target = cfg.get("target_qq")

        if not url:
            return
        for p in fresh[:5]:
            title = f"新动态 · {nickname or target}"
            body = notifier.format_post(target, p, nickname)
            ok, info = notifier.send(url, title, body, p.get("url", ""))
            self.store.add_log(
                "push",
                ("推送成功" if ok else f"推送失败：{info}") + f"（{p.get('created_at', '')[:16]}）",
                ok=ok,
            )

    # ---------- 循环 ----------
    def _loop(self):
        self.running = True
        while not self._stop.is_set():
            cfg = self.store.get_config()
            interval = max(5, int(cfg.get("interval_minutes") or 30)) * 60
            if time.time() >= self.next_run:
                if cfg.get("cookie") and not cfg.get("paused"):
                    self.check_once("auto")
                else:
                    self.next_run = time.time() + 60
                cfg = self.store.get_config()
                interval = max(5, int(cfg.get("interval_minutes") or 30)) * 60
                self.next_run = time.time() + interval
            self._stop.wait(5)

    def start(self):
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()
        cfg = self.store.get_config()
        self.next_run = time.time() + 15  # 启动后先跑一次
        self._thread = threading.Thread(target=self._loop, daemon=True, name="monitor")
        self._thread.start()

    def stop(self):
        self._stop.set()

    def countdown(self):
        if not self.store.get_config().get("cookie"):
            return None
        left = int(self.next_run - time.time())
        return max(0, left)

    def kick(self):
        """保存配置后重置倒计时，从完整间隔重新算。"""
        interval = max(5, int(self.store.get_config().get("interval_minutes") or 30)) * 60
        self.next_run = time.time() + interval


monitor = Monitor(store)


# --------------------------------------------------------------------------
# 工具
# --------------------------------------------------------------------------
def mask_cookie(c):
    if not c:
        return ""
    if len(c) <= 24:
        return "已配置（略）"
    return f"{c[:8]}……{c[-6:]}"


def public_config():
    cfg = store.get_config()
    out = dict(cfg)
    out["cookie"] = mask_cookie(cfg.get("cookie"))
    out["cookie_set"] = bool(cfg.get("cookie"))
    out["webhook_set"] = bool(cfg.get("webhook_url"))
    out["webhook_url"] = cfg.get("webhook_url") or ""
    return out


# --------------------------------------------------------------------------
# 路由
# --------------------------------------------------------------------------
@app.route("/")
def index():
    return send_from_directory(app.static_folder, "index.html")


@app.get("/api/status")
def api_status():
    cfg = store.get_config()
    meta = store.get_meta()
    return jsonify(
        {
            "ok": True,
            "demo": not bool(cfg.get("cookie")),
            "config": public_config(),
            "meta": meta,
            "next_check_in": monitor.countdown(),
            "now": datetime.now().astimezone().isoformat(timespec="seconds"),
            "logs": store.get_logs(12),
        }
    )


@app.post("/api/config")
def api_config():
    data = request.get_json(silent=True) or {}
    patch = {}
    for key in (
        "target_qq",
        "interval_minutes",
        "webhook_url",
        "notify_browser",
        "paused",
        "nickname",
    ):
        if key in data:
            patch[key] = data[key]

    cookie = (data.get("cookie") or "").strip()
    if cookie:
        # 简单校验，避免把整段请求头粘进来
        parsed = qqzone.parse_cookie(cookie)
        if not (parsed.get("skey") or parsed.get("p_skey")):
            return jsonify({"ok": False, "error": "这串 Cookie 里没有 skey / p_skey，复制得不完整"}), 400
        patch["cookie"] = cookie

    if data.get("clear_cookie"):
        patch["cookie"] = ""

    target = str(patch.get("target_qq", store.get_config().get("target_qq", "")))
    if not target.isdigit():
        return jsonify({"ok": False, "error": "QQ 号只能是数字"}), 400

    # 换了监控对象，旧缓存和基线都要清掉，否则会把别人的说说混在一起
    old_target = str(store.get_config().get("target_qq", ""))
    if patch.get("target_qq") and target != old_target:
        store.clear_posts()
        store.update_config({"nickname": ""})
        store.add_log("config", f"监控对象切换为 {target}，已清空旧缓存", ok=True)

    store.update_config(patch)
    monitor.kick()
    store.add_log("config", "配置已更新", ok=True)
    return jsonify({"ok": True, "config": public_config()})


@app.post("/api/check")
def api_check():
    res = monitor.check_once("manual")
    payload = {
        "ok": res.get("ok", False),
        "error": res.get("error", ""),
        "new_count": len(res.get("new") or []),
        "baseline": res.get("baseline", False),
        "count": res.get("count", 0),
    }
    return jsonify(payload)


@app.get("/api/posts")
def api_posts():
    limit = request.args.get("limit", type=int) or 100
    cfg = store.get_config()
    if not cfg.get("cookie"):
        return jsonify({"ok": True, "demo": True, "posts": qqzone.demo_posts(cfg.get("target_qq"))})
    return jsonify({"ok": True, "demo": False, "posts": store.get_posts(limit)})


@app.post("/api/posts/read")
def api_read():
    store.mark_all_read()
    return jsonify({"ok": True})


@app.post("/api/posts/clear")
def api_clear():
    store.clear_posts()
    store.add_log("config", "已清空本地缓存", ok=True)
    return jsonify({"ok": True})


@app.post("/api/push-test")
def api_push_test():
    cfg = store.get_config()
    url = (cfg.get("webhook_url") or "").strip()
    if not url:
        return jsonify({"ok": False, "error": "先填一个推送地址"}), 400
    title = "测试推送 · QzoneWatch"
    body = "如果你看到这条，说明推送通道是通的。之后有新的空间动态，会按这个格式发给你。"
    ok, info = notifier.send(url, title, body)
    store.add_log("push", "测试推送成功" if ok else f"测试推送失败：{info}", ok=ok)
    return jsonify({"ok": ok, "info": info, "channel": notifier.detect_channel(url)})


@app.get("/api/logs")
def api_logs():
    return jsonify({"ok": True, "logs": store.get_logs(50)})


@app.get("/health")
def health():
    return "ok"


# --------------------------------------------------------------------------
# 入口
# --------------------------------------------------------------------------
def run_once():
    cfg = store.get_config()
    if not cfg.get("cookie"):
        print("还没有配置 Cookie：请先在网页界面里填写，或直接编辑 data/state.json")
        sys.exit(2)
    res = monitor.check_once("cli")
    if res.get("ok"):
        print(f"检查完成：共 {res.get('count', 0)} 条，新增 {len(res.get('new') or [])} 条")
    else:
        print(f"检查失败：{res.get('error')}")
        sys.exit(1)


def main():
    parser = argparse.ArgumentParser(description="QQ 空间动态监控")
    parser.add_argument("--once", action="store_true", help="只检查一次后退出（用于计划任务）")
    parser.add_argument("--port", type=int, default=int(os.environ.get("PORT", 8000)))
    parser.add_argument("--host", default="127.0.0.1")
    args = parser.parse_args()

    if args.once:
        run_once()
        return

    monitor.start()
    print()
    print("  QzoneWatch · QQ 空间动态监控")
    print(f"  界面地址： http://127.0.0.1:{args.port}")
    print(f"  数据文件： {DATA_FILE}")
    print("  按 Ctrl+C 退出")
    print()
    app.run(host=args.host, port=args.port, debug=False, threaded=True, use_reloader=False)


if __name__ == "__main__":
    main()
