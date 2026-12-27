package com.local.ktv

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log

/**
 * 麦克风输入激活器。
 *
 * 背景: 电视/投影盒子等设备, 需要某个应用真正打开(占用)麦克风输入通道后,
 * 系统/音频 HAL 才会把外接麦克风的声音路由到扬声器(供 KTV 演唱)。仅持有
 * RECORD_AUDIO 权限而不实际录音是不够的。
 *
 * 做法: 用一个低开销的 [AudioRecord] 常驻打开麦克风并循环读取丢弃数据,
 * 保持输入通道占用(不写文件、不对外暴露声音)。与 MediaRecorder 录音互斥:
 * 开始录音前先 pause, 结束录音后自动 resume。
 *
 * 外接麦克风(USB/耳机麦)热插拔时, 系统会把默认输入路由切到外接设备并使
 * 原 AudioRecord 失效 —— 此时需重建 AudioRecord 并优先占用当前活动输入设备。
 * 因此对外暴露 [restart] 供设备变化监听调用; [setPreferredInput] 支持 Android 8.0+
 * 的 AudioRecord.setPreferredDevice 直接把输入锁定到指定麦克风(优先外接)。
 */
class MicActivator {
    private val tag = "MicActivator"
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var paused = false

    /** 期望优先使用的输入设备; null = 跟随系统默认(自动切到外接)。 */
    @Volatile private var preferredInput: AudioDeviceInfo? = null

    /**
     * 软件麦克风回馈（耳返/外放监听）。
     *
     * 电视/投影盒子上麦克风回馈由系统/功放的**硬件混音**完成（App 只需占住输入通道），
     * 而手机/平板没有这条硬件通路，必须由 App 自己把采集到的 PCM 播放出去，否则
     * “唱歌声音从扬声器回馈”完全听不到。默认由 MainActivity 按设备类型决定是否开启：
     * 手机/平板开、电视/盒子关（避免与硬件混音叠加成双声）。
     */
    @Volatile private var monitorEnabled = false
    @Volatile private var monitorGain = 0.5f
    @Volatile private var monitorTrack: AudioTrack? = null
    private val monitorLock = Any()

    val isActive: Boolean get() = running && !paused

    /** 设置软件回馈开关与增益(0..1)。关闭时立即释放 AudioTrack。 */
    fun setMonitor(enabled: Boolean, gain: Float = monitorGain) {
        monitorEnabled = enabled
        monitorGain = gain.coerceIn(0f, 1f)
        if (!enabled) releaseMonitorTrack()
    }

    /** 只更新回馈增益（麦克风音量变化时调用）。 */
    fun setMonitorGain(gain: Float) {
        monitorGain = gain.coerceIn(0f, 1f)
    }

    /** 打开麦克风并保持占用。失败静默(设备无麦克风时不影响 App 使用)。 */
    @Synchronized
    fun start() {
        if (running) return
        running = true
        paused = false
        spawnThread()
    }

    /** 输入设备发生变化(外接麦克风插入/拔出等)时重建 AudioRecord, 跟随新路由。 */
    @Synchronized
    fun restart() {
        if (!running || paused) return
        releaseInternal()
        thread?.interrupt()
        thread = null
        spawnThread()
    }

    /** 指定首选输入设备(传入 null 恢复跟随系统默认)。 */
    @Synchronized
    fun setPreferredInput(device: AudioDeviceInfo?) {
        preferredInput = device
        restart()
    }

    @Synchronized
    private fun spawnThread() {
        thread = Thread({ readLoop() }, "mic-activator").also { it.isDaemon = true; it.start() }
    }

    /** 暂停占用(例如要使用 MediaRecorder 录音时), 保留重开能力。 */
    @Synchronized
    fun pause() {
        if (!running) return
        paused = true
        releaseInternal()
        thread?.interrupt()
        thread = null
    }

    /** 恢复占用。 */
    @Synchronized
    fun resume() {
        if (!running) return
        if (!paused) return
        paused = false
        spawnThread()
    }

    /** 彻底停止(不再自动恢复)。 */
    @Synchronized
    fun stop() {
        running = false
        paused = false
        releaseInternal()
        thread?.interrupt()
        thread = null
    }

