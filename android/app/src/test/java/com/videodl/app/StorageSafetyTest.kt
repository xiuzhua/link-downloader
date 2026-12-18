package com.videodl.app

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class StorageSafetyTest {
    @Test fun onlyRemoveOurOwnUnchangedMarker() {
        var file: String? = "original"
        var mine: String? = null
        val removed = mutableListOf<String?>()
        fun hide(on: Boolean) {
            mine = Storage.syncMarker(on, mine, file != null,
                create = { "created".also { file = it } },
                current = { file },
                remove = { removed.add(file); file = null; true })
        }

        hide(false)
        hide(true)
        hide(false)
        assertEquals("original", file)
        file = null
        hide(true)
        hide(true)
        hide(false)
        assertNull(file)
        hide(true)
        file = "replacement"
        hide(false)
        assertEquals("replacement", file)
        assertEquals(listOf("created"), removed)
    }

    @Test fun unknownIdentityOrFailedRemoval() {
        val failDelete = { error("不该删除") }
        assertNull(Storage.syncMarker(false, "ours", true, { null }, { null }, failDelete))
        assertNull(Storage.syncMarker(true, null, false, { null }, { "other" }, failDelete))
        assertEquals("ours", Storage.syncMarker(false, "ours", true, { null }, { "ours" }, { false }))
    }

    @Test fun noSuccessOnDeniedWriteOrZeroPublishedRows() {
        for (mode in listOf("denied", "write", "zero", "publish", "success")) {
            val files = mutableSetOf("other-task", "user", "pending")
            val result = runCatching {
                Storage.publishPending(write = {
                    if (mode == "denied") throw SecurityException()
                    if (mode == "write") throw IOException()
                }, publish = {
                    if (mode == "publish") throw IOException()
                    if (mode == "zero") 0 else 1
                }, discard = { files.remove("pending") })
            }
            assertEquals(mode, mode == "success", result.isSuccess)
            assertEquals(mode, mode == "success", "pending" in files)
            assertTrue(files.containsAll(listOf("other-task", "user")))
        }
    }

    // 安卓 7–9 直接写文件时同名加「 (1)」，和安卓 10+ 媒体库一样
    @Test fun legacyNumberedNames() {
        assertEquals("a.mp4", Storage.numberedName("a.mp4", 0))
        assertEquals("a (1).mp4", Storage.numberedName("a.mp4", 1))
        assertEquals("视频 [1080P] (2).mp4", Storage.numberedName("视频 [1080P].mp4", 2))
        assertEquals("a.b (3).xml", Storage.numberedName("a.b.xml", 3))
        assertEquals("noext (1)", Storage.numberedName("noext", 1))
        assertEquals(".nomedia (1)", Storage.numberedName(".nomedia", 1))
    }
}
