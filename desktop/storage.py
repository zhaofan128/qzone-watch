"""本地数据存储：配置、动态缓存、抓取日志。

所有数据都保存在本地 data/state.json 里，不上传任何服务器。
"""

import json
import os
import threading
from pathlib import Path

DEFAULT_CONFIG = {
    "target_qq": "",
    "nickname": "",
    "cookie": "",
    "interval_minutes": 30,
    "webhook_url": "",
    "notify_browser": True,
    "paused": False,
}

MAX_POSTS = 300
MAX_LOGS = 80


def _now_iso():
    from datetime import datetime

    return datetime.now().astimezone().isoformat(timespec="seconds")


class Store:
    def __init__(self, path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._data = self._load()

    # ---------- 读写 ----------
    def _blank(self):
        return {
            "config": dict(DEFAULT_CONFIG),
            "posts": [],
            "seen": [],
            "logs": [],
            "last_check": None,
            "last_error": "",
            "baseline_done": False,
            "created_at": _now_iso(),
        }

    def _load(self):
        if self.path.exists():
            try:
                with open(self.path, "r", encoding="utf-8") as f:
                    data = json.load(f)
                base = self._blank()
                for k, v in base.items():
                    data.setdefault(k, v)
                for k, v in DEFAULT_CONFIG.items():
                    data["config"].setdefault(k, v)
                return data
            except Exception:
                # 文件损坏时保留一份备份，重新开始，避免程序起不来
                try:
                    os.replace(self.path, str(self.path) + ".broken")
                except Exception:
                    pass
        return self._blank()

    def save(self):
        with self._lock:
            tmp = str(self.path) + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self._data, f, ensure_ascii=False, indent=2)
            os.replace(tmp, self.path)

    # ---------- 配置 ----------
    def get_config(self):
        with self._lock:
            return dict(self._data["config"])

    def update_config(self, patch):
        allowed = set(DEFAULT_CONFIG.keys())
        with self._lock:
            for k, v in (patch or {}).items():
                if k in allowed:
                    if k == "cookie" and isinstance(v, str):
                        v = v.strip()
                    if k == "interval_minutes":
                        try:
                            v = max(5, min(1440, int(v)))
                        except Exception:
                            continue
                    self._data["config"][k] = v
            self.save()
            return dict(self._data["config"])

    # ---------- 动态 ----------
    def get_posts(self, limit=None):
        with self._lock:
            posts = list(self._data["posts"])
        posts.sort(key=lambda p: p.get("created_at") or "", reverse=True)
        return posts[:limit] if limit else posts

    def upsert_posts(self, posts, mark_new=True):
        """写入动态，返回本次真正新增的条目。"""
        with self._lock:
            by_id = {p["id"]: p for p in self._data["posts"]}
            fresh = []
            for p in posts:
                pid = str(p.get("id"))
                if not pid or pid == "None":
                    continue
                old = by_id.get(pid)
                if old is None:
                    p["is_new"] = bool(mark_new)
                    p["first_seen_at"] = _now_iso()
                    by_id[pid] = p
                    fresh.append(p)
                else:
                    # 老帖子的评论/点赞可能变了，内容以最新一次为准，但保留首次发现时间
                    if not p.get("is_new"):
                        p["is_new"] = old.get("is_new", False)
                    p["first_seen_at"] = old.get("first_seen_at") or _now_iso()
                    by_id[pid] = p
            merged = sorted(by_id.values(), key=lambda x: x.get("created_at") or "", reverse=True)
            self._data["posts"] = merged[:MAX_POSTS]
            self.save()
            return fresh

    def mark_all_read(self):
        with self._lock:
            for p in self._data["posts"]:
                p["is_new"] = False
            self.save()

    def clear_posts(self):
        with self._lock:
            self._data["posts"] = []
            self._data["seen"] = []
            self._data["baseline_done"] = False
            self.save()

    def count_new(self):
        with self._lock:
            return sum(1 for p in self._data["posts"] if p.get("is_new"))

    # ---------- 状态 ----------
    def set_check_result(self, ok, error=""):
        with self._lock:
            self._data["last_check"] = _now_iso()
            self._data["last_error"] = "" if ok else (error or "未知错误")
            self._data["last_check_ok"] = bool(ok)
            self.save()

    def get_meta(self):
        with self._lock:
            return {
                "last_check": self._data.get("last_check"),
                "last_error": self._data.get("last_error", ""),
                "last_check_ok": self._data.get("last_check_ok"),
                "baseline_done": self._data.get("baseline_done", False),
                "count_new": sum(1 for p in self._data["posts"] if p.get("is_new")),
                "count_all": len(self._data["posts"]),
            }

    def set_baseline_done(self, done=True):
        with self._lock:
            self._data["baseline_done"] = bool(done)
            self.save()

    # ---------- 日志 ----------
    def add_log(self, kind, message, ok=True):
        with self._lock:
            logs = self._data["logs"]
            # 连续重复的消息合并计数，避免刷屏
            if logs and logs[0].get("message") == message and logs[0].get("kind") == kind:
                logs[0]["at"] = _now_iso()
                logs[0]["count"] = int(logs[0].get("count", 1)) + 1
                self.save()
                return
            logs.insert(0, {"at": _now_iso(), "kind": kind, "message": message, "ok": bool(ok), "count": 1})
            self._data["logs"] = logs[:MAX_LOGS]
            self.save()

    def get_logs(self, limit=20):
        with self._lock:
            return list(self._data["logs"])[:limit]
