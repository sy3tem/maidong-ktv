#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
麦动 KTV 资源同步工具：把歌曲/曲库同步到 OpenList（百度网盘挂载）+ 解密。

目录约定（与 App 的 OpenListClient.songPath 保持一致）：
  /麦动/muse.db.gz
  /麦动/songs/<tid 后两位>/<filename>

用法示例：
  export OPENLIST_TOKEN='openlist-xxxx'
  python3 tools/sync_openlist.py --db
  python3 tools/sync_openlist.py --limit 30             # 按热门优先同步 30 首
  python3 tools/sync_openlist.py --playlist --limit 100 # 优先同步歌单/榜单歌曲
  python3 tools/sync_openlist.py --tid 7593088
"""
import argparse
import hashlib
import json
import os
import re
import sys
import time
import urllib.parse

import requests
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

BASE_URL = "https://pan.admin90.com"
SONGS_ROOT = "/麦动/songs"
BAIDU_ROOT = "/Open Disk CDN/麦动"

APP_ID = "d4eeacc6cec3434fbc8c41608a3056a0"
APP_KEY = "024210cba40d4385a93e6c2d3249bfb5"
SDK_KEY = "19042303a8374f67ae3fe1e25c97936f"
SOURCE_HOSTS = ["http://w.w345.my:66", "http://z.w345.my", "http://desktok.top", "http://zk.ktv1.top:6677"]
DEVICE_MAC = "aabbccddeeff"
DEVICE_SN = "112233445566"

# 源站占位视频（所有歌都返回同一个 3.6 分钟试看片段），必须丢弃
PLACEHOLDER_MD5 = "0334af9b62fa33184791cf44c4a0aa2c"
PLACEHOLDER_SIZE = 18248220
# sk.ai679.cn 间歇性返回“设备未授权无法下载歌曲”提示片（固定 68s / 7340272 字节），必须丢弃重试
UNAUTH_MD5 = "3c10da4b24c3dbeb5ef02caf279e1eec"
UNAUTH_SIZE = 7340272
BAD_CDN_HOSTS = ("wb66.cn", "ai679.cn")


def is_placeholder(path: str) -> bool:
    """判断下载到的文件是否为占位/未授权提示片。"""
    try:
        size = os.path.getsize(path)
    except OSError:
        return False
    if size not in (PLACEHOLDER_SIZE, UNAUTH_SIZE):
        return False
    with open(path, "rb") as f:
        return md5_hex(f.read()) in (PLACEHOLDER_MD5, UNAUTH_MD5)

BLOCK_SIZE = 4 * 1024 * 1024
UA = "ThunderSDK/4.1.3"


def md5_hex(data: bytes) -> str:
    return hashlib.md5(data).hexdigest()


def sig_md5(text: str) -> str:
    return hashlib.md5(text.encode()).hexdigest()


# --------------------------------------------------------------------------- TS 解密

def load_ts_keys(kt_file: str):
    src = open(kt_file, encoding="utf-8").read()

    def arr(name):
        m = re.search(name + r" = arrayOf\((.*?)\n    \)", src, re.S)
        return re.findall(r'"([0-9a-f]+)"', m.group(1))

    return {
        b"THUNDERCRYP3": arr("THUNDER_KEYS"),
        b"HHCMUSECRYP1": arr("HHC1_KEYS"),
        b"HHCMUSECRYP2": arr("HHC2_KEYS"),
    }


def is_encrypted(path: str, tables) -> bool:
    with open(path, "rb") as f:
        head = f.read(512)
    if len(head) < 512:
        return False
    if head[0] != 0x47:
        return True
    return head[500:512] in tables


def decrypt_ts(src_path: str, dst_path: str, tables) -> bool:
    """按 TsDecryptor.kt 的算法流式解密；成功返回 True。"""
    with open(src_path, "rb") as f:
        header = f.read(512)
        if len(header) < 512:
            return False
        sig = header[500:512]
        if sig not in tables:
            return False
        key = bytes.fromhex(tables[sig][header[53] & 0x0F])
        seg_size = header[452] * 1024
        mode = header[453]
        interval = header[454]
        first = header[457]
        if seg_size <= 0 or mode != 0:
            return False
        with open(dst_path, "wb") as out:
            idx = 0
            while True:
                chunk = f.read(seg_size)
                if not chunk:
                    break
                should = interval == 0 or idx == first or (idx > first and idx % interval == 1)
                if should:
                    el = len(chunk) - len(chunk) % 16
                    if el:
                        dec = Cipher(algorithms.AES(key), modes.ECB()).decryptor()
                        out.write(dec.update(chunk[:el]) + dec.finalize())
                        if el < len(chunk):
                            out.write(chunk[el:])
                    else:
                        out.write(chunk)
                else:
                    out.write(chunk)
                idx += 1
    return os.path.getsize(dst_path) == os.path.getsize(src_path) - 512


def validate_ts(path: str) -> bool:
    size = os.path.getsize(path)
    if size < 188 * 10:
        return False
    with open(path, "rb") as f:
        data = f.read(188 * 200)
    packets = len(data) // 188
    if packets < 5:
        return False
    return all(data[i * 188] == 0x47 for i in range(packets))


# --------------------------------------------------------------------------- OpenList

class OpenList:
    def __init__(self, token: str):
        self.token = token
        self.s = requests.Session()
        self.s.headers.update({"Authorization": token, "User-Agent": "maidong-sync/1.0"})
        self.baidu_token = None
        self.upload_api = "https://d.pcs.baidu.com"
        self._dirs = set()
        self.known_files = None  # 全量同步时预加载的已存在文件名集合（避免逐首 get）
        import threading
        self._lock = threading.RLock()

    def preload_known(self):
        """扫描 /麦动/songs 全部桶目录，返回已存在的文件名集合。"""
        known = set()
        r = self.s.post(BASE_URL + "/api/fs/list", json={"path": SONGS_ROOT, "page": 1, "per_page": 200}, timeout=30).json()
        dirs = [c["name"] for c in (r.get("data") or {}).get("content") or [] if c.get("is_dir")]
        for d in dirs:
            page = 1
            while True:
                rr = self.s.post(
                    BASE_URL + "/api/fs/list",
                    json={"path": f"{SONGS_ROOT}/{d}", "page": page, "per_page": 500},
                    timeout=30,
                ).json()
                data = rr.get("data") or {}
                content = data.get("content") or []
                if not content:
                    break
                for c in content:
                    if not c.get("is_dir"):
                        known.add(c["name"])
                if len(content) < 500:
                    break
                page += 1
        self.known_files = known
        return known

    def baidu_free_bytes(self) -> int:
        if self.baidu_token is None:
            self.load_baidu_token()
        try:
            q = requests.get("https://pan.baidu.com/api/quota", params={"access_token": self.baidu_token}, timeout=20).json()
            if q.get("errno") == 0:
                return int(q.get("total", 0)) - int(q.get("used", 0))
        except Exception:
            pass
        return -1

    def load_baidu_token(self):
        r = self.s.get(BASE_URL + "/api/admin/storage/list", params={"page": 1, "per_page": 10}, timeout=20).json()
        addition = json.loads(r["data"]["content"][0]["addition"])
        self.baidu_token = addition["AccessToken"]
        self.upload_api = addition.get("upload_api") or self.upload_api

    def get_file(self, path: str):
        try:
            r = requests.post(BASE_URL + "/api/fs/get", json={"path": path}, timeout=15).json()
        except Exception:
            return None
        if r.get("code") != 200:
            return None
        d = r.get("data") or {}
        if d.get("is_dir"):
            return None
        return d

    def exists(self, path: str) -> bool:
        if self.known_files is not None:
            return path.rsplit("/", 1)[-1] in self.known_files
        return self.get_file(path) is not None

    def mkdir(self, path: str) -> bool:
        if path in self._dirs:
            return True
        with self._lock:
            if path in self._dirs:
                return True
            for _ in range(3):
                try:
                    r = self.s.post(BASE_URL + "/api/fs/mkdir", json={"path": path}, timeout=20)
                    if r.status_code == 200 and r.json().get("code") == 200:
                        self._dirs.add(path)
                        return True
                except Exception:
                    pass
                time.sleep(1)
            return False

    def refresh_dir(self, path: str):
        """让 OpenList 重建目录缓存（百度直传的文件它自身不会感知）。"""
        try:
            self.s.post(BASE_URL + "/api/fs/list", json={"path": path, "page": 1, "per_page": 300, "refresh": True}, timeout=30)
        except Exception:
            pass

    def remove(self, path: str):
        try:
            self.s.post(BASE_URL + "/api/fs/remove", json={"dir": path.rsplit("/", 1)[0] or "/", "names": [path.rsplit("/", 1)[1]]}, timeout=20)
        except Exception:
            pass

    def put_small(self, path: str, data: bytes) -> bool:
        """小文件走 OpenList 上传接口（Nginx 限制约 <100MB）。"""
        r = requests.put(
            BASE_URL + "/api/fs/put",
            data=data,
            headers={
                "Authorization": self.token,
                "File-Path": urllib.parse.quote(path),
                "Content-Type": "application/octet-stream",
                "As-Task": "false",
            },
            timeout=300,
        )
        return r.status_code == 200 and r.json().get("code") == 200

    def baidu_upload(self, local_file: str, baidu_path: str):
        """百度网盘分片上传（绕过 OpenList 前面的 Nginx 体积限制，支持大文件）。"""
        if self.baidu_token is None:
            self.load_baidu_token()
        size = os.path.getsize(local_file)
        blocks = []
        with open(local_file, "rb") as f:
            while True:
                b = f.read(BLOCK_SIZE)
                if not b:
                    break
                blocks.append(md5_hex(b))
        pre = requests.post(
            "https://pan.baidu.com/rest/2.0/xpan/file",
            params={"method": "precreate", "access_token": self.baidu_token},
            data={"path": baidu_path, "size": size, "isdir": 0, "autoinit": 1, "rtype": 3, "block_list": json.dumps(blocks)},
            timeout=30,
        ).json()
        if pre.get("errno") != 0:
            raise RuntimeError("precreate failed: %s" % pre)
        uploadid = pre["uploadid"]
        missing = pre.get("block_list", [])
        with open(local_file, "rb") as f:
            for seq in missing:
                f.seek(seq * BLOCK_SIZE)
                chunk = f.read(BLOCK_SIZE)
                up = requests.post(
                    self.upload_api + "/rest/2.0/pcs/superfile2",
                    params={"method": "upload", "access_token": self.baidu_token, "type": "tmpfile", "path": baidu_path, "uploadid": uploadid, "partseq": seq},
                    files={"file": ("blob", chunk, "application/octet-stream")},
                    timeout=120,
                )
                if up.status_code != 200 or "md5" not in up.text:
                    raise RuntimeError("upload part %d failed: %s %s" % (seq, up.status_code, up.text[:120]))
        cr = requests.post(
            "https://pan.baidu.com/rest/2.0/xpan/file",
            params={"method": "create", "access_token": self.baidu_token},
            data={"path": baidu_path, "size": size, "isdir": 0, "rtype": 3, "ondup": "overwrite", "uploadid": uploadid, "block_list": json.dumps(blocks)},
            timeout=60,
        ).json()
        if cr.get("errno") != 0:
            raise RuntimeError("create failed: %s" % cr)

    # ---- 网盘曲库清单 /麦动/index.txt（App 的“网盘”页按此清单列歌） ----
    MANIFEST_PATH = "/麦动/index.txt"

    def load_manifest(self) -> set:
        d = self.get_file(self.MANIFEST_PATH)
        raw = (d or {}).get("raw_url")
        if not raw:
            return set()
        try:
            r = requests.get(raw, timeout=60)
            if r.status_code == 200:
                return {x.strip() for x in r.text.splitlines() if x.strip()}
        except Exception:
            pass
        return set()

    def save_manifest(self, names: set):
        if not names:
            return
        data = ("\n".join(sorted(names)) + "\n").encode()
        try:
            self.put_small(self.MANIFEST_PATH, data)
        except Exception:
            pass

    def upload(self, local_file: str, ol_path: str):
        """按文件大小选择通道：小于 80MB 走 OpenList PUT，大文件走百度分片直传。"""
        parent = ol_path.rsplit("/", 1)[0]
        self.mkdir(parent)
        size = os.path.getsize(local_file)
        if size <= 45 * 1024 * 1024:
            with open(local_file, "rb") as f:
                if self.put_small(ol_path, f.read()):
                    return
        baidu_path = BAIDU_ROOT + ol_path[len("/麦动"):]
        self.baidu_upload(local_file, baidu_path)
        self.refresh_dir(parent)


# --------------------------------------------------------------------------- 源站取址 / 下载

def source_request(url: str, timeout=0.0):
    resp = requests.get(url, headers={"Accept": "*/*", "User-Agent": UA}, timeout=timeout or 0)
    resp.raise_for_status()
    return resp


def resolve_source_url(tid: str, tries: int = 8):
    """向源站取直链；跳过已知占位 CDN(wb66.cn 试看片 / ai679.cn 未授权提示片)，返回 (url, host)。"""
    for attempt in range(tries):
        host = SOURCE_HOSTS[(attempt + int(time.time())) % len(SOURCE_HOSTS)]
        try:
            ts = int(time.time())
            params = f"appid={APP_ID}&mac={DEVICE_MAC}_{DEVICE_SN}&sn={DEVICE_SN}&time={ts}&ver=2.0&vn=4.1.3.03281430"
            body = source_request(f"{host}/i.php?{params}&sign={sig_md5(params + APP_KEY)}", timeout=10).text
            token = json.loads(body[body.index("{"):]).get("token")
            if not token:
                continue
            ts = int(time.time())
            p = f"appid={APP_ID}&device={DEVICE_MAC}_{DEVICE_SN}&ish265=0&ls=1&musicno={tid}&resolution=720&sn={DEVICE_SN}&time={ts}&token={token}"
            body = source_request(f"{host}/music/do.php?{p}&sign={sig_md5(p + SDK_KEY)}", timeout=10).text
            data = json.loads(body[body.index("{"):])
            url = data.get("data")
            if not url:
                continue
            cdn_host = urllib.parse.urlparse(url).hostname or ""
            if any(bad in cdn_host for bad in BAD_CDN_HOSTS):
                # 占位 CDN（wb66 试看片 / ai679 未授权提示片），换源重试
                time.sleep(0.3)
                continue
            return url, cdn_host
        except Exception:
            time.sleep(0.4)
    return None, None


def download_file(url: str, dst: str, timeout=300):
    with requests.get(url, headers={"User-Agent": UA}, stream=True, timeout=timeout) as r:
        r.raise_for_status()
        with open(dst, "wb") as f:
            for chunk in r.iter_content(256 * 1024):
                if chunk:
                    f.write(chunk)
    return os.path.getsize(dst)


# --------------------------------------------------------------------------- 主流程

def song_ol_path(filename: str) -> str:
    base = filename.rsplit(".", 1)[0] if "." in filename else filename
    tail = base[-2:]
    bucket = tail if len(tail) == 2 and tail.isdigit() else "00"
    return f"{SONGS_ROOT}/{bucket}/{filename}"


def sync_song(ol: OpenList, tables, kt_file: str, tid: str, filename: str, title: str, workdir: str) -> str:
    if filename.lower().endswith(".ls"):
        # .ls 是 ThunderStone 双音轨音乐容器（解密后非 MPEG-TS），当前在线播放不支持
        return "skip-ls"
    ol_path = song_ol_path(filename)
    if ol.exists(ol_path):
        return "skip"
    enc_path = os.path.join(workdir, filename + ".enc")
    out_path = os.path.join(workdir, filename)
    try:
        cdn_host = ""
        for attempt in range(3):
            url, cdn_host = resolve_source_url(tid)
            if not url:
                return "no-url"
            size = download_file(url, enc_path)
            if is_placeholder(enc_path):
                # 下载到占位/未授权提示片：丢弃并重新取址（换 CDN）
                try:
                    os.remove(enc_path)
                except OSError:
                    pass
                time.sleep(0.5)
                continue
            break
        else:
            return "placeholder-unauth"
        ext = filename.rsplit(".", 1)[-1].lower() if "." in filename else "ts"
        if is_encrypted(enc_path, tables):
            if not decrypt_ts(enc_path, out_path, tables):
                return "decrypt-fail"
            try:
                os.remove(enc_path)
            except OSError:
                pass
        else:
            os.replace(enc_path, out_path)
        if ext in ("ts", "ls", "kls") and not validate_ts(out_path):
            return "invalid-ts"
        ol.upload(out_path, ol_path)
        # 网盘/挂载索引存在最终一致性，重试数次再判定失败
        parent = ol_path.rsplit("/", 1)[0]
        for wait in (0, 2, 4, 6):
            if wait:
                time.sleep(wait)
                ol.refresh_dir(parent)
            # 校验必须绕过 known_files 快照，直查网盘
            if ol.get_file(ol_path) is not None:
                if ol.known_files is not None:
                    ol.known_files.add(filename)
                return "ok %dMB via %s" % (os.path.getsize(out_path) // 1048576, cdn_host)
        return "upload-unverified"
    except Exception as e:
        return "error: %s" % str(e)[:120]
    finally:
        for p in (enc_path, out_path):
            try:
                if os.path.exists(p):
                    os.remove(p)
            except OSError:
                pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", action="store_true", help="上传 muse.db.gz 到 /麦动/muse.db.gz")
    ap.add_argument("--limit", type=int, default=10)
    ap.add_argument("--playlist", action="store_true", help="优先同步歌单/榜单中的歌曲")
    ap.add_argument("--rank", action="store_true", help="同步全部榜单(type=2)歌曲去重后的合集")
    ap.add_argument("--four", action="store_true", help="同步四大天王(张学友/刘德华/郭富城/黎明)歌曲")
    ap.add_argument("--douyin", action="store_true", help="同步抖音相关歌单歌曲")
    ap.add_argument("--red", action="store_true", help="同步红歌(革命/歌颂祖国/军旅)歌曲")
    ap.add_argument("--stock", action="store_true", help="全库存量队列：知名歌手(top200) → 经典老歌/榜单/抖音/红歌 → 高热度 → 其他知名歌手 → 其余")
    ap.add_argument("--tier-max", type=int, default=4, help="--stock 只处理 tier<=N（0 知名歌手top200 / 1 经典老歌榜单抖音红歌 / 2 高热度 / 3 其他知名歌手 / 4 其余）")
    ap.add_argument("--workers", type=int, default=1, help="并发同步数（--rank 时建议 2~3）")
    ap.add_argument("--max", type=int, default=0, help="最多处理前 N 首（0 不限）")
    ap.add_argument("--tid", action="append", default=[])
    ap.add_argument("--db-path", default=os.path.join(os.path.dirname(__file__), "..", "muse.db"))
    ap.add_argument("--kt-file", default=os.path.join(os.path.dirname(__file__), "..", "app/src/main/java/com/local/ktv/TsDecryptor.kt"))
    ap.add_argument("--db-gz", default=os.path.join(os.path.dirname(__file__), "..", "muse.db.gz"))
    ap.add_argument("--workdir", default="/tmp/ktv_sync")
    args = ap.parse_args()

    token = os.environ.get("OPENLIST_TOKEN", "").strip()
    if not token:
        print("缺少环境变量 OPENLIST_TOKEN", file=sys.stderr)
        sys.exit(2)
    os.makedirs(args.workdir, exist_ok=True)
    ol = OpenList(token)
    ol.load_baidu_token()
    ol.mkdir("/麦动")
    ol.mkdir(SONGS_ROOT)

    if args.db:
        if not os.path.exists(args.db_gz):
            print("找不到 %s" % args.db_gz, file=sys.stderr)
            sys.exit(2)
        ol.mkdir("/麦动/songs")
        ol.baidu_upload(args.db_gz, BAIDU_ROOT + "/muse.db.gz")
        print("db uploaded:", ol.exists("/麦动/muse.db.gz"))

    if not args.tid and args.limit <= 0:
        return

    import sqlite3
    con = sqlite3.connect(args.db_path)
    cur = con.cursor()
    rows = []
    if args.tid:
        for tid in args.tid:
            cur.execute("select tid, filename, name from songs where tid=? and deleted_at is null limit 1", (tid,))
            r = cur.fetchone()
            if r:
                rows.append(r)
    else:
        if args.stock:
            if ol.known_files is None:
                ol.preload_known()
            free = ol.baidu_free_bytes()
            if free > 0:
                print("网盘剩余空间 %.1f TB；已存在 %d 首" % (free / 2**40, len(ol.known_files)), flush=True)
            cur.executescript("""
                drop table if exists temp.t_famous_s;
                drop table if exists temp.t_tier1;
                drop table if exists temp.t_tier2;
                drop table if exists temp.t_tier3;
                create temp table t_famous_s as
                    select id from singers where deleted_at is null order by hot_score desc limit 200;
                create temp table t_tier1 as
                    select distinct r.song_id from song_singer_relations r
                    join t_famous_s f on f.id = r.singer_id where r.deleted_at is null;
                create temp table t_tier2 as
                    select distinct ps.song_id from playlist_songs ps
                    join playlists p on p.id = ps.playlist_id
                    where ps.deleted_at is null and p.deleted_at is null
                      and (p.type = 2 or p.name like '%抖音%' or p.name like '%老歌%'
                           or p.name like '%经典%' or p.name like '%怀旧%' or p.name like '%金曲%')
                    union
                    select distinct ps.song_id from playlist_songs ps
                    join songs s on s.id = ps.song_id
                    where ps.deleted_at is null and s.deleted_at is null
                      and (s.tags_str like '%革命歌曲%' or s.tags_str like '%歌颂祖国%'
                           or s.tags_str like '%军旅歌曲%' or s.tags_str like '%红歌%'
                           or s.name like '%红歌%');
                create temp table t_tier3 as
                    select distinct r.song_id from song_singer_relations r
                    join singers g on g.id = r.singer_id
                    where r.deleted_at is null and g.deleted_at is null and g.hot_score >= 1000000;
                create index temp.ix_t1 on t_tier1(song_id);
                create index temp.ix_t2 on t_tier2(song_id);
                create index temp.ix_t3 on t_tier3(song_id);
            """)
            cur.execute(
                "select tid, filename, name, tier from ("
                " select s.tid, s.filename, s.name, s.hot_score,"
                " case when a.song_id is not null then 0"
                "      when b.song_id is not null then 1"
                "      when s.hot_score >= 10000 then 2"
                "      when c.song_id is not null then 3 else 4 end as tier"
                " from songs s"
                " left join t_tier1 a on a.song_id = s.id"
                " left join t_tier2 b on b.song_id = s.id"
                " left join t_tier3 c on c.song_id = s.id"
                " where s.deleted_at is null and s.filename is not null and s.filename != ''"
                " and lower(substr(s.filename, -3)) != '.ls'"
                ") t where tier <= ?"
                " order by tier, hot_score desc",
                (args.tier_max,),
            )
            raw = cur.fetchall()
            rows = []
            stats = {}
            seen_s = set()
            for tid, filename, name, tier in raw:
                if tier > args.tier_max:
                    continue
                if filename in seen_s:
                    continue
                seen_s.add(filename)
                stats[tier] = stats.get(tier, 0) + 1
                rows.append((tid, filename, name))
            print(
                "存量队列 %d 首（文件名去重，tier<=%d）：知名歌手top200=%d，经典老歌/榜单/抖音/红歌=%d，"
                "高热度=%d，其他知名歌手=%d，其余=%d"
                % (len(rows), args.tier_max, stats.get(0, 0), stats.get(1, 0), stats.get(2, 0), stats.get(3, 0), stats.get(4, 0)),
                flush=True,
            )
        elif args.four or args.douyin or args.red:
            parts = []
            if args.four:
                parts.append(
                    "select s.id, s.tid, s.filename, s.name, s.hot_score, 0 as pri from songs s"
                    " join song_singer_relations r on r.song_id = s.id and r.deleted_at is null"
                    " where s.deleted_at is null and r.singer_id in ("
                    "  select id from singers where deleted_at is null and name in"
                    "  ('张学友','刘德华','郭富城','黎明'))"
                )
            if args.douyin:
                parts.append(
                    "select s.id, s.tid, s.filename, s.name, s.hot_score, 1 as pri from songs s"
                    " where s.deleted_at is null and s.id in ("
                    "  select ps.song_id from playlist_songs ps join playlists p on p.id = ps.playlist_id"
                    "  where p.deleted_at is null and ps.deleted_at is null and p.name like '%抖音%')"
                )
            if args.red:
                parts.append(
                    "select s.id, s.tid, s.filename, s.name, s.hot_score, 2 as pri from songs s"
                    " where s.deleted_at is null and (s.tags_str like '%革命歌曲%'"
                    "  or s.tags_str like '%歌颂祖国%' or s.tags_str like '%军旅歌曲%'"
                    "  or s.tags_str like '%红歌%' or s.name like '%红歌%')"
                )
            cur.execute(
                "select tid, filename, name from ("
                + " union ".join(parts)
                + ") t group by filename order by min(pri), max(hot_score) desc"
            )
        elif args.rank:
            cur.execute(
                "select s.tid, s.filename, s.name from songs s where s.deleted_at is null and s.id in ("
                "  select ps.song_id from playlist_songs ps join playlists p on p.id = ps.playlist_id"
                "  where p.type = 2 and p.deleted_at is null and ps.deleted_at is null"
                ") order by s.hot_score desc",
            )
        elif args.playlist:
            cur.execute(
                "select s.tid, s.filename, s.name from songs s join ("
                "  select distinct song_id from playlist_songs where deleted_at is null"
                ") ps on ps.song_id = s.id where s.deleted_at is null order by s.hot_score desc limit ?",
                (args.limit,),
            )
        else:
            cur.execute(
                "select tid, filename, name from songs where deleted_at is null order by hot_score desc limit ?",
                (args.limit,),
            )
        if not args.stock:
            rows = cur.fetchall()

    # 按文件名去重，避免同一首歌在多个榜单重复出现
    seen = set()
    uniq = []
    for tid, filename, name in rows:
        if not filename or filename in seen:
            continue
        seen.add(filename)
        uniq.append((tid, filename, name))
    rows = uniq
    bad_path = os.path.join(args.workdir, "skip_bad.txt")
    bad_files = set()
    if os.path.exists(bad_path):
        try:
            with open(bad_path, encoding="utf-8") as f:
                bad_files = {ln.strip() for ln in f if ln.strip()}
        except OSError:
            bad_files = set()
    if bad_files:
        before = len(rows)
        rows = [r for r in rows if r[1] not in bad_files]
        print("源文件无效跳过 %d 首，剩余待同步 %d 首" % (before - len(rows), len(rows)), flush=True)
    if args.stock and ol.known_files is not None:
        before = len(rows)
        rows = [r for r in rows if r[1] not in ol.known_files]
        print("已存在跳过 %d 首，剩余待同步 %d 首" % (before - len(rows), len(rows)), flush=True)
    if args.max > 0:
        rows = rows[: args.max]

    tables = load_ts_keys(args.kt_file)
    total = len(rows)
    counters = {"ok": 0, "skip": 0, "fail": 0, "done": 0, "manifest_batch": 0}
    failed = []
    lock = __import__("threading").Lock()
    manifest = ol.load_manifest()

    def note_uploaded_locked(filename):
        manifest.add(filename)
        counters["manifest_batch"] += 1
        if counters["manifest_batch"] >= 20:
            ol.save_manifest(manifest)
            counters["manifest_batch"] = 0

    def run_one(idx, tid, filename, name):
        try:
            res = sync_song(ol, tables, args.kt_file, tid, filename, name, args.workdir)
        except Exception as e:  # noqa: BLE001
            res = "exception: %s" % str(e)[:120]
        with lock:
            counters["done"] += 1
            if res == "skip":
                counters["skip"] += 1
                note_uploaded_locked(filename)
            elif res.startswith("ok"):
                counters["ok"] += 1
                note_uploaded_locked(filename)
            elif res == "invalid-ts":
                # 解密后仍不是有效 MPEG-TS：源文件本身不可用，记录后永久跳过，避免每轮重复下载
                counters["skip"] += 1
                bad_files.add(filename)
                with open(bad_path, "a", encoding="utf-8") as bf:
                    bf.write(filename + "\n")
            else:
                counters["fail"] += 1
                failed.append((tid, filename, name, res))
            print(f"[{counters['done']}/{total}] {tid} {name[:20]} -> {res}", flush=True)

    workers = max(1, min(args.workers, 8))
    if workers == 1:
        for i, (tid, filename, name) in enumerate(rows, 1):
            run_one(i, tid, filename, name)
    else:
        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(max_workers=workers) as pool:
            for i, (tid, filename, name) in enumerate(rows, 1):
                pool.submit(run_one, i, tid, filename, name)

    # 失败项再补一遍（此时 source 已退避，多为偶发超时）
    if failed and not args.tid:
        retry_rows = failed[:]
        failed.clear()
        print(f"开始重试 {len(retry_rows)} 首失败歌曲", flush=True)
        for i, (tid, filename, name, _) in enumerate(retry_rows, 1):
            res = sync_song(ol, tables, args.kt_file, tid, filename, name, args.workdir)
            print(f"[重试 {i}/{len(retry_rows)}] {tid} {name[:20]} -> {res}", flush=True)
            if res == "skip":
                counters["skip"] += 1
                manifest.add(filename)
            elif res.startswith("ok"):
                counters["ok"] += 1
                counters["fail"] -= 1
                manifest.add(filename)
            else:
                failed.append((tid, filename, name, res))
        if failed:
            with open(os.path.join(args.workdir, "failed.txt"), "w", encoding="utf-8") as f:
                for tid, filename, name, res in failed:
                    f.write(f"{tid}\t{filename}\t{name}\t{res}\n")
    ol.save_manifest(manifest)
    print(f"完成：成功 {counters['ok']}，已存在跳过 {counters['skip']}，失败 {len(failed)}，清单 {len(manifest)} 首")


if __name__ == "__main__":
    main()
