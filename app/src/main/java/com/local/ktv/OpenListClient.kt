package com.local.ktv

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * OpenList（pan.admin90.com）直链解析。
 *
 * 网盘目录约定（与批量同步脚本保持一致）：
 *   /麦动/songs/<编号后两位>/<原始文件名>
 * 例如 tid=8762954、filename=8762954.ts -> /麦动/songs/54/8762954.ts
 *
 * OpenList 的 `/api/fs/get` 对公共目录无需登录即可返回带签名的 raw_url，
 * 该地址支持 HTTP Range，可直接交给 ijkplayer 在线播放，不落地本地文件。
 */
object OpenListClient {
    private const val TAG = "OpenListClient"
    const val BASE_URL = "https://pan.admin90.com"
    private const val SONGS_ROOT = "/麦动/songs"
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 6_000

    /** 歌曲在 OpenList 中的路径；信息不足时返回 null。 */
    @JvmStatic
    fun songPath(song: Song): String? {
        val fileName = song.filename?.trim()?.takeIf { it.isNotEmpty() }
            ?: song.id?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it.ts" }
            ?: return null
        val base = fileName.substringBeforeLast('.', fileName)
        val tail = if (base.length >= 2) base.substring(base.length - 2) else ""
        val bucket = if (tail.length == 2 && tail.all { it.isDigit() }) tail else "00"
        return "$SONGS_ROOT/$bucket/$fileName"
    }

    /** 查询歌曲的 OpenList 签名直链；不存在或请求失败返回 null。 */
    @JvmStatic
    fun resolveSongUrl(song: Song): String? = songPath(song)?.let { resolveRawUrl(it) }

    /** 通过公开的 /api/fs/get 获取指定路径的 raw_url。 */
    @JvmStatic
    fun resolveRawUrl(path: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("$BASE_URL/api/fs/get").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }
            val body = JSONObject().put("path", path).toString()
            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Log.i(TAG, "fs/get HTTP $code path=$path")
                return null
            }
            val text = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val json = JSONObject(text)
            if (json.optInt("code") != 200) {
                Log.i(TAG, "fs/get code=${json.optInt("code")} msg=${json.optString("message")} path=$path")
                return null
            }
            val data = json.optJSONObject("data") ?: return null
            if (data.optBoolean("is_dir", false)) return null
            data.optString("raw_url").takeIf { it.startsWith("http", ignoreCase = true) }
        } catch (error: Throwable) {
            Log.i(TAG, "fs/get failed path=$path ${error.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }
}
