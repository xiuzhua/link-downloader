package com.videodl.app

import kotlin.math.abs

/** 内置播放器的规则：不碰安卓接口，单元测试直接测（见 PlayerLogicTest） */
internal object PlayerLogic {
    /** 能选的倍速。看网课常用 1.25～2，听不清的用 0.75 */
    val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)

    /** 双击左右两边、键盘左右键跳多远 */
    const val STEP_MS = 10_000L

    fun speedText(v: Float): String =
        (if (v * 10 % 1f == 0f) "%.1f".format(java.util.Locale.ROOT, v) else "%.2f".format(java.util.Locale.ROOT, v)) + "x"

    /** 存下来的倍速：文件坏了、以后选项变了，都回到列表里最接近的那个 */
    fun nearestSpeed(v: Float): Float = if (v.isNaN()) 1f else SPEEDS.minByOrNull { abs(it - v) } ?: 1f

    /** 长按时放多快：平时 2 倍；本来就在 2 倍以上看的，按住要比现在更快 */
    fun holdSpeed(now: Float): Float = if (now < 2f) 2f else 3f

    fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
    }

    /** 上次看到 [saved]，这次从哪开始放。短视频、刚开头、快看完的都从头放 */
    fun resumeAt(saved: Long, duration: Long): Long = when {
        saved < 10_000 -> 0
        duration <= 0 -> saved              // 还不知道多长
        duration < 60_000 || saved > duration - 10_000 || saved > duration * 0.97 -> 0
        else -> saved
    }

    /** 内置播放器只接视频：声音要能切出去接着听，交给手机自己的音乐 App 更合适 */
    fun handles(mime: String): Boolean = mime.startsWith("video/", ignoreCase = true)

    /** 横着划过屏幕宽度的 [fraction]（-1 到 1）：短视频划满整屏是全长，长视频划满整屏是 3 分钟，不然轻轻一划就跳十几分钟 */
    fun dragTo(from: Long, fraction: Float, duration: Long): Long {
        if (duration <= 0) return from
        val span = minOf(duration, 180_000L)
        return (from + (span * fraction).toLong()).coerceIn(0, duration)
    }

    enum class Zone { LEFT, MIDDLE, RIGHT }

    /** 双击落在哪：两边各三分之一是后退、前进，中间是暂停 */
    fun zone(x: Float, width: Float): Zone = when {
        width <= 0f || x in width / 3..width * 2 / 3 -> Zone.MIDDLE
        x < width / 3 -> Zone.LEFT
        else -> Zone.RIGHT
    }

    /** 从屏幕边上开始的划动归系统（返回手势、下拉通知栏和控制中心、上划回桌面），播放器不接，免得一边返回一边乱跳进度 */
    fun fromEdge(x: Float, y: Float, width: Float, height: Float, side: Float, ends: Float): Boolean =
        x < side || x > width - side || y < ends || y > height - ends

    /** 上下划过屏幕高度的 [fraction]，亮度 / 音量从 [from] 变到多少（0 到 1）。划大半个屏幕就能从头调到尾 */
    fun level(from: Float, fraction: Float): Float = (from + fraction * 1.4f).coerceIn(0f, 1f)

    /** 屏幕该怎么转 */
    enum class Turn { LANDSCAPE, PORTRAIT, FREE }

    /**
     * 横着拍的视频在手机上自动横过来，竖着拍的竖着放。平板、折叠屏展开时（最窄的一边 600dp 以上）横竖都看得清，不去转它。
     * [chosen] 是用户点过「旋转」按钮选的，点过就听用户的。
     */
    fun turn(videoW: Int, videoH: Int, smallestDp: Int, chosen: Turn?): Turn = when {
        chosen != null -> chosen
        smallestDp >= 600 || videoW <= 0 || videoH <= 0 -> Turn.FREE
        videoW > videoH -> Turn.LANDSCAPE
        else -> Turn.PORTRAIT
    }

    /** 和视频同名的字幕：「标题 [1080P].mp4」配「标题 [1080P].zh-CN.srt」。返回（文件名，语言），中文排在前面 */
    fun subtitlesOf(video: String, files: List<String>): List<Pair<String, String>> {
        val base = video.substringBeforeLast('.', video)
        if (base.isEmpty()) return emptyList()
        return files.filter { it.startsWith("$base.") && it.substringAfterLast('.').lowercase() in setOf("srt", "vtt") }
            .map { it to it.removePrefix("$base.").substringBeforeLast('.', "") }
            .filter { (_, lang) -> '.' !in lang }          // 「标题.第二集.zh.srt」是另一个视频的
            .sortedWith(compareBy({ !it.second.startsWith("zh", true) }, { it.second }))
    }

    /** 字幕按钮里显示的名字 */
    fun languageName(code: String?): String {
        val c = code.orEmpty()
        return when {
            c.isEmpty() || c == "und" -> "字幕"
            c.startsWith("zh", true) -> if (listOf("hant", "tw", "hk").any { c.contains(it, true) }) "中文（繁体）" else "中文"
            else -> java.util.Locale.forLanguageTag(c).getDisplayLanguage(java.util.Locale.CHINA).ifEmpty { c }
        }
    }
}
