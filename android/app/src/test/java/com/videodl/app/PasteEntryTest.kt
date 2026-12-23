package com.videodl.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 下拉栏按钮「粘贴并解析」：什么时候读剪贴板（PasteWhenFocused），和清单、资源里写的对不对得上 */
class PasteEntryTest {
    private var focused = false
    private var clip = ""
    private var reads = 0
    private val timers = ArrayDeque<() -> Unit>()
    private val got = mutableListOf<String>()
    private val paste = PasteWhenFocused({ focused }, { reads++; clip }, { _, run -> timers.addLast(run) }, { got += it })

    private fun focus(on: Boolean) { focused = on; paste.focusChanged(on) }
    private fun runTimers() { while (timers.isNotEmpty()) timers.removeFirst()() }

    @Test
    fun neverReadsBeforeFocus() {
        clip = "https://b23.tv/x"
        paste.request()
        assertEquals("安卓 10 起没有焦点时读到的是空的，读了也白读", 0, reads)
        focus(true)
        assertEquals(listOf("https://b23.tv/x"), got)
        focus(false); focus(true)
        assertEquals("一次点击只解析一遍", 1, got.size)
    }

    @Test
    fun alreadyInFront() {
        focused = true
        clip = "https://b23.tv/x"
        paste.request()
        assertEquals("软件本来就开着，不会再有拿到焦点的通知", listOf("https://b23.tv/x"), got)
    }

    @Test
    fun waitsForSlowClipboard() {
        paste.request()
        focus(true)
        assertEquals(emptyList<String>(), got)
        clip = "https://b23.tv/x"
        runTimers()
        assertEquals(listOf("https://b23.tv/x"), got)
    }

    @Test
    fun givesUpOnEmptyClipboard() {
        paste.request()
        focus(true)
        runTimers()
        assertEquals("说一声剪贴板是空的，不能没反应", listOf(""), got)
        assertEquals(PasteWhenFocused.TRIES, reads)
    }

    @Test
    fun losingFocusPausesTheWait() {
        paste.request()
        focus(true)
        focused = false          // 又被系统的窗口盖住了
        clip = "https://b23.tv/x"
        runTimers()
        assertEquals(emptyList<String>(), got)
        focus(true)
        assertEquals(1, got.size)
    }

    @Test
    fun twoTapsParseOnce() {
        paste.request()
        focus(true)
        paste.request()
        clip = "https://b23.tv/x"
        runTimers()
        assertEquals(1, got.size)
    }

    @Test
    fun opensNormally() {
        focus(true)
        assertEquals("自己打开软件时不碰剪贴板", 0, reads)
    }

    // 单元测试在 android/app 里跑
    private fun main(path: String) = File("src/main/$path").readText()

    @Test
    fun manifestAndResources() {
        val manifest = main("AndroidManifest.xml")
        val shortcuts = main("res/xml/shortcuts.xml")
        val app = Regex("applicationId = \"([^\"]+)\"").find(File("build.gradle.kts").readText())!!.groupValues[1]
        assertTrue(shortcuts.contains("android:action=\"${PasteEntry.ACTION}\""))
        assertTrue("桌面菜单里包名是写死的", shortcuts.contains("android:targetPackage=\"$app\""))
        assertTrue(main("res/values/paste_entry.xml").contains(">${PasteEntry.LABEL}<"))
        val tile = manifest.substringAfter("android:name=\".PasteTileService\"").substringBefore("</service>")
        assertTrue("别的应用不能绑定", tile.contains("android.permission.BIND_QUICK_SETTINGS_TILE"))
        assertTrue(tile.contains("android.service.quicksettings.action.QS_TILE"))
    }

    @Test
    fun stepsNameTheRealThings() {
        assertTrue(tileSteps(true).contains("控制中心"))
        assertFalse(tileSteps(false).contains("控制中心"))
        for (s in listOf(true, false)) assertTrue(tileSteps(s).contains(PasteEntry.LABEL))
    }
}
