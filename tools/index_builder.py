#!/usr/bin/env python3
"""从网盘实际目录生成 /麦动/index.txt（自动排除 7,340,272 字节的未授权占位片）。

- songs 下按 00~99 分桶，逐桶分页拉取，兼容每桶上千首。
- 只有在内容哈希变化时才重新上传 index.txt。
- 默认每 300 秒巡检一次，可用 INDEX_INTERVAL 覆盖。
"""
import hashlib
import os
import sys
import time

import requests

BASE = "https://pan.admin90.com"
TOKEN = os.environ["OPENLIST_TOKEN"]
H = {"Authorization": TOKEN}
UNAUTH_SIZE = 7340272
ROOT = "/麦动"
SONGS = ROOT + "/songs"
PAGE_SIZE = 200
INTERVAL = int(os.environ.get("INDEX_INTERVAL", "300"))
HASH_FILE = "/tmp/index_builder.hash"


def list_dir(path):
    items = []
    page = 1
    while True:
        r = requests.post(
            BASE + "/api/fs/list",
            json={"path": path, "page": page, "per_page": PAGE_SIZE, "refresh": False},
            headers=H,
            timeout=40,
        ).json()
        if r.get("code") != 200:
            raise RuntimeError("list %s failed: %s" % (path, r.get("message")))
        data = r.get("data") or {}
        content = data.get("content") or []
        items.extend(content)
        total = int(data.get("total") or 0)
        if not content or page * PAGE_SIZE >= total:
            break
        page += 1
    return items


def list_songs():
    names = []
    skipped = 0
    for d in list_dir(SONGS):
        if not d.get("is_dir"):
            continue
        for c in list_dir(SONGS + "/" + d["name"]):
            if c.get("is_dir"):
                continue
            if c.get("size") == UNAUTH_SIZE or c.get("size") == 0:
                skipped += 1
                continue
            names.append(c["name"])
    return names, skipped


def upload(data):
    r = requests.put(
        BASE + "/api/fs/put",
        data=data,
        headers={
            "Authorization": TOKEN,
            "File-Path": "/%E9%BA%A6%E5%8A%A8/index.txt",
            "Content-Type": "application/octet-stream",
            "As-Task": "false",
        },
        timeout=120,
    )
    return r.status_code, r.text[:80]


def read_last_hash():
    try:
        return open(HASH_FILE, "r", encoding="utf-8").read().strip()
    except OSError:
        return ""


def main():
    once = "--once" in sys.argv
    last_hash = read_last_hash()
    while True:
        try:
            names, skipped = list_songs()
            body = ("\n".join(sorted(set(names))) + "\n").encode()
            digest = hashlib.md5(body).hexdigest()
            if digest != last_hash:
                code, resp = upload(body)
                print(
                    time.strftime("%H:%M:%S"),
                    "index.txt",
                    len(names),
                    "首",
                    "跳过占位",
                    skipped,
                    len(body),
                    "字节",
                    code,
                    resp,
                    flush=True,
                )
                if code == 200:
                    last_hash = digest
                    try:
                        open(HASH_FILE, "w", encoding="utf-8").write(digest)
                    except OSError:
                        pass
        except Exception as e:  # noqa: BLE001
            print(time.strftime("%H:%M:%S"), "ERR", repr(e)[:200], flush=True)
        if once:
            return
        time.sleep(INTERVAL)


if __name__ == "__main__":
    main()
