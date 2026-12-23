package com.videodl.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/*
 * 定时下载、追更的规则（ScheduleRules.kt）：不靠手机系统，在电脑上就能测。
 * 闹钟响没响、后台任务跑没跑、各家系统拦不拦，要在手机上看（见 Scheduler.kt 开头）。
 */

private val BEIJING: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

/** 北京时间的某一刻 */
private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long = Calendar.getInstance(BEIJING).run {
    clear()
    set(y, mo - 1, d, h, mi, s)
    timeInMillis
}

class StartRuleTest {
    @Test fun dueNeedsEveryCondition() {
        val t = at(2026, 12, 24, 2, 0)
        val timeOnly = StartRule(at = t)
        assertFalse(timeOnly.due(t - 60_000, unmetered = true, charging = true))
        assertTrue("差半分钟以内算到点", timeOnly.due(t - 20_000, unmetered = false, charging = false))
        assertTrue(timeOnly.due(t + 3_600_000, unmetered = false, charging = false))

        val idle = StartRule(idle = true)
        assertFalse(idle.due(t, unmetered = true, charging = false))
        assertFalse(idle.due(t, unmetered = false, charging = true))
        assertTrue(idle.due(t, unmetered = true, charging = true))

        val both = StartRule(at = t, idle = true)
        assertFalse("时间没到", both.due(t - 3_600_000, unmetered = true, charging = true))
        assertFalse("没充电", both.due(t + 1, unmetered = true, charging = false))
        assertTrue(both.due(t + 1, unmetered = true, charging = true))
    }

    @Test fun waits() {
        assertFalse(StartRule().waits)
        assertTrue(StartRule(at = 5).waits)
        assertTrue(StartRule(idle = true).waits)
        assertTrue("追更找到的：已经可以开始", StartRule.NOW.waits && StartRule.NOW.due(1000, unmetered = false, charging = false))
    }
}

class ClockRulesTest {
    @Test fun nextAtTodayOrTomorrow() {
        val now = at(2026, 12, 23, 1, 30)
        assertEquals(at(2026, 12, 23, 2, 0), ClockRules.nextAt(2, 0, now, BEIJING))
        assertEquals("已经过了：明天的", at(2026, 12, 24, 1, 0), ClockRules.nextAt(1, 0, now, BEIJING))
        assertEquals("离现在不到 1 分钟：也算明天的", at(2026, 12, 24, 1, 30), ClockRules.nextAt(1, 30, at(2026, 12, 23, 1, 29, 30), BEIJING))
        assertEquals("跨月、跨年", at(2027, 1, 1, 0, 5), ClockRules.nextAt(0, 5, at(2026, 12, 31, 23, 59), BEIJING))
    }

    @Test fun laterRoundsToMinute() {
        assertEquals(at(2026, 12, 23, 2, 30), ClockRules.later(60, at(2026, 12, 23, 1, 30, 45)))
    }

    @Test fun moments() {
        val now = at(2026, 12, 23, 22, 0)
        assertEquals("23:00", ClockRules.moment(at(2026, 12, 23, 23, 0), now, BEIJING))
        assertEquals("明天 02:00", ClockRules.moment(at(2026, 12, 24, 2, 0), now, BEIJING))
        assertEquals("后天 07:05", ClockRules.moment(at(2026, 12, 25, 7, 5), now, BEIJING))
        assertEquals("昨天 21:00", ClockRules.moment(at(2026, 12, 22, 21, 0), now, BEIJING))
        assertEquals("12月28日 02:00", ClockRules.moment(at(2026, 12, 28, 2, 0), now, BEIJING))
        assertEquals("1月3日 09:30", ClockRules.moment(at(2027, 1, 3, 9, 30), now, BEIJING))
    }

    @Test fun labels() {
        val now = at(2026, 12, 23, 22, 0)
        val two = at(2026, 12, 24, 2, 0)
        assertEquals("等到 明天 02:00 开始", ClockRules.waitLabel(StartRule(two), now, BEIJING))
        assertEquals("等到 23:00 开始", ClockRules.waitLabel(StartRule(at(2026, 12, 23, 23, 0)), now, BEIJING))
        assertEquals("等 Wi-Fi 和充电", ClockRules.waitLabel(StartRule(idle = true), now, BEIJING))
        assertEquals("等到 明天 02:00 以后，连上 Wi-Fi 并充电时开始", ClockRules.waitLabel(StartRule(two, true), now, BEIJING))
        assertEquals("时间到了还等着的：只差 Wi-Fi 和充电", "等 Wi-Fi 和充电", ClockRules.waitLabel(StartRule(two, true), two + 60_000, BEIJING))
        assertEquals("被系统拦着没能开始的", "等待开始", ClockRules.waitLabel(StartRule.NOW, now, BEIJING))
    }
}

