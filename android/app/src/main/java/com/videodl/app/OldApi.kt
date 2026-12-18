package com.videodl.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaCodecInfo
import android.os.Build
import android.net.Uri
import kotlin.math.max

/**
 * 给安卓 7～8 用的替代写法（新系统照旧走原来的接口）。
 */
object OldApi {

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
