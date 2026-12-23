package com.videodl.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaCodecInfo
import android.net.Uri
import android.os.Build
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * 给安卓 7～9 用的替代写法（新系统照旧走原来的接口）。
 * 这里的进程函数不碰安卓自己的接口，电脑上跑单元测试时（SDK_INT 是 0）走的就是老写法，也能测。
 */
object OldApi {

    /** 浅色主题给 SystemBarStyle.light 的 darkScrim：安卓 8 以前导航栏的按键只能是白色，垫一层半透明深色才看得见（新系统不用它） */
    const val NAV_SCRIM = 0x801B1B1B.toInt()

    /** 进程还在跑？Process.isAlive 安卓 8 才有：以前问 exitValue()，没退出时它抛异常 */
    fun isAlive(p: Process): Boolean {
        if (Build.VERSION.SDK_INT >= 26) return p.isAlive
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    /** 最多等 [ms] 毫秒，退出了返回 true。Process.waitFor(超时) 安卓 8 才有：以前每 50 毫秒看一次 */
    fun waitFor(p: Process, ms: Long): Boolean {
        if (Build.VERSION.SDK_INT >= 26) return p.waitFor(ms, TimeUnit.MILLISECONDS)
        val end = System.nanoTime() + ms * 1_000_000
        while (isAlive(p)) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return false
            Thread.sleep(minOf(50L, left))          // 和 waitFor 一样：线程被打断时抛 InterruptedException
        }
        return true
    }

    /** 强制结束。destroyForcibly 安卓 8 才有；安卓 7 的 destroy 本来就是直接杀掉 */
    fun destroyForcibly(p: Process) {
        if (Build.VERSION.SDK_INT >= 26) p.destroyForcibly() else p.destroy()
    }

    /**
     * 启动进程，它说的话（标准输出，调用方一般已经 redirectErrorStream）写进 [log]。
     * ProcessBuilder.redirectOutput(File) 安卓 8 才有：以前开一个线程把输出抄进文件（不及时读走的话，话一多它会卡住等）
     */
    fun startLogged(pb: ProcessBuilder, log: File): Process {
        if (Build.VERSION.SDK_INT >= 26) return pb.redirectOutput(log).start()
        val p = pb.start()
        thread(name = "proc-log", isDaemon = true) {
            runCatching { p.inputStream.use { input -> log.outputStream().use { input.copyTo(it) } } }
        }
        return p
    }

    /** 纯软件编解码器？安卓 10 起系统直接告诉；以前按名字猜（和 ExoPlayer 的猜法一样） */
    fun isSoftwareOnly(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isSoftwareOnly
        val n = info.name.lowercase()
        if (n.startsWith("arc.")) return false          // Chromebook 上转给系统的硬件编解码器
        return n.startsWith("omx.google.") || n.startsWith("omx.ffmpeg.") ||
            (n.startsWith("omx.sec.") && n.contains(".sw.")) || n == "omx.qcom.video.decoder.hevcswvdec" ||
            n.startsWith("c2.android.") || n.startsWith("c2.google.") || (!n.startsWith("omx.") && !n.startsWith("c2."))
    }

    /** 硬件编解码器？安卓 10 起系统直接告诉；以前当成「不是纯软件的」 */
    fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !isSoftwareOnly(info)

    /** 安卓 9 以前没有 ImageDecoder：用 BitmapFactory 读成软件位图，按 EXIF 方向转正，最长边缩到 maxSide 以内 */
    fun decodeImage(ctx: Context, uri: Uri, maxSide: Int): Bitmap {
        val r = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (r.openInputStream(uri) ?: error("打不开图片")).use { BitmapFactory.decodeStream(it, null, bounds) }     // 只读尺寸，返回的是 null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("读不出图片")
        var sample = 1                          // 先按 2 的倍数粗缩，省内存
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = r.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: error("读不出图片")
        val orient = runCatching {
            r.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val m = Matrix()
        when (orient) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f)
        }
        val side = max(bmp.width, bmp.height)
        if (side > maxSide) { val k = maxSide.toFloat() / side; m.postScale(k, k) }
        if (m.isIdentity) return bmp
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (out !== bmp) bmp.recycle()
        return out
    }
}
