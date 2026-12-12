"""QzoneWatch · QQ 空间动态监控（v2）

本地运行的小服务：
  python3 app.py            启动网页界面（默认 http://127.0.0.1:8000）
  python3 app.py --once     只检查一次，配合系统计划任务使用
  python3 app.py --probe 123456   命令行探测某个目标能不能读

数据全部存在 data/state.json，不会上传到任何第三方。

v2 的三件事：
  1. 账号池：多个 QQ 账号各存各的 Cookie，可分别启用/停用。
  2. 对象绑定：每个监控对象可以指定用哪个账号去读；不指定就自动挑能读到的那一个。
  3. 评论内联：说说的评论直接在本地界面里展开，支持楼中楼回复和分页，不用跳网页。
"""

import argparse
import os
import sys
import threading
import time
from datetime import datetime
from pathlib import Path

import miniweb
from miniweb import jsonify, request, send_from_directory

import notifier
import qqzone
from storage import Store

BASE_DIR = Path(__file__).resolve().parent
DATA_FILE = BASE_DIR / "data" / "state.json"

app = miniweb.make_app(
    __name__, static_folder=str(BASE_DIR / "static"), static_url_path="/static"
)
try:
    app.config["JSON_AS_ASCII"] = False
except Exception:
    pass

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
        self.last_report = []          # 每个对象这一轮的结果

    # ---------------- 选账号 ----------------
    def _pick_accounts(self, target):
        """给一个对象排出「按顺序尝试」的账号列表。

        指定了 account_id 就用它打头；auto_fallback 打开时把它余下的账号也排上。
        """
        cfg = self.store.get_config()
        accounts = [a for a in self.store.accounts() if a.get("enabled", True) and a.get("cookie")]
        if not accounts:
            return []

        want = str(target.get("account_id") or "")
        chosen = None
        rest = []
        for a in accounts:
            if want and a.get("id") == want:
                chosen = a
            else:
                rest.append(a)

        if chosen is None:
            return accounts if cfg.get("auto_fallback", True) else accounts[:1]
        if not cfg.get("auto_fallback", True):
            return [chosen]
        return [chosen] + rest

    # ---------------- 单对象检查 ----------------
    def check_target(self, target):
        qq = target.get("qq")
        candidates = self._pick_accounts(target)

        if not candidates:
            msg = "还没有可用的账号，先在「账号」里添加一个 Cookie"
            self.store.set_target_result(qq, False, msg)
            self.store.add_log("check", f"{qq}：{msg}", ok=False)
            return {"qq": qq, "ok": False, "error": msg, "new": 0}

        errors = []
        for acc in candidates:
            try:
                posts, nickname, meta = qqzone.fetch_moods(qq, acc["cookie"])
            except qqzone.QzoneError as e:
                errors.append((acc, e.message))
                self.store.set_account_result(acc["id"], False, e.message)
                continue
            except Exception as e:
                errors.append((acc, f"未预期的错误：{e}"))
                continue

            # 成功：记下是哪个账号读到的
            self.store.set_account_result(acc["id"], True, "")
            strategy = meta.get("strategy") or f"msglist/uin={meta.get('uin_mode', 'target')}"
            if nickname:
                self.store.update_target(qq, {"nickname": nickname})

            baseline = not target.get("baseline_done", False)
            first_page = list(posts)
            backfill_posts = []
            # 老版本只拉过 30 条，升级后补一次历史；新对象在建基线时本来就补
            need_backfill = baseline or not target.get("backfill_v2", False)
            if need_backfill:
                backfill_ok = True
                mode = meta.get("uin_mode") or "target"
                for page in (1, 2):
                    try:
                        more, _, _ = qqzone.fetch_moods(
                            qq, acc["cookie"], num=30, pos=page * 30, uin_mode=mode
                        )
                    except Exception:
                        backfill_ok = False
                        break
                    if not more:
                        break
                    backfill_posts.extend(more)
                    if len(more) < 30:
                        break
                if backfill_ok:
                    self.store.update_target(qq, {"backfill_v2": True})

            # 第一页正常判新增；补回来的历史只入库，不标记未读、不发通知
            fresh = self.store.upsert_posts(qq, first_page, mark_new=not baseline)
            if backfill_posts:
                self.store.upsert_posts(qq, backfill_posts, mark_new=False)
            total_count = len(first_page) + len(backfill_posts)

            self.store.set_target_result(qq, True, "", nickname=nickname, strategy=strategy)
            if baseline:
                self.store.update_target(qq, {"baseline_done": True})
                self.store.add_log(
                    "check",
                    f"{nickname or qq}：首次读取完成，共 {total_count} 条（作为基线，不提醒）",
                    ok=True,
                )
            else:
                self.store.add_log(
                    "check",
                    f"{nickname or qq}：检查完成，共 {total_count} 条，新增 {len(fresh)} 条",
                    ok=True,
                )

            return {
                "qq": qq,
                "ok": True,
                "nickname": nickname,
                "new": fresh,
                "count": total_count,
                "baseline": baseline,
                "account_id": acc["id"],
                "account_label": acc.get("label") or acc.get("uin") or "账号",
                "strategy": strategy,
                "tried": [(a.get("label"), m) for a, m in errors],
            }

        # 全挂了：把最后一个错误留下，并附上「试过哪些账号」
        detail = "；".join(f"{a.get('label') or a.get('uin')}：{m}" for a, m in errors)
        last = errors[-1][1] if errors else "抓取失败"
        self.store.set_target_result(qq, False, last)
        self.store.add_log("check", f"{qq}：{last}", ok=False)
        return {
            "qq": qq,
            "ok": False,
            "error": last,
            "detail": detail,
            "new": 0,
            "tried": [(a.get("label"), m) for a, m in errors],
        }

    # ---------------- 全量检查 ----------------
    def check_once(self, reason="auto"):
        with self._check_lock:
            targets = [t for t in self.store.targets() if t.get("enabled", True)]
            if not targets:
                msg = "还没有添加监控对象"
                self.store.set_check_result(False, msg)
                return {"ok": False, "error": msg, "new": []}

            if not [a for a in self.store.accounts() if a.get("enabled", True) and a.get("cookie")]:
                msg = "还没有可用的账号，先在「账号」里添加 Cookie"
                self.store.set_check_result(False, msg)
                return {"ok": False, "error": msg, "new": []}

            results = []
            all_new = []
            ok_count = 0
            first_err = ""

            for t in targets:
                r = self.check_target(t)
                results.append(r)
                if r.get("ok"):
                    ok_count += 1
                    all_new.extend(r.get("new") or [])
                elif not first_err:
                    first_err = r.get("error", "")

            self.last_report = results
            ok_any = ok_count > 0
            self.store.set_check_result(ok_any, "" if ok_any else first_err)

            # 推送：一条一条发，最多 5 条，避免刷屏
            if all_new:
                self._push(all_new)

            return {
                "ok": ok_any,
                "error": "" if ok_any else first_err,
                "new": all_new,
                "count": sum(r.get("count", 0) for r in results if r.get("ok")),
                "targets": [
                    {
                        "qq": r.get("qq"),
                        "ok": r.get("ok", False),
                        "nickname": r.get("nickname", ""),
                        "new": len(r.get("new") or []),
                        "count": r.get("count", 0),
                        "baseline": r.get("baseline", False),
                        "error": r.get("error", ""),
                        "account_label": r.get("account_label", ""),
                        "strategy": r.get("strategy", ""),
                    }
                    for r in results
                ],
            }

    def _push(self, fresh):
        cfg = self.store.get_config()
        url = (cfg.get("webhook_url") or "").strip()
        if not url:
            return
        for p in fresh[:5]:
            who = p.get("target_nickname") or p.get("target_qq") or "对象"
            title = f"新动态 · {who}"
            body = notifier.format_post(p.get("target_qq"), p, who)
            ok, info = notifier.send(url, title, body, p.get("url", ""))
            self.store.add_log(
                "push",
                ("推送成功" if ok else f"推送失败：{info}")
                + f"（{p.get('created_at', '')[:16]}）",
                ok=ok,
            )

    # ---------------- 循环 ----------------
    def _loop(self):
        self.running = True
        while not self._stop.is_set():
            cfg = self.store.get_config()
            interval = max(5, int(cfg.get("interval_minutes") or 30)) * 60
            if time.time() >= self.next_run:
                if not cfg.get("paused"):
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
        self.next_run = time.time() + 15
        self._thread = threading.Thread(target=self._loop, daemon=True, name="monitor")
        self._thread.start()

    def stop(self):
        self._stop.set()

    def countdown(self):
        if self.store.get_config().get("paused"):
            return None
        if not self.store.accounts():
            return None
        left = int(self.next_run - time.time())
        return max(0, left)

    def kick(self):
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
        return "已保存（略）"
    return f"{c[:8]}……{c[-6:]}"