class FollowRulesTest {
    private fun same(vararg urls: String) {
        val ids = urls.map { FollowRules.entryId(it) }.toSet()
        assertEquals(urls.joinToString(), 1, ids.size)
    }

    @Test fun sameVideoSameId() {
        same("https://www.bilibili.com/video/BV1xx411c7mD/", "https://www.bilibili.com/video/BV1xx411c7mD?spm_id_from=333.1007",
            "http://m.bilibili.com/video/BV1xx411c7mD", "https://www.bilibili.com/video/bv1xx411c7mD/?p=1&vd_source=abc")
        assertEquals("bili:BV1xx411c7mD", FollowRules.entryId("https://www.bilibili.com/video/BV1xx411c7mD/"))
        assertEquals("多P 的第几P 不一样", "bili:BV1xx411c7mD/p2", FollowRules.entryId("https://www.bilibili.com/video/BV1xx411c7mD?p=2"))
        same("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123&index=3", "https://youtu.be/dQw4w9WgXcQ?si=xyz",
            "https://m.youtube.com/watch?feature=share&v=dQw4w9WgXcQ")
        assertEquals("yt:abcdefghijk", FollowRules.entryId("https://www.youtube.com/shorts/abcdefghijk"))
        same("https://www.douyin.com/video/7300000000000000001", "https://www.douyin.com/video/7300000000000000001?previous_page=app")
        // 别的网站：去掉 #…、跟踪参数，其余参数顺序不同也算一个；真正区分视频的参数留着
        same("https://example.com/v?id=3&utm_source=x#top", "http://example.com/v/?id=3", "https://example.com/v?share_source=qq&id=3")
        assertNotEquals(FollowRules.entryId("https://example.com/v?id=3"), FollowRules.entryId("https://example.com/v?id=4"))
    }

    @Test fun newEntriesKeepListOrder() {
        assertEquals(listOf("c", "a"), FollowRules.newEntries(listOf("b", "d"), listOf("c", "b", "a", "c", "d")))
        assertEquals(emptyList<String>(), FollowRules.newEntries(listOf("a"), listOf("a")))
    }

    @Test fun rememberAppendsAndForgetsOldest() {
        assertEquals(listOf("a", "b", "c"), FollowRules.remember(listOf("a", "b"), listOf("b", "c")))
        assertEquals(listOf("c", "d", "e"), FollowRules.remember(listOf("a", "b", "c"), listOf("d", "e"), cap = 3))
    }

    @Test fun recentDependsOnOrder() {
        val ids = listOf("1", "2", "3", "4")
        assertEquals(listOf("1", "2"), FollowRules.recent(ids, 2, newestFirst = true))
        assertEquals(listOf("3", "4"), FollowRules.recent(ids, 2, newestFirst = false))
        assertEquals(emptyList<String>(), FollowRules.recent(ids, 0, newestFirst = true))
        assertEquals(ids, FollowRules.recent(ids, 10, newestFirst = false))
        assertTrue(FollowRules.newestFirst("UP 主投稿", ""))
        assertTrue(FollowRules.newestFirst("", "fav:123"))
        assertTrue(FollowRules.newestFirst("频道", ""))
        assertFalse(FollowRules.newestFirst("合集", "season:1:2"))
        assertFalse(FollowRules.newestFirst("播放列表", ""))
    }

    @Test fun checksBackOffAndSpread() {
        val now = 1_000_000_000L
        val h = 3_600_000L
        val first = FollowRules.nextCheck(now, 12, 0, "a")
        assertTrue(first in now + 12 * h until now + 12 * h + 12 * h / 10)
        assertEquals("同一个追更每次错开一样多", first, FollowRules.nextCheck(now, 12, 0, "a"))
        assertTrue("出错一次隔两倍", FollowRules.nextCheck(now, 12, 1, "a") - now >= 24 * h)
        assertTrue("最长 3 天", FollowRules.nextCheck(now, 24, 9, "a") - now <= 72 * h + 24 * h / 10)
        assertEquals("不认识的间隔按 12 小时", FollowRules.nextCheck(now, 7, 0, "a"), FollowRules.nextCheck(now, 12, 0, "a"))
        val spread = (0 until 50).map { FollowRules.nextCheck(now, 12, 0, "follow-$it") }.toSet()
        assertTrue("好几个追更不挤在同一时刻", spread.size > 40)
    }

    @Test fun dueAndEarliest() {
        val f = Follow("1", "u", "t", nextCheck = 100)
        val list = listOf(f.copy(id = "late", nextCheck = 500), f.copy(id = "b", nextCheck = 50), f, f.copy(id = "paused", paused = true, nextCheck = 1),
            f.copy(id = "stop", stop = "要登录", nextCheck = 1))
        assertEquals(listOf("b", "1"), FollowRules.due(list, now = 200).map { it.id })
        assertEquals(listOf("b"), FollowRules.due(list, now = 200, max = 1).map { it.id })
        assertEquals(50L, FollowRules.earliest(list))
        assertEquals(0L, FollowRules.earliest(listOf(f.copy(paused = true))))
    }

