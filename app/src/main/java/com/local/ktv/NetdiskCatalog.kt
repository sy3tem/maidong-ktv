package com.local.ktv

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 网盘曲库清单（OpenList `/麦动/index.txt`）。
 *
 * 同步脚本每上传成功一首歌，就把文件名追加进该清单并覆盖上传；App 启动/进入
 * “网盘”页时拉取清单，即可在不逐首探测 OpenList 的前提下知道哪些歌可直接在线播放。
 * 清单每行一个文件名，例如 `7409059.ts`。
 */
object NetdiskCatalog {
    private const val TAG = "NetdiskCatalog"
    private const val INDEX_PATH = "/麦动/index.txt"
    private const val CACHE_FILE = "netdisk_index.txt"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val REFRESH_INTERVAL_MS = 5 * 60 * 1000L

    private val names = java.util.Collections.synchronizedSet(HashSet<String>())

    @Volatile
    var lastRefreshAt: Long = 0L
        private set

    @Volatile
    private var cacheLoaded = false

    fun count(): Int = names.size

    fun isNetdisk(filename: String?): Boolean =
        !filename.isNullOrEmpty() && names.contains(filename)

    fun snapshot(): Set<String> = synchronized(names) { HashSet(names) }

    /** 读取本地缓存（只读磁盘，快，可以在主线程调用）。 */
    fun loadCache(context: Context) {
        if (cacheLoaded) return
        cacheLoaded = true
        runCatching {
            val f = File(context.filesDir, CACHE_FILE)
            if (f.isFile) {
                val set = f.readLines(Charsets.UTF_8)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                synchronized(names) {
                    names.clear()
                    names.addAll(set)
                }
                Log.i(TAG, "cache loaded: ${names.size}")
            }
        }
    }

    /** 从 OpenList 拉取 index.txt 并覆盖本地缓存；阻塞，请在 io 线程调用。 */
    fun refresh(context: Context, force: Boolean = false): Boolean {
        if (!force && lastRefreshAt > 0 && System.currentTimeMillis() - lastRefreshAt < REFRESH_INTERVAL_MS) {
            return false
        }
        var conn: HttpURLConnection? = null
        return try {
            val raw = OpenListClient.resolveRawUrl(INDEX_PATH) ?: return false
            conn = (URL(raw).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return false
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val set = text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toHashSet()
            if (set.isEmpty()) return false
            val changed = synchronized(names) {
                val different = names != set
                names.clear()
                names.addAll(set)
                different
            }
            lastRefreshAt = System.currentTimeMillis()
            cacheLoaded = true
            runCatching {
                File(context.filesDir, CACHE_FILE).writeText(set.joinToString("\n") + "\n")
            }
            Log.i(TAG, "refreshed: ${names.size} changed=$changed")
            changed
        } catch (t: Throwable) {
            Log.i(TAG, "refresh failed: ${t.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }
}