def public_config():
    cfg = store.get_config()
    out = dict(cfg)
    out["webhook_set"] = bool(cfg.get("webhook_url"))
    out["accounts"] = store.accounts(with_cookie=False)
    # counts() 会扫一遍所有动态；以前在每个对象里各调两次，
    # 对象一多，每 15 秒的状态轮询就要白扫几十遍。这里只算一次。
    per_target = store.counts()["per_target"]
    out["targets"] = [
        {
            "qq": t["qq"],
            "nickname": t.get("nickname", ""),
            "account_id": t.get("account_id", ""),
            "enabled": t.get("enabled", True),
            "note": t.get("note", ""),
            "baseline_done": t.get("baseline_done", False),
            "last_check": t.get("last_check", ""),
            "last_ok": t.get("last_ok"),
            "last_error": t.get("last_error", ""),
            "strategy": t.get("strategy", ""),
            "probe": t.get("probe"),
            "count_new": per_target.get(t["qq"], {}).get("new", 0),
            "count_all": per_target.get(t["qq"], {}).get("all", 0),
        }
        for t in store.targets()
    ]
    return out


def has_usable_account():
    return any(a.get("enabled", True) and a.get("cookie") for a in store.accounts())


# --------------------------------------------------------------------------
# 路由：页面
# --------------------------------------------------------------------------
@app.route("/")
def index():
    return send_from_directory(app.static_folder, "index.html")