    // RECORD_AUDIO 由调用方(MainActivity)在启用麦克风前申请并校验；此处捕获所有异常，
    // 未授权时 AudioRecord 抛 SecurityException 只会在日志中等 5 秒重试，不会影响 App。
    @android.annotation.SuppressLint("MissingPermission")
    private fun readLoop() {
        var consecutiveFails = 0
        while (running && !paused) {
            var recorder: AudioRecord? = null
            try {
                val minBuffer = AudioRecord.getMinBufferSize(
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minBuffer <= 0) {
                    // 无可用输入配置(可能无麦克风) → 稍后重试。
                    sleepQuietly(5000)
                    continue
                }
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuffer.coerceAtLeast(4096) * 2,
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    sleepQuietly(5000)
                    continue
                }
                // Android 8.0+: 指定首选输入设备(如刚插入的外接麦克风), 避免仍占用内建。
                val target = preferredInput
                if (target != null && android.os.Build.VERSION.SDK_INT >= 26) {
                    runCatching { recorder.setPreferredDevice(target) }
                }
                record = recorder
                recorder.startRecording()
                // 4KB≈128ms 的回馈延迟对耳返来说太钝；2KB≈64ms 更跟手，纯占通道时开销同样可忽略。
                val buffer = ByteArray(minBuffer.coerceAtLeast(2048))
                consecutiveFails = 0
                while (running && !paused) {
                    // 纯占通道时丢弃读到的数据；开启软件回馈时把 PCM 写到扬声器。
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read < 0) {
                        if (++consecutiveFails > 5) break
                        sleepQuietly(200)
                    } else {
                        consecutiveFails = 0
                        if (read > 0) writeMonitor(buffer, read)
                    }
                }
            } catch (e: Throwable) {
                Log.w(tag, "mic keep-alive error: ${e.message}")
                sleepQuietly(5000)
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                if (record === recorder) record = null
                releaseMonitorTrack()
            }
        }
    }

    /** 把采集到的 PCM 缩放后写入 AudioTrack，实现手机/平板上的软件回馈。 */
    private fun writeMonitor(buffer: ByteArray, length: Int) {
        if (!monitorEnabled || paused || !running) return
        val usable = length and 1.inv()
        if (usable <= 0) return
        scalePcm16InPlace(buffer, usable, monitorGain)
        synchronized(monitorLock) {
            if (!monitorEnabled || paused || !running) return
            var track = monitorTrack
            if (track == null) {
                track = openMonitorTrack()
                monitorTrack = track
                if (track != null) runCatching { track.play() }
            }
            if (track != null) runCatching { track.write(buffer, 0, usable) }
        }
    }

    /** 16kHz 单声道 PCM 输出；使用最老的 AudioTrack 构造器以兼容 minSdk 19。 */
    @Suppress("DEPRECATION")
    private fun openMonitorTrack(): AudioTrack? = runCatching {
        val minBuffer = AudioTrack.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return@runCatching null
        val size = maxOf(minBuffer * 2, 4096)
        val track = AudioTrack(
            AudioManager.STREAM_MUSIC,
            16000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            size,
            AudioTrack.MODE_STREAM,
        )
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            null
        } else {
            track
        }
    }.getOrNull()

    private fun releaseMonitorTrack() {
        synchronized(monitorLock) {
            val track = monitorTrack
            monitorTrack = null
            if (track != null) {
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.release() }
            }
        }
    }

    private fun releaseInternal() {
        val r = record
        record = null
        runCatching { r?.stop() }
        runCatching { r?.release() }
        releaseMonitorTrack()
    }

    private fun sleepQuietly(ms: Long) {
        try { Thread.sleep(ms) } catch (ignored: InterruptedException) { Thread.currentThread().interrupt() }
    }

    companion object {
        /**
         * 就地缩放 16bit 小端 PCM（用于软件回馈增益/软限幅）。纯函数，便于 JVM 单测。
         * [length] 按 2 字节对齐，末尾残留单字节不动。
         */
        @JvmStatic
        fun scalePcm16InPlace(buffer: ByteArray, length: Int, gain: Float) {
            val g = gain.coerceIn(0f, 1f)
            if (g == 1f) return
            var i = 0
            while (i + 1 < length) {
                val sample = ((buffer[i].toInt() and 0xff) or (buffer[i + 1].toInt() shl 8)).toShort().toInt()
                val scaled = (sample * g).toInt().coerceIn(-32768, 32767)
                buffer[i] = (scaled and 0xff).toByte()
                buffer[i + 1] = ((scaled shr 8) and 0xff).toByte()
                i += 2
            }
        }
    }
}

