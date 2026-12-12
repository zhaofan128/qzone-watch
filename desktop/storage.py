"""本地数据存储：账号池、监控对象、动态缓存、抓取日志。

数据结构（data/state.json）：

    {
      "version": 2,
      "accounts": [
        {"id": "a1", "label": "小号A", "cookie": "...", "uin": "123456",
         "enabled": true, "note": "", "created_at": "...", "last_ok": null,
         "last_error": "", "last_used_at": ""}
      ],
      "targets": [
        {"qq": "987654", "nickname": "", "account_id": "a1" | "" (=自动),
         "enabled": true, "note": "", "baseline_done": false,
         "last_check": "", "last_ok": null, "last_error": "",
         "probe": {...}, "strategy": ""}
      ],
      "posts": { "<qq>": [ ... ] },   # 每个对象一份，互不覆盖
      "logs": [...],
      "config": {...}                  # 全局设置
    }

设计要点：
- 一个账号可以盯多个对象；一个对象也可以指定用哪个账号去读。
- account_id 为空表示「自动」：依次试所有可用账号，用第一个能读到说说的。
  这就是「多个账号监看多个对象」的核心——不用手动配对。
- 老版本（v1，单对象 + 单 cookie）在 _migrate() 里自动升级，不丢数据。
"""

import json
import os
import threading
import uuid
from datetime import datetime

DEFAULT_CONFIG = {
    "interval_minutes": 30,
    "notify_browser": True,
    "paused": False,
    "webhook_url": "",
    "auto_fallback": True,   # 指定账号读不到时，自动换其它账号试
}

MAX_POSTS_PER_TARGET = 200
MAX_LOGS = 80


def _now_iso():
    return datetime.now().astimezone().isoformat(timespec="seconds")


def _new_id(prefix="a"):
    return prefix + uuid.uuid4().hex[:10]