@app.get("/health")
def health():
    return "ok"


# --------------------------------------------------------------------------
# 路由：状态
# --------------------------------------------------------------------------
@app.get("/api/status")
def api_status():
    meta = store.get_meta()
    return jsonify({
        "ok": True,
        "demo": not has_usable_account(),
        "config": public_config(),
        "meta": meta,
        "next_check_in": monitor.countdown(),
        "now": datetime.now().astimezone().isoformat(timespec="seconds"),
        "logs": store.get_logs(14),
        "report": [
            {k: v for k, v in r.items() if k != "new"} for r in monitor.last_report
        ],
    })


@app.post("/api/config")
def api_config():
    data = request.get_json(silent=True) or {}
    patch = {}
    for key in ("interval_minutes", "webhook_url", "notify_browser", "paused", "auto_fallback"):
        if key in data:
            patch[key] = data[key]

    if patch:
        store.update_config(patch)
        monitor.kick()
        store.add_log("config", "配置已更新", ok=True)
    return jsonify({"ok": True, "config": public_config()})


# --------------------------------------------------------------------------
# 路由：账号池
# --------------------------------------------------------------------------
@app.get("/api/accounts")
def api_accounts():
    return jsonify({"ok": True, "accounts": store.accounts(with_cookie=False)})


@app.post("/api/accounts")
def api_add_account():
    data = request.get_json(silent=True) or {}
    cookie = (data.get("cookie") or "").strip()
    if not cookie:
        return jsonify({"ok": False, "error": "先粘贴 Cookie"}), 400
    try:
        acc = store.add_account(
            cookie,
            label=data.get("label") or "",
            note=data.get("note") or "",
        )
    except ValueError as e:
        return jsonify({"ok": False, "error": str(e)}), 400

    store.add_log("account", f"已添加账号「{acc['label']}」", ok=True)
    return jsonify({"ok": True, "account": acc, "accounts": store.accounts(with_cookie=False)})


