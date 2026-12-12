#!/usr/bin/env python3
"""通过 GitHub Git Data API 推送提交（git over HTTPS 被网络环境挡住时的备用通道）。

流程：逐个上传 blob（并行、跳过 sha 相同的）→ 基于远端父提交建新 tree
（删除远端有但本地没有的文件）→ 建 commit → 快进 refs/heads/main。
"""

import base64
import concurrent.futures
import hashlib
import json
import os
import subprocess
import sys
import urllib.request

TOKEN = os.environ["GH_TOKEN"]
REPO = "zhaofan128/qzone-watch"
API = f"https://api.github.com/repos/{REPO}"
HDR = {
    "Authorization": f"token {TOKEN}",
    "Accept": "application/vnd.github+json",
    "Content-Type": "application/json",
    "User-Agent": "qzone-watch-push",
}

SKIP_DIRS = {".git", "build", "__pycache__", "data", ".venv"}


import time

def req(method, path, payload=None, timeout=120, retries=4):
    """带重试的 API 调用。这个容器的 DNS 在并发下会抖（EAI_AGAIN），单线程 + 退避重试就稳。"""
    url = path if path.startswith("http") else API + path
    data = json.dumps(payload).encode() if payload is not None else None
    last = None
    for i in range(retries):
        r = urllib.request.Request(url, data=data, headers=HDR, method=method)
        try:
            with urllib.request.urlopen(r, timeout=timeout) as resp:
                return json.loads(resp.read().decode())
        except urllib.error.HTTPError:
            raise  # 4xx/5xx 是真实结果，不该重试
        except (urllib.error.URLError, OSError, TimeoutError) as e:
            last = e
            wait = 1.5 * (2 ** i)
            print(f"    网络抖动，{wait}s 后重试（{i + 1}/{retries}）")
            time.sleep(wait)
    raise last


def git_blob_sha(path):
    data = open(path, "rb").read()
    h = hashlib.sha1()
    h.update(b"blob %d\0" % len(data))
    h.update(data)
    return h.hexdigest()


def local_files():
    out = set()
    for root, dirs, files in os.walk("."):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for fn in files:
            out.add(os.path.relpath(os.path.join(root, fn), "."))
    return out


def upload_blob(path):
    with open(path, "rb") as f:
        data = f.read()
    # >100 MB 没法走 API；这个仓库最大的是 73KB 的 APK，直接 base64
    body = {
        "content": base64.b64encode(data).decode(),
        "encoding": "base64",
    }
    r = req("POST", "/git/blobs", body, timeout=180)
    return path, r["sha"]


def main():
    remote_ref = req("GET", "/git/refs/heads/main")
    base_sha = remote_ref["object"]["sha"]
    print(f"远端 main = {base_sha}")

    base_commit = req("GET", f"/git/commits/{base_sha}")
    base_tree = base_commit["tree"]["sha"]
    print(f"基线 tree = {base_tree}")

    # 远端 tree 全展开
    rt = req("GET", f"/git/trees/{base_tree}?recursive=1")
    remote_files = {it["path"]: it["sha"] for it in rt["tree"] if it["type"] == "blob"}
    print(f"远端 blob 数 = {len(remote_files)}")

    lf = local_files()
    todo, same = [], []
    for p in sorted(lf):
        rs = remote_files.get(p)
        if rs is None or rs != git_blob_sha(p):
            todo.append(p)
        else:
            same.append(p)
    deleted = sorted(set(remote_files) - lf)
    print(f"需上传 {len(todo)} 个，已相同 {len(same)} 个，将删除 {len(deleted)} 个")

    # 1) 上传 blob（8 并发）
    blob_shas = {}
    if todo:
        done = 0
        for p in todo:
            _, sha = upload_blob(p)
            blob_shas[p] = sha
            done += 1
            print(f"  [{done}/{len(todo)}] {p} -> {sha[:10]}")

    # 2) 建新 tree
    tree_entries = []
    for p in sorted(lf):
        sha = blob_shas.get(p) or remote_files.get(p)
        tree_entries.append({"path": p, "mode": "100644", "type": "blob", "sha": sha})
    for p in deleted:
        # GitHub 的 update_tree 语义：tree 列表里不出现即保持；要删就显式 sha=null
        pass
    # 删除项：用 create tree 的方式不可行，直接用 update refs 前先把整棵 tree 写好
    # （tree 条目不含的路径不会自动删除，因为父 tree 是完整替换——
    #  这里我们基于 base_tree 用 POST /git/trees 的 base_tree 参数，
    #  它的语义是「以 base_tree 为底，列表里的条目覆盖，没提的保留」。
    #  所以要删除就得在条目里写 sha: null。）
    for p in deleted:
        tree_entries.append({"path": p, "mode": "100644", "type": "blob", "sha": None})

    new_tree = req("POST", "/git/trees", {
        "base_tree": base_tree,
        "tree": tree_entries,
    })
    print(f"新 tree = {new_tree['sha']}")

    # 3) 建 commit
    msg = subprocess.run(
        ["git", "log", "-1", "--pretty=%B"], capture_output=True, text=True
    ).stdout.strip()
    commit = req("POST", "/git/commits", {
        "message": msg,
        "tree": new_tree["sha"],
        "parents": [base_sha],
    })
    print(f"新 commit = {commit['sha']}")

    # 4) 快进 main
    req("PATCH", "/git/refs/heads/main", {"sha": commit["sha"], "force": False})
    print("main 已更新 ✓")


if __name__ == "__main__":
    main()