class Store:
    def __init__(self, path):
        self.path = str(path)
        os.makedirs(os.path.dirname(self.path) or ".", exist_ok=True)
        self._lock = threading.RLock()
        self._rev = 0
        self._data = self._load()

    # ------------------------------------------------------------------
    # 读写
    # ------------------------------------------------------------------
    def _blank(self):
        return {
            "version": 2,
            "accounts": [],
            "targets": [],
            "posts": {},
            "logs": [],
            "config": dict(DEFAULT_CONFIG),
            "last_check": None,
            "last_error": "",
            "created_at": _now_iso(),
        }

    def _load(self):
        data = None
        if os.path.exists(self.path):
            try:
                with open(self.path, "r", encoding="utf-8") as f:
                    data = json.load(f)
            except Exception:
                try:
                    os.replace(self.path, self.path + ".broken")
                except Exception:
                    pass
                data = None

        if not isinstance(data, dict):
            return self._blank()

        base = self._blank()
        for k, v in base.items():
            data.setdefault(k, v)
        if not isinstance(data.get("config"), dict):
            data["config"] = dict(DEFAULT_CONFIG)
        for k, v in DEFAULT_CONFIG.items():
            data["config"].setdefault(k, v)
        for key in ("accounts", "targets", "logs"):
            if not isinstance(data.get(key), list):
                data[key] = []
        # 注意：v1 的 posts 是 list，这里不能提前转 dict——
        # _migrate 要靠它的原始类型判断有没有旧动态要搬。
        # 类型规整放在迁移完成之后（见 _migrate 末尾）。

        self._migrate(data)

        # 迁移完再规整：posts 必须是 {qq: [...]}
        if not isinstance(data.get("posts"), dict):
            data["posts"] = {}
        return data

    def _migrate(self, data):
        """v1 → v2：单 cookie 变账号池，单对象变对象列表。"""
        old_cfg = data.get("config") or {}

        # 1) 老 cookie → 一个账号
        old_cookie = (old_cfg.get("cookie") or "").strip()
        if old_cookie and not data["accounts"]:
            try:
                import qqzone

                uin = qqzone.cookie_uin(old_cookie)
            except Exception:
                uin = ""
            data["accounts"].append({
                "id": _new_id(),
                "label": "账号 " + (uin or "1"),
                "cookie": old_cookie,
                "uin": uin,
                "enabled": True,
                "note": "",
                "created_at": _now_iso(),
                "last_ok": None,
                "last_error": "",
                "last_used_at": "",
            })
            old_cfg.pop("cookie", None)

        # 2) 老 target_qq → 对象列表
        old_target = str(old_cfg.get("target_qq") or "").strip()
        if old_target and not data["targets"]:
            data["targets"].append({
                "qq": old_target,
                "nickname": old_cfg.get("nickname") or "",
                "account_id": data["accounts"][0]["id"] if data["accounts"] else "",
                "enabled": True,
                "note": "",
                "baseline_done": bool(data.get("baseline_done")),
                "last_check": data.get("last_check") or "",
                "last_ok": data.get("last_check_ok"),
                "last_error": data.get("last_error") or "",
                "probe": None,
                "strategy": "",
            })
            # 老 posts 是平铺列表，挪到对象名下
            old_posts = data.get("posts")
            if isinstance(old_posts, list) and old_posts:
                data["posts"] = {old_target: old_posts}
            old_cfg.pop("target_qq", None)
            old_cfg.pop("nickname", None)

        for k in ("cookie", "target_qq", "nickname"):
            old_cfg.pop(k, None)

        # 3) 补齐字段
        for a in data["accounts"]:
            a.setdefault("id", _new_id())
            a.setdefault("label", "账号")
            a.setdefault("cookie", "")
            a.setdefault("uin", "")
            a.setdefault("enabled", True)
            a.setdefault("note", "")
            a.setdefault("last_ok", None)
            a.setdefault("last_error", "")
            a.setdefault("last_used_at", "")
        for t in data["targets"]:
            t.setdefault("qq", "")
            t.setdefault("nickname", "")
            t.setdefault("account_id", "")
            t.setdefault("enabled", True)
            t.setdefault("note", "")
            t.setdefault("baseline_done", False)
            t.setdefault("last_check", "")
            t.setdefault("last_ok", None)
            t.setdefault("last_error", "")
            t.setdefault("probe", None)
            t.setdefault("strategy", "")
            data["posts"].setdefault(t["qq"], [])

        data["version"] = 2

    def save(self):
        with self._lock:
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self._data, f, ensure_ascii=False, indent=2)
            os.replace(tmp, self.path)
            # 任何一次落盘都推进版本号：前端轮询时带着它来，
            # 没变化就不用把整包动态重新传一遍。
            self._rev += 1

    def posts_rev(self):
        """数据版本号，只在进程内有效；页面刷新后自然重新取全量。"""
        with self._lock:
            return self._rev

    # ------------------------------------------------------------------
    # 全局配置
    # ------------------------------------------------------------------
    def get_config(self):
        with self._lock:
            return dict(self._data["config"])

    def update_config(self, patch):
        allowed = set(DEFAULT_CONFIG.keys())
        with self._lock:
            for k, v in (patch or {}).items():
                if k not in allowed:
                    continue
                if k == "interval_minutes":
                    try:
                        v = max(5, min(1440, int(v)))
                    except Exception:
                        continue
                self._data["config"][k] = v
            self.save()
            return dict(self._data["config"])

    # ------------------------------------------------------------------
    # 账号池
    # ------------------------------------------------------------------
    def accounts(self, with_cookie=True):
        with self._lock:
            out = []
            for a in self._data["accounts"]:
                item = dict(a)
                if not with_cookie:
                    item["cookie"] = "已保存（略）" if item.get("cookie") else ""
                    item["cookie_set"] = bool(a.get("cookie"))
                else:
                    item["cookie_set"] = bool(item.get("cookie"))
                out.append(item)
            return out

    def get_account(self, account_id, with_cookie=True):
        with self._lock:
            for a in self._data["accounts"]:
                if a.get("id") == account_id:
                    item = dict(a)
                    if not with_cookie:
                        item["cookie"] = "已保存（略）" if item.get("cookie") else ""
                    item["cookie_set"] = bool(a.get("cookie"))
                    return item
        return None

    def add_account(self, cookie, label="", note=""):
        import qqzone

        cookie = (cookie or "").strip()
        if not cookie:
            raise ValueError("Cookie 不能为空")
        if not qqzone.cookie_skey(cookie):
            raise ValueError("这串 Cookie 里没有 skey / p_skey，复制得不完整")
        uin = qqzone.cookie_uin(cookie)

        with self._lock:
            for a in self._data["accounts"]:
                if a.get("cookie") == cookie:
                    raise ValueError("这个账号已经在列表里了")
                if uin and a.get("uin") == uin:
                    raise ValueError(f"QQ {uin} 已经在列表里了，改一下原来那条即可")

            acc = {
                "id": _new_id(),
                "label": (label or "").strip() or ("账号 " + (uin or str(len(self._data["accounts"]) + 1))),
                "cookie": cookie,
                "uin": uin,
                "enabled": True,
                "note": (note or "").strip(),
                "created_at": _now_iso(),
                "last_ok": None,
                "last_error": "",
                "last_used_at": "",
            }
            self._data["accounts"].append(acc)
            self.save()
            out = dict(acc)
            out["cookie"] = "已保存（略）"
            return out

    def update_account(self, account_id, patch):
        import qqzone

        with self._lock:
            for a in self._data["accounts"]:
                if a.get("id") != account_id:
                    continue
                if "label" in patch and str(patch["label"]).strip():
                    a["label"] = str(patch["label"]).strip()
                if "note" in patch:
                    a["note"] = str(patch["note"]).strip()
                if "enabled" in patch:
                    a["enabled"] = bool(patch["enabled"])
                if patch.get("cookie"):
                    ck = str(patch["cookie"]).strip()
                    if not qqzone.cookie_skey(ck):
                        raise ValueError("这串 Cookie 里没有 skey / p_skey")
                    a["cookie"] = ck
                    a["uin"] = qqzone.cookie_uin(ck) or a.get("uin", "")
                    a["last_error"] = ""
                    a["last_ok"] = None
                self.save()
                out = dict(a)
                out["cookie"] = "已保存（略）"
                return out
        raise ValueError("账号不存在")

    def remove_account(self, account_id):
        with self._lock:
            before = len(self._data["accounts"])
            self._data["accounts"] = [
                a for a in self._data["accounts"] if a.get("id") != account_id
            ]
            # 绑在这个账号上的对象改成「自动」
            for t in self._data["targets"]:
                if t.get("account_id") == account_id:
                    t["account_id"] = ""
            changed = len(self._data["accounts"]) != before
            if changed:
                self.save()
            return changed

    def set_account_result(self, account_id, ok, error=""):
        with self._lock:
            for a in self._data["accounts"]:
                if a.get("id") == account_id:
                    a["last_ok"] = bool(ok)
                    a["last_error"] = "" if ok else (error or "未知错误")
                    a["last_used_at"] = _now_iso()
                    self.save()
                    return

    # ------------------------------------------------------------------
    # 监控对象
    # ------------------------------------------------------------------
    def targets(self):
        with self._lock:
            return [dict(t) for t in self._data["targets"]]

    def get_target(self, qq):
        with self._lock:
            for t in self._data["targets"]:
                if t.get("qq") == str(qq):
                    return dict(t)
        return None

    def add_target(self, qq, account_id="", note="", nickname=""):
        import re

        qq = str(qq or "").strip()
        if not re.fullmatch(r"\d{5,12}", qq):
            raise ValueError("QQ 号只能是 5-12 位数字")
        with self._lock:
            if any(t.get("qq") == qq for t in self._data["targets"]):
                raise ValueError("这个 QQ 已经在监控列表里了")
            if account_id and not any(a.get("id") == account_id for a in self._data["accounts"]):
                raise ValueError("指定的账号不存在")
            t = {
                "qq": qq,
                "nickname": nickname or "",
                "account_id": account_id or "",
                "enabled": True,
                "note": (note or "").strip(),
                "baseline_done": False,
                "last_check": "",
                "last_ok": None,
                "last_error": "",
                "probe": None,
                "strategy": "",
            }
            self._data["targets"].append(t)
            self._data["posts"].setdefault(qq, [])
            self.save()
            return dict(t)

    def update_target(self, qq, patch):
        with self._lock:
            for t in self._data["targets"]:
                if t.get("qq") != str(qq):
                    continue
                for k in ("nickname", "note", "account_id", "strategy"):
                    if k in patch:
                        t[k] = str(patch[k] or "")
                for k in ("enabled", "baseline_done", "backfill_v2"):
                    if k in patch:
                        t[k] = bool(patch[k])
                if "probe" in patch:
                    t["probe"] = patch["probe"]
                self.save()
                return dict(t)
        raise ValueError("监控对象不存在")

    def set_target_result(self, qq, ok, error="", nickname=None, strategy=None):
        with self._lock:
            for t in self._data["targets"]:
                if t.get("qq") != str(qq):
                    continue
                t["last_check"] = _now_iso()
                t["last_ok"] = bool(ok)
                t["last_error"] = "" if ok else (error or "未知错误")
                if nickname:
                    t["nickname"] = nickname
                if strategy is not None:
                    t["strategy"] = strategy
                self.save()
                return

    def remove_target(self, qq):
        with self._lock:
            before = len(self._data["targets"])
            self._data["targets"] = [t for t in self._data["targets"] if t.get("qq") != str(qq)]
            self._data["posts"].pop(str(qq), None)
            changed = len(self._data["targets"]) != before
            if changed:
                self.save()
            return changed

    # ------------------------------------------------------------------
    # 动态
    # ------------------------------------------------------------------
    def posts_of(self, qq, limit=None):
        with self._lock:
            posts = list(self._data["posts"].get(str(qq), []))
        posts.sort(key=lambda p: p.get("created_at") or "", reverse=True)
        return posts[:limit] if limit else posts

    def all_posts(self, limit=None):
        out = []
        with self._lock:
            targets = [dict(t) for t in self._data["targets"]]
        for t in targets:
            nick = t.get("nickname") or t.get("qq")
            for p in self.posts_of(t["qq"]):
                p = dict(p)
                p["target_qq"] = t["qq"]
                p["target_nickname"] = nick
                p["target_note"] = t.get("note", "")
                out.append(p)
        out.sort(key=lambda p: p.get("created_at") or "", reverse=True)
        return out[:limit] if limit else out

    def upsert_posts(self, qq, posts, mark_new=True):
        """写入某个对象的动态，返回本次真正新增的条目。"""
        qq = str(qq)
        with self._lock:
            current = self._data["posts"].get(qq, [])
            by_id = {str(p.get("id")): p for p in current if p.get("id")}
            fresh = []
            for p in posts:
                pid = str(p.get("id") or "")
                if not pid:
                    continue
                old = by_id.get(pid)
                if old is None:
                    p["is_new"] = bool(mark_new)
                    p["first_seen_at"] = _now_iso()
                    by_id[pid] = p
                    fresh.append(p)
                else:
                    # 老帖子的评论/点赞会变，内容以最新为准，但保留「首次发现」和未读态
                    p["is_new"] = bool(old.get("is_new", False))
                    p["first_seen_at"] = old.get("first_seen_at") or _now_iso()
                    # 已经拉过全量评论的，别被列表接口的部分评论覆盖回去
                    if old.get("comments_full") and len(old.get("comments") or []) >= len(p.get("comments") or []):
                        p["comments"] = old.get("comments")
                        p["comments_full"] = True
                        p["comment_count"] = max(
                            p.get("comment_count") or 0, old.get("comment_count") or 0
                        )
                    by_id[pid] = p
            merged = sorted(
                by_id.values(), key=lambda x: x.get("created_at") or "", reverse=True
            )
            self._data["posts"][qq] = merged[:MAX_POSTS_PER_TARGET]
            self.save()
            return fresh

    def set_post_comments(self, qq, tid, comments, total=None, full=True):
        """把拉到的全量评论写回缓存，下次打开列表直接就有。"""
        with self._lock:
            for p in self._data["posts"].get(str(qq), []):
                if str(p.get("id")) != str(tid):
                    continue
                p["comments"] = comments
                p["comments_full"] = bool(full)
                p["comment_count"] = max(
                    int(total or 0), len(comments or []), int(p.get("comment_count") or 0)
                )
                self.save()
                return True
        return False

    def mark_read(self, qq=None):
        with self._lock:
            keys = [str(qq)] if qq else list(self._data["posts"].keys())
            for k in keys:
                for p in self._data["posts"].get(k, []):
                    p["is_new"] = False
            self.save()

    def clear_posts(self, qq=None):
        with self._lock:
            if qq:
                self._data["posts"][str(qq)] = []
                for t in self._data["targets"]:
                    if t.get("qq") == str(qq):
                        t["baseline_done"] = False
            else:
                for k in list(self._data["posts"].keys()):
                    self._data["posts"][k] = []
                for t in self._data["targets"]:
                    t["baseline_done"] = False
            self.save()

    def counts(self):
        with self._lock:
            total_new = 0
            total_all = 0
            per = {}
            for k, arr in self._data["posts"].items():
                n = sum(1 for p in arr if p.get("is_new"))
                per[k] = {"new": n, "all": len(arr)}
                total_new += n
                total_all += len(arr)
        return {"new": total_new, "all": total_all, "per_target": per}

    # ------------------------------------------------------------------
    # 状态 / 日志
    # ------------------------------------------------------------------
    def set_check_result(self, ok, error=""):
        with self._lock:
            self._data["last_check"] = _now_iso()
            self._data["last_error"] = "" if ok else (error or "未知错误")
            self._data["last_check_ok"] = bool(ok)
            self.save()

    def get_meta(self):
        with self._lock:
            c = self.counts()
            return {
                "last_check": self._data.get("last_check"),
                "last_error": self._data.get("last_error", ""),
                "last_check_ok": self._data.get("last_check_ok"),
                "count_new": c["new"],
                "count_all": c["all"],
                "count_targets": len(self._data["targets"]),
                "count_accounts": len(self._data["accounts"]),
                "per_target": c["per_target"],
            }

    def add_log(self, kind, message, ok=True):
        with self._lock:
            logs = self._data["logs"]
            if logs and logs[0].get("message") == message and logs[0].get("kind") == kind:
                logs[0]["at"] = _now_iso()
                logs[0]["count"] = int(logs[0].get("count", 1)) + 1
                self.save()
                return
            logs.insert(0, {
                "at": _now_iso(), "kind": kind, "message": message,
                "ok": bool(ok), "count": 1,
            })
            self._data["logs"] = logs[:MAX_LOGS]
            self.save()

    def get_logs(self, limit=20):
        with self._lock:
            return list(self._data["logs"])[:limit]