@app.post("/api/accounts/<account_id>")
def api_update_account(account_id):
    data = request.get_json(silent=True) or {}
    try:
        acc = store.update_account(account_id, data)
    except ValueError as e:
        return jsonify({"ok": False, "error": str(e)}), 400
    store.add_log("account", f"账号「{acc['label']}」已更新", ok=True)
    return jsonify({"ok": True, "account": acc, "accounts": store.accounts(with_cookie=False)})


@app.delete("/api/accounts/<account_id>")
def api_remove_account(account_id):
    acc = store.get_account(account_id, with_cookie=False)
    if not acc:
        return jsonify({"ok": False, "error": "账号不存在"}), 404
    store.remove_account(account_id)
    store.add_log("account", f"已移除账号「{acc.get('label')}」", ok=True)
    return jsonify({"ok": True, "accounts": store.accounts(with_cookie=False)})


@app.post("/api/accounts/<account_id>/test")
def api_test_account(account_id):
    acc = store.get_account(account_id)
    if not acc:
        return jsonify({"ok": False, "error": "账号不存在"}), 404
    targets = [t for t in store.targets() if t.get("enabled", True)]
    if not targets:
        return jsonify({"ok": False, "error": "还没有监控对象，先加一个再测"}), 400

    out = []
    for t in targets:
        try:
            posts, nickname, meta = qqzone.fetch_moods(t["qq"], acc["cookie"], num=5)
            out.append({
                "qq": t["qq"], "ok": True, "nickname": nickname,
                "count": len(posts), "strategy": meta.get("strategy", ""),
            })
        except qqzone.QzoneError as e:
            out.append({"qq": t["qq"], "ok": False, "error": e.message})
        except Exception as e:
            out.append({"qq": t["qq"], "ok": False, "error": str(e)})

    ok_any = any(o["ok"] for o in out)
    store.set_account_result(account_id, ok_any, "" if ok_any else out[0].get("error", ""))
    return jsonify({"ok": True, "results": out, "usable": ok_any})


# --------------------------------------------------------------------------
# 路由：监控对象
# --------------------------------------------------------------------------
@app.get("/api/targets")
def api_targets():
    return jsonify({"ok": True, "targets": public_config()["targets"]})


@app.post("/api/targets")
def api_add_target():
    data = request.get_json(silent=True) or {}
    qq = str(data.get("qq") or "").strip()
    try:
        t = store.add_target(
            qq,
            account_id=data.get("account_id") or "",
            note=data.get("note") or "",
        )
    except ValueError as e:
        return jsonify({"ok": False, "error": str(e)}), 400

    store.add_log("target", f"已添加监控对象 {qq}，等下一次检查建立基线", ok=True)
    return jsonify({"ok": True, "target": t, "targets": public_config()["targets"]})


@app.post("/api/targets/<qq>")
def api_update_target(qq):
    data = request.get_json(silent=True) or {}
    patch = {}
    for k in ("nickname", "note", "account_id", "enabled"):
        if k in data:
            patch[k] = data[k]
    try:
        t = store.update_target(qq, patch)
    except ValueError as e:
        return jsonify({"ok": False, "error": str(e)}), 400
    return jsonify({"ok": True, "target": t, "targets": public_config()["targets"]})


@app.delete("/api/targets/<qq>")
def api_remove_target(qq):
    if not store.get_target(qq):
        return jsonify({"ok": False, "error": "对象不存在"}), 404
    store.remove_target(qq)
    store.add_log("target", f"已移除监控对象 {qq}", ok=True)
    return jsonify({"ok": True, "targets": public_config()["targets"]})