    @Test fun problems() {
        assertEquals(FollowProblem.LOGIN, FollowRules.problem("这个视频要登录才能看", act = "login"))
        assertEquals(FollowProblem.LOGIN, FollowRules.problem("读取 B站 列表失败：B站 登录已过期：在「设置」页顶部重新扫码登录"))
        assertEquals(FollowProblem.LOGIN, FollowRules.problem("这个收藏夹是私密的"))
        assertEquals(FollowProblem.DEAD, FollowRules.problem("链接不对", dead = true))
        assertEquals(FollowProblem.DEAD, FollowRules.problem("这个列表是空的（或者全是音频 / 课程，不是视频）"))
        assertEquals(FollowProblem.LATER, FollowRules.problem("网络连接失败，请稍后再试"))
        assertEquals(FollowProblem.LATER, FollowRules.problem("B站 风控：请求太频繁"))
    }

    @Test fun biliSourcesBecomeLinks() {
        assertEquals("https://space.bilibili.com/123", FollowRules.biliSourceUrl("up:123"))
        assertEquals("https://www.bilibili.com/medialist/detail/ml456", FollowRules.biliSourceUrl("fav:456"))
        assertEquals("https://space.bilibili.com/123/lists/789?type=season", FollowRules.biliSourceUrl("season:123:789"))
        assertEquals("https://space.bilibili.com/0/lists/789?type=season", FollowRules.biliSourceUrl("season:0:789"))
        assertEquals("https://space.bilibili.com/123/lists/9?type=series", FollowRules.biliSourceUrl("series:123:9"))
        assertEquals("https://www.bilibili.com/watchlater", FollowRules.biliSourceUrl("watchlater"))
        assertNull(FollowRules.biliSourceUrl(""))
        assertNull(FollowRules.biliSourceUrl("season:abc:1"))
        assertNull(FollowRules.biliSourceUrl("up:"))
    }

    @Test fun targets() {
        assertEquals("B站 主页里换到某个合集：追那个合集自己的链接",
            FollowTarget("https://space.bilibili.com/1/lists/2?type=season", "", FollowRules.LIST),
            FollowRules.target("https://space.bilibili.com/1", false, "season:1:2"))
        assertEquals("我的收藏夹（没有链接）里的某个收藏夹", FollowTarget("https://www.bilibili.com/medialist/detail/ml5", "", FollowRules.LIST),
            FollowRules.target("", false, "fav:5"))
        assertEquals(FollowTarget("https://www.youtube.com/@x/videos", "", FollowRules.LIST),
            FollowRules.target("https://www.youtube.com/@x/videos", false, ""))
        assertEquals("从视频卡片上的「合集 · 选集」打开的", FollowTarget("https://v.douyin.com/abc/", "", FollowRules.VIDEO),
            FollowRules.target("https://v.douyin.com/abc/", true, ""))
        assertNull(FollowRules.target("", false, ""))
    }

    @Test fun followRoundTrip() {
        val f = Follow("id1", "https://space.bilibili.com/1", "UP 主", source = "", mode = FollowRules.LIST, kind = "UP 主投稿",
            platform = "B站", res = 720, audioOnly = true, idle = true, paused = true, seen = listOf("bili:BV1", "bili:BV2"),
            retries = mapOf("bili:BV3" to 2), created = 5, lastCheck = 6, nextCheck = 7, fails = 1, stop = "要登录：x",
            message = "没有新视频", found = 3)
        assertEquals(f, Follow.parse(f.json()))
        assertEquals(listOf(f), Follow.parseAll(Follow.dumpAll(listOf(f))))
        // 坏掉的一条跳过，其余的还在
        val text = "[" + f.json() + ",{\"v\":1},{\"v\":2,\"id\":\"x\",\"url\":\"u\"}]"
        assertEquals(listOf(f), Follow.parseAll(text))
        assertEquals(emptyList<Follow>(), Follow.parseAll(""))
        // 少了的字段用默认值
        val old = Follow.parse(org.json.JSONObject("{\"v\":1,\"id\":\"a\",\"url\":\"u\"}"))
        assertEquals(Follow("a", "u", ""), old)
        assertTrue(old.active)
    }

    @Test fun romTips() {
        assertTrue("自启动" in romTip("Xiaomi"))
        assertTrue("HyperOS" in romTip("Redmi"))
        assertTrue("ColorOS" in romTip("OnePlus"))
        assertTrue("HarmonyOS" in romTip("HUAWEI"))
        assertTrue("OriginOS" in romTip("vivo"))
        assertTrue("One UI" in romTip("samsung"))
        assertTrue("最近任务" in romTip("Google"))
    }
}
