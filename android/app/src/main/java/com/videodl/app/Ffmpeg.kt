package com.videodl.app

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

/**
 * 随 App 带的 FFmpeg（tools/build_ffmpeg_android.sh 从官方源码编译，LGPL，只开合并、转封装、转音频用的部分）。
 * 和网盘引擎一样是一个可执行文件，叫 libffmpeg.so，安装时解压到 nativeLibraryDir 才能运行。
 *
 * 用它代替系统的 MediaMuxer：安卓 7～9 的 MediaMuxer 装不了 Opus、VP9、AV1，HLS 拼出来的 TS 时间一跳就报错；
 * FFmpeg 在哪个版本上都一样。找不到或者运行失败时，调用方再退回 MediaMuxer（见 [Muxer]）。
 */
object Ffmpeg {
    private const val TAG = "Ffmpeg"
    private var exe: File? = null

    fun attach(ctx: Context) {
        exe = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so").takeIf { it.isFile }
        if (exe == null) Log.w(TAG, "没有找到 libffmpeg.so，合并改用系统 MediaMuxer")
    }

    val available: Boolean get() = exe?.isFile == true

    class Failed(message: String) : Exception(message)

    /**
     * 运行一次。不重新编码视频，一般几秒就好。
     * [durationUs]：输入有多长（知道的话），配合 [onProgress] 报 0～1 的进度；[isCancelled]：用户点了取消就结束进程。
     * 失败抛 [Failed]（带 FFmpeg 最后几行错误），取消抛 CancellationException；输出文件由调用方删。
     */
    fun run(args: List<String>, durationUs: Long = 0, onProgress: ((Float) -> Unit)? = null,
            isCancelled: () -> Boolean = { false }) {
        val bin = exe ?: throw Failed("没有 FFmpeg")
        val cmd = listOf(bin.path, "-hide_banner", "-nostdin", "-nostats", "-y", "-loglevel", "error",
            "-progress", "pipe:1") + args
        val p = ProcessBuilder(cmd).start()
        runCatching { p.outputStream.close() }
        val errors = ArrayDeque<String>()
        val errReader = thread(name = "ffmpeg-err", isDaemon = true) {
            runCatching {
                p.errorStream.bufferedReader().forEachLine { line ->
                    synchronized(errors) {
                        errors.addLast(line)
                        if (errors.size > 20) errors.removeFirst()
                    }
                }
            }
        }
        val outReader = thread(name = "ffmpeg-progress", isDaemon = true) {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { line ->
                    // -progress 每半秒写一组 key=value；out_time_us 是已经处理到的时间
                    if (onProgress != null && durationUs > 0 && line.startsWith("out_time_us=")) {
                        line.substringAfter('=').toLongOrNull()?.let { onProgress((it.toFloat() / durationUs).coerceIn(0f, 1f)) }
                    }
                }
            }
        }
        // 安卓 7 没有 Process.isAlive / waitFor(超时)：用 exitValue() 轮询，顺便看用户有没有取消
        var code: Int? = null
        while (code == null) {
            code = runCatching { p.exitValue() }.getOrNull()
            if (code != null) break
            if (isCancelled()) {
                p.destroy()
                runCatching { p.waitFor() }
                throw CancellationException("已取消")
            }
            Thread.sleep(100)
        }
        errReader.join(2000)
        outReader.join(2000)
        if (code != 0) {
            val tail = synchronized(errors) { errors.joinToString("\n") }.trim()
            Log.w(TAG, "FFmpeg 退出码 $code：${tail.takeLast(500)}")
            throw Failed(tail.lineSequence().lastOrNull { it.isNotBlank() } ?: "FFmpeg 出错（$code）")
        }
    }

    /** 分开下载的视频和声音装进一个文件（不重新编码）。[webm]：VP9 / AV1 + Opus 存成 WebM */
    fun merge(video: File, audio: File, out: File, webm: Boolean, isCancelled: () -> Boolean) =
        run(listOf("-i", video.path, "-i", audio.path, "-map", "0:v:0", "-map", "1:a:0", "-c", "copy") +
            container(out, webm) + out.path, isCancelled = isCancelled)

    /** 一个文件重新装进 MP4（HLS 的 TS → MP4）。[audioOnly]：只要声音，存成 M4A */
    fun remux(input: File, out: File, audioOnly: Boolean, isCancelled: () -> Boolean) =
        run(listOf("-i", input.path) +
            (if (audioOnly) listOf("-map", "0:a:0", "-vn") else listOf("-map", "0:v:0", "-map", "0:a:0?")) +
            listOf("-c", "copy", "-dn", "-sn") + container(out, false) + out.path, isCancelled = isCancelled)

    /**
     * 只要声音，转成 [format]：flac（无损音轨转存，不重新编码）、m4a（AAC 原样装进 M4A）、mp3（LAME，V0 最高音质的可变码率）。
     */
    fun toAudio(input: File, out: File, format: String, durationUs: Long = 0, onProgress: ((Float) -> Unit)? = null,
                isCancelled: () -> Boolean = { false }) {
        val codec = when (format) {
            "flac" -> listOf("-c:a", "copy", "-f", "flac")
            "mp3" -> listOf("-c:a", "libmp3lame", "-q:a", "0", "-id3v2_version", "3")
            "m4a" -> listOf("-c:a", "copy", "-f", "ipod", "-movflags", "+faststart")
            else -> throw Failed("不支持转成 $format")
        }
        run(listOf("-i", input.path, "-map", "0:a:0", "-vn", "-sn", "-dn", "-map_metadata", "0") + codec + out.path,
            durationUs, onProgress, isCancelled)
    }

    private fun container(out: File, webm: Boolean) =
        if (webm || out.extension == "webm") listOf("-f", "webm")
        else listOf("-f", if (out.extension == "m4a") "ipod" else "mp4", "-movflags", "+faststart")
}
