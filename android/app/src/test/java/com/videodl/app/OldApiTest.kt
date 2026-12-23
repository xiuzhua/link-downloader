package com.videodl.app

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Calendar

/** 安卓 7 的替代写法。单元测试里 SDK_INT 是 0，走的正是老手机上的那条路 */
class OldApiTest {
    private val java = File(System.getProperty("java.home"), "bin/java").path

    @Test fun waitsForQuickProcess() {
        val p = ProcessBuilder(java, "-version").redirectErrorStream(true).start()
        p.inputStream.use { it.readBytes() }
        assertTrue(OldApi.waitFor(p, 30_000))
        assertFalse(OldApi.isAlive(p))
        assertEquals(0, p.exitValue())
    }

    @Test fun timesOutThenKills() {
        // 一个会一直等着的进程：读标准输入，不给它就不退出
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val src = File(dir, "Wait.java").apply { writeText("class Wait { public static void main(String[] a) throws Exception { System.in.read(); } }") }
            val p = ProcessBuilder(java, src.path).start()
            try {
                assertFalse(OldApi.waitFor(p, 300))
                assertTrue(OldApi.isAlive(p))
            } finally {
                OldApi.destroyForcibly(p)
            }
            assertTrue(OldApi.waitFor(p, 30_000))
            assertFalse(OldApi.isAlive(p))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun logsOutputToFile() {
        val log = File.createTempFile("oldapi", ".log")
        try {
            val p = OldApi.startLogged(ProcessBuilder(java, "-version").redirectErrorStream(true), log)
            assertTrue(OldApi.waitFor(p, 30_000))
            // 老写法是另一个线程在抄，抄完要一点时间
            val until = System.currentTimeMillis() + 10_000
            while (log.length() == 0L && System.currentTimeMillis() < until) Thread.sleep(20)
            assertTrue(log.readText().contains("version"))
        } finally {
            log.delete()
        }
    }

    // 问候语换句用的时间段：不用 java.time，自己按日历算
    @Test fun greetingSlot() {
        val c = Calendar.getInstance().apply { clear(); set(2026, Calendar.FEBRUARY, 7, 8, 30) }
        assertEquals("2026-02-07-morning", Greetings.slot(c))
        c.set(Calendar.HOUR_OF_DAY, 23)
        assertEquals("2026-02-07-late", Greetings.slot(c))
        c.set(2027, Calendar.JANUARY, 1, 0, 5)
        assertEquals("2027-01-01-midnight", Greetings.slot(c))
    }
}
