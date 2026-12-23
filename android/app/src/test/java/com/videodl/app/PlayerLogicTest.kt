package com.videodl.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 内置播放器的规则（PlayerLogic）和记住位置的清理。真的播放要在手机上看 */
class PlayerLogicTest {
    private val min = 60_000L

    @Test
    fun speeds() {
        assertEquals(listOf("0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "1.75x", "2.0x", "2.5x", "3.0x"), PlayerLogic.SPEEDS.map { PlayerLogic.speedText(it) })
        assertEquals(1.25f, PlayerLogic.nearestSpeed(1.3f))
        assertEquals(3f, PlayerLogic.nearestSpeed(16f))
        assertEquals(1f, PlayerLogic.nearestSpeed(Float.NaN))
        assertEquals(2f, PlayerLogic.holdSpeed(1.5f))
        assertEquals("本来就两倍，按住要更快", 3f, PlayerLogic.holdSpeed(2f))
    }

    @Test
    fun clock() {
        assertEquals("00:00", PlayerLogic.clock(-5))
        assertEquals("01:05", PlayerLogic.clock(65_999))
        assertEquals("1:00:00", PlayerLogic.clock(3_600_000))
    }

    @Test
    fun resume() {
        assertEquals("刚开头的不接", 0, PlayerLogic.resumeAt(9_000, 40 * min))
        assertEquals(12 * min, PlayerLogic.resumeAt(12 * min, 40 * min))
        assertEquals("短视频从头放", 0, PlayerLogic.resumeAt(30_000, 59_000))
        assertEquals("快看完了从头放", 0, PlayerLogic.resumeAt(40 * min - 5_000, 40 * min))
        assertEquals("片尾也算看完", 0, PlayerLogic.resumeAt(117 * min, 120 * min))
        assertEquals("还不知道多长：先接上", 12 * min, PlayerLogic.resumeAt(12 * min, 0))
    }

    @Test
    fun whichFiles() {
        assertTrue(PlayerLogic.handles("video/mp4"))
        assertTrue(PlayerLogic.handles("video/*"))
        for (m in listOf("audio/mp4", "image/gif", "text/csv", "application/zip", "*/*", "")) assertFalse(m, PlayerLogic.handles(m))
    }

    @Test
    fun drag() {
        assertEquals("短视频：划半屏走一半", min / 2, PlayerLogic.dragTo(0, 0.5f, min))
        assertEquals("长视频：划满整屏三分钟", 13 * min, PlayerLogic.dragTo(10 * min, 1f, 120 * min))
        assertEquals(0, PlayerLogic.dragTo(5_000, -1f, 120 * min))
        assertEquals(120 * min, PlayerLogic.dragTo(119 * min, 1f, 120 * min))
        assertEquals("不知道多长时不动", 5_000, PlayerLogic.dragTo(5_000, 1f, 0))
    }

    @Test
    fun touch() {
        assertEquals(PlayerLogic.Zone.LEFT, PlayerLogic.zone(100f, 900f))
        assertEquals(PlayerLogic.Zone.MIDDLE, PlayerLogic.zone(450f, 900f))
        assertEquals(PlayerLogic.Zone.RIGHT, PlayerLogic.zone(700f, 900f))
        fun edge(x: Float, y: Float) = PlayerLogic.fromEdge(x, y, 1000f, 500f, 24f, 40f)
        assertTrue("左边缘是返回手势", edge(10f, 250f))
        assertTrue(edge(990f, 250f))
        assertTrue("顶上是控制中心", edge(500f, 20f))
        assertTrue("底下是回桌面", edge(500f, 480f))
        assertFalse(edge(500f, 250f))
        assertEquals(1f, PlayerLogic.level(0.5f, 0.9f))
        assertEquals(0f, PlayerLogic.level(0.5f, -0.9f))
    }

    @Test
    fun turn() {
        val phone = 392
        assertEquals(PlayerLogic.Turn.LANDSCAPE, PlayerLogic.turn(1920, 1080, phone, null))
        assertEquals(PlayerLogic.Turn.PORTRAIT, PlayerLogic.turn(1080, 1920, phone, null))
        assertEquals("平板、展开的折叠屏不转", PlayerLogic.Turn.FREE, PlayerLogic.turn(1920, 1080, 700, null))
        assertEquals("还不知道画面多大时不转", PlayerLogic.Turn.FREE, PlayerLogic.turn(0, 0, phone, null))
        assertEquals("自己选过的听自己的", PlayerLogic.Turn.PORTRAIT, PlayerLogic.turn(1920, 1080, phone, PlayerLogic.Turn.PORTRAIT))
    }

    @Test
    fun subtitles() {
        val files = listOf("课 1 [1080P].en.srt", "课 1 [1080P].zh-CN.srt", "课 1 [1080P].zh-CN.xml", "课 10 [1080P].zh-CN.srt",
            "课 1 [1080P].第二版.zh.srt", "课 1 [1080P].srt")
        assertEquals("中文排第一；没写语言的同名字幕也要，别的视频的不要",
            listOf("课 1 [1080P].zh-CN.srt" to "zh-CN", "课 1 [1080P].srt" to "", "课 1 [1080P].en.srt" to "en"),
            PlayerLogic.subtitlesOf("课 1 [1080P].mp4", files))
        assertEquals(emptyList<Any>(), PlayerLogic.subtitlesOf("", files))
        assertEquals("中文", PlayerLogic.languageName("zh-CN"))
        assertEquals("中文（繁体）", PlayerLogic.languageName("zh-Hant"))
        assertEquals("字幕", PlayerLogic.languageName(null))
        assertEquals("英语", PlayerLogic.languageName("en"))
    }

    @Test
    fun keepsOnlyRecentPositions() {
        val all = (1..5).associate { "at:$it" to "1000|$it" }
        assertEquals(listOf("at:2", "at:1"), PlayerPrefs.stale(all, 3))
        assertEquals(emptyList<String>(), PlayerPrefs.stale(all, 5))
        assertEquals("坏掉的先清", listOf("at:x"), PlayerPrefs.stale(all + ("at:x" to "坏的"), 5))
    }

    @Test
    fun manifest() {          // 单元测试在 android/app 里跑
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val player = manifest.substringAfter("android:name=\".PlayerActivity\"").substringBefore("/>")
        assertTrue(player.contains("android:exported=\"false\""))
        for (c in listOf("orientation", "screenSize", "smallestScreenSize", "screenLayout")) assertTrue("折叠屏开合不能重建：$c", player.contains(c))
    }
}