@app.post("/api/targets/<qq>/probe")
def api_probe_target(qq):
    """探测这个对象到底能不能读，以及卡在哪一步。"""
    t = store.get_target(qq)
    if not t:
        return jsonify({"ok": False, "error": "对象不存在"}), 404

    accounts = [a for a in store.accounts() if a.get("enabled", True) and a.get("cookie")]
    if t.get("account_id"):
        acc = store.get_account(t["account_id"])
        if acc and acc.get("cookie"):
            accounts = [acc] + [a for a in accounts if a["id"] != acc["id"]]

    if not accounts:
        return jsonify({"ok": False, "error": "还没有可用账号"}), 400

    attempts = []
    best = None
    for acc in accounts:
        report = qqzone.probe_target(qq, acc["cookie"])
        report["account_id"] = acc["id"]
        report["account_label"] = acc.get("label") or acc.get("uin")
        attempts.append(report)
        store.set_account_result(acc["id"], report["moods"], report.get("hint", ""))
        if report["moods"]:
            best = report
            break

    chosen = best or attempts[0]
    store.update_target(qq, {
        "probe": {k: v for k, v in chosen.items() if k != "trace"},
        "nickname": chosen.get("nickname") or t.get("nickname", ""),
    })
    if chosen["moods"]:
        store.add_log("probe", f"{qq}：可读（账号 {chosen['account_label']}）", ok=True)
    else:
        store.add_log("probe", f"{qq}：读不到 · {chosen.get('hint', '')}", ok=False)

    return jsonify({
        "ok": True,
        "readable": bool(best),
        "report": chosen,
        "attempts": [
            {k: v for k, v in a.items() if k != "trace"} for a in attempts
        ],
    })


# --------------------------------------------------------------------------
# 路由：动态与评论
# --------------------------------------------------------------------------
@app.post("/api/check")
def api_check():
    res = monitor.check_once("manual")
    return jsonify({
        "ok": res.get("ok", False),
        "error": res.get("error", ""),
        "new_count": len(res.get("new") or []),
        "count": res.get("count", 0),
        "targets": res.get("targets", []),
    })


@app.get("/api/posts")
def api_posts():
    limit = request.args.get("limit", type=int) or 200
    qq = (request.args.get("qq") or "").strip()

    rev = store.posts_rev()
    if (request.args.get("rev") or "") == str(rev):
        return jsonify({"ok": True, "rev": rev, "changed": False})

    if not has_usable_account():
        return jsonify({
            "ok": True, "rev": rev, "changed": True, "demo": True,
            "posts": qqzone.demo_posts(qq or "100000000"),
        })

    if qq:
        posts = []
        t = store.get_target(qq)
        nick = (t or {}).get("nickname") or qq
        for p in store.posts_of(qq, limit):
            p = dict(p)
            p["target_qq"] = qq
            p["target_nickname"] = nick
            posts.append(p)
        return jsonify({"ok": True, "rev": rev, "changed": True, "demo": False, "posts": posts})

    return jsonify({"ok": True, "rev": rev, "changed": True, "demo": False,
                    "posts": store.all_posts(limit)})


@app.post("/api/comments")
def api_comments():
    """拉一条说说的完整评论。

    body: {qq, tid, pos?, num?}
    返回 {ok, comments: [...], total, has_more, pos, from_cache}
    """
    data = request.get_json(silent=True) or {}
    qq = str(data.get("qq") or "").strip()
    tid = str(data.get("tid") or "").strip()
    pos = int(data.get("pos") or 0)
    num = min(100, max(10, int(data.get("num") or 50)))

    if not tid:
        return jsonify({"ok": False, "error": "缺少动态 id"}), 400

    # 没给 qq 就在所有对象里找这条说说
    if not qq:
        for t in store.targets():
            if any(str(p.get("id")) == tid for p in store.posts_of(t["qq"])):
                qq = t["qq"]
                break
    if not qq:
        return jsonify({"ok": False, "error": "找不到这条动态属于哪个对象"}), 400

    target = store.get_target(qq) or {"qq": qq, "account_id": ""}

    # 第一页且缓存里已有全量评论，直接给缓存，不重复打接口
    if pos == 0:
        for p in store.posts_of(qq):
            if str(p.get("id")) == tid and p.get("comments_full"):
                return jsonify({
                    "ok": True,
                    "comments": p.get("comments") or [],
                    "total": p.get("comment_count") or len(p.get("comments") or []),
                    "has_more": False,
                    "pos": 0,
                    "from_cache": True,
                })

    candidates = monitor._pick_accounts(target)
    if not candidates:
        return jsonify({"ok": False, "error": "还没有可用账号"}), 400

    errors = []
    for acc in candidates:
        try:
            res = qqzone.fetch_comments(qq, tid, acc["cookie"], pos=pos, num=num)
        except qqzone.QzoneError as e:
            errors.append(e.message)
            continue
        except Exception as e:
            errors.append(str(e))
            continue

        if pos == 0:
            store.set_post_comments(qq, tid, res["comments"], total=res.get("total"),
                                    full=not res.get("has_more"))
        return jsonify({
            "ok": True,
            "comments": res["comments"],
            "total": res.get("total", len(res["comments"])),
            "has_more": res.get("has_more", False),
            "pos": pos,
            "from_cache": False,
            "account_label": acc.get("label") or acc.get("uin"),
        })

    return jsonify({
        "ok": False,
        "error": errors[-1] if errors else "接口没有返回评论内容",
        "tried": errors,
    }), 200


@app.post("/api/likes")
def api_likes():
    data = request.get_json(silent=True) or {}
    qq = str(data.get("qq") or "").strip()
    tid = str(data.get("tid") or "").strip()
    if not qq or not tid:
        return jsonify({"ok": False, "error": "缺少参数"}), 400
    target = store.get_target(qq) or {"qq": qq, "account_id": ""}
    for acc in monitor._pick_accounts(target):
        likes = qqzone.fetch_likes(qq, tid, acc["cookie"])
        if likes:
            return jsonify({"ok": True, "likes": likes})
    return jsonify({"ok": True, "likes": []})


@app.post("/api/posts/read")
def api_read():
    qq = (request.get_json(silent=True) or {}).get("qq") or ""
    store.mark_read(qq or None)
    return jsonify({"ok": True})


@app.post("/api/posts/clear")
def api_clear():
    qq = (request.get_json(silent=True) or {}).get("qq") or ""
    store.clear_posts(qq or None)
    store.add_log("config", f"已清空本地缓存{f'（{qq}）' if qq else ''}", ok=True)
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
    return jsonify({"ok": True, "logs": store.get_logs(60)})


# --------------------------------------------------------------------------
# 入口
# --------------------------------------------------------------------------
def run_once():
    if not store.targets():
        print("还没有监控对象：请先在网页界面里添加，或直接编辑 data/state.json")
        sys.exit(2)
    if not has_usable_account():
        print("还没有可用账号：请先在网页界面里添加 Cookie")
        sys.exit(2)

    res = monitor.check_once("cli")
    for t in res.get("targets", []):
        flag = "OK  " if t["ok"] else "FAIL"
        who = t.get("nickname") or t["qq"]
        if t["ok"]:
            print(f"[{flag}] {who}（{t['qq']}）：共 {t['count']} 条，新增 {t['new']} 条"
                  f" · 账号 {t.get('account_label', '')}")
        else:
            print(f"[{flag}] {who}（{t['qq']}）：{t.get('error', '')}")
    if not res.get("ok"):
        sys.exit(1)


def run_probe(qq):
    accounts = [a for a in store.accounts() if a.get("cookie")]
    if not accounts:
        print("还没有账号，先在网页界面里添加 Cookie")
        sys.exit(2)
    for acc in accounts:
        print(f"\n=== 用账号「{acc.get('label')}」探测 {qq} ===")
        r = qqzone.probe_target(qq, acc["cookie"])
        print(f"  说说：{'可读' if r['moods'] else '读不到'}")
        print(f"  相册：{'可读' if r['album'] else '读不到'}")
        print(f"  留言板：{'可读' if r['board'] else '读不到'}")
        print(f"  昵称：{r.get('nickname') or '—'}")
        if r.get("strategy"):
            print(f"  生效策略：{r['strategy']}")
        if r.get("hint"):
            print(f"  说明：{r['hint']}")
        if r["moods"]:
            return


def main():
    parser = argparse.ArgumentParser(description="QQ 空间动态监控")
    parser.add_argument("--once", action="store_true", help="只检查一次后退出（用于计划任务）")
    parser.add_argument("--probe", metavar="QQ", help="探测某个目标能不能读，逐模块给结果")
    parser.add_argument("--port", type=int, default=int(os.environ.get("PORT", 8000)))
    parser.add_argument("--host", default="127.0.0.1")
    args = parser.parse_args()

    if args.probe:
        run_probe(args.probe)
        return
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
