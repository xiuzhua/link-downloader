package com.videodl.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/*
 * 定时下载、追更的规则：什么时候开始、哪些是新视频、多久查一次、出错了怎么办。
 * 这里只放规则，不碰安卓的接口（闹钟、后台任务、通知在 Scheduler.kt、Follows.kt），电脑上就能测：ScheduleRulesTest。
 * 时间都是毫秒（System.currentTimeMillis），时区作参数传进来，测试里固定成北京时间。
 * 不用 java.time：安卓 8 以前没有（见 Greetings.kt）。
 */

// ================================================================ 定时下载：什么时候开始

/**
 * 加入下载后先不开始，等条件满足再开始。
 * [at]：到这个时间（毫秒）以后才开始，0 = 不等时间；[idle]：连着不计费的网络（Wi-Fi）并且在充电时才开始。两个都有时两个都要满足。
 */
data class StartRule(val at: Long = 0, val idle: Boolean = false) {
    val waits get() = at > 0 || idle

    fun timeReached(now: Long) = at <= 0 || now >= at - EARLY_MS

    fun due(now: Long, unmetered: Boolean, charging: Boolean) = timeReached(now) && (!idle || unmetered && charging)

    companion object {
        /** 闹钟可能早响几秒（系统会把时间挨着的闹钟凑到一起响）：差半分钟以内算到点 */
        const val EARLY_MS = 30_000L
        /** 已经可以开始、只等前台服务起来：追更在后台找到的新视频先这样排着（见 Scheduler.kick） */
        val NOW = StartRule(at = 1)
    }
}

object ClockRules {
    private const val DAY = 86_400_000L

    /** 下一个 [hour]:[minute]（本地时间）。已经过了、或者离现在不到 1 分钟的，算明天的 */
    fun nextAt(hour: Int, minute: Int, now: Long, zone: TimeZone = TimeZone.getDefault()): Long {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = now
        c.set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
        c.set(Calendar.MINUTE, minute.coerceIn(0, 59))
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        if (c.timeInMillis <= now + 60_000) c.add(Calendar.DAY_OF_MONTH, 1)
        return c.timeInMillis
    }

    /** 过 [minutes] 分钟以后，取整到分钟 */
    fun later(minutes: Int, now: Long) = (now + minutes * 60_000L) / 60_000L * 60_000L

    /** 本地时间的第几天（从 1970-01-01 起）：比较「是不是同一天」用 */
    private fun day(t: Long, zone: TimeZone) = Math.floorDiv(t + zone.getOffset(t), DAY)

    fun hm(t: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = t
        return String.format(Locale.ROOT, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    }

    /** 「02:00」（今天）、「明天 02:00」、「后天 02:00」、「12月25日 02:00」 */
    fun moment(t: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = t
        return when (day(t, zone) - day(now, zone)) {
            0L -> hm(t, zone)
            1L -> "明天 " + hm(t, zone)
            2L -> "后天 " + hm(t, zone)
            -1L -> "昨天 " + hm(t, zone)
            else -> "${c.get(Calendar.MONTH) + 1}月${c.get(Calendar.DAY_OF_MONTH)}日 " + hm(t, zone)
        }
    }

    /** 下载列表里等着的任务写什么 */
    fun waitLabel(rule: StartRule, now: Long, zone: TimeZone = TimeZone.getDefault()): String = when {
        !rule.timeReached(now) && rule.idle -> "等到 ${moment(rule.at, now, zone)} 以后，连上 Wi-Fi 并充电时开始"
        !rule.timeReached(now) -> "等到 ${moment(rule.at, now, zone)} 开始"
        rule.idle -> "等 Wi-Fi 和充电"
        else -> "等待开始"
    }
}

// ================================================================ 追更

/**
 * 追更的一个列表（UP 主主页、合集、收藏夹、播放列表、频道……）。存在 files/follows.json（FollowStore）。
 * 不存登录信息、解析结果、临时地址：每次检查都按 [url] 重新解析。
 */
data class Follow(
    val id: String,
    /** 重新解析用的链接。B站 主页里的某个合集 / 收藏夹换成了它自己的地址（见 FollowRules.target） */
    val url: String,
    val title: String,
    /** 解析出来以后要换到的来源（B站 列表的来源键），一般是空的 */
    val source: String = "",
    /** list：链接本身是列表；video：链接是一个视频，追的是它所在的合集 */
    val mode: String = FollowRules.LIST,
    val kind: String = "",
    val platform: String = "",
    /** 清晰度：0 = 最高，其它 = 不超过它里面最高的（和选集里的「解析完自动下载」一样） */
    val res: Int = 0,
    val audioOnly: Boolean = false,
    /** 新视频等连上 Wi-Fi 并充电时再下 */
    val idle: Boolean = false,
    val paused: Boolean = false,
    /** 见过的视频（追更时已有的、找到过的），按先后，最多 FollowRules.SEEN_MAX 个 */
    val seen: List<String> = emptyList(),
    /** 新视频解析失败、下次再试的：试过几次 */
    val retries: Map<String, Int> = emptyMap(),
    val created: Long = 0,
    val lastCheck: Long = 0,
    val nextCheck: Long = 0,
    /** 连续检查失败几次：越多隔得越久 */
    val fails: Int = 0,
    /** 停下来的原因（要登录、链接失效）。停了就不再自动检查，用户处理好后点「立即检查」 */
    val stop: String = "",
    /** 上次检查的结果（给人看） */
    val message: String = "",
    /** 一共加入下载过几个新视频 */
    val found: Int = 0,
) {
    val active get() = !paused && stop.isEmpty()

    fun json(): JSONObject = JSONObject().put("v", 1).put("id", id).put("url", url).put("title", title)
        .put("source", source).put("mode", mode).put("kind", kind).put("platform", platform)
        .put("res", res).put("audioOnly", audioOnly).put("idle", idle).put("paused", paused)
        .put("seen", JSONArray(seen))
        .put("retries", JSONObject().also { o -> retries.forEach { (k, v) -> o.put(k, v) } })
        .put("created", created).put("lastCheck", lastCheck).put("nextCheck", nextCheck).put("fails", fails)
        .put("stop", stop).put("message", message).put("found", found)

    companion object {
        fun parse(o: JSONObject): Follow {
            require(o.getInt("v") == 1)
            val seen = o.optJSONArray("seen")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            val retries = o.optJSONObject("retries")?.let { r -> r.keys().asSequence().associateWith { r.getInt(it) } } ?: emptyMap()
            return Follow(o.getString("id"), o.getString("url"), o.optString("title"), o.optString("source"),
                o.optString("mode", FollowRules.LIST), o.optString("kind"), o.optString("platform"), o.optInt("res"),
                o.optBoolean("audioOnly"), o.optBoolean("idle"), o.optBoolean("paused"), seen, retries,
                o.optLong("created"), o.optLong("lastCheck"), o.optLong("nextCheck"), o.optInt("fails"),
                o.optString("stop"), o.optString("message"), o.optInt("found"))
        }

        /** 整个文件：[{…}, …]。坏掉的那一条跳过，不让一条坏的把全部追更都弄丢 */
        fun parseAll(text: String): List<Follow> {
            if (text.isBlank()) return emptyList()
            val a = JSONArray(text)
            return List(a.length()) { i -> runCatching { parse(a.getJSONObject(i)) }.getOrNull() }.filterNotNull()
        }

        fun dumpAll(list: List<Follow>): String = JSONArray(list.map { it.json() }).toString()
    }
}

/** 追更从哪里重新读列表：[url] 解析出来，是列表就用它（换到 [source]），是视频就用它所在的合集（[mode] = video） */
data class FollowTarget(val url: String, val source: String, val mode: String)

/** 检查出错时怎么办：LOGIN 要登录（停下来等用户）/ DEAD 链接失效（停下来）/ LATER 过一会儿再试（隔得越来越久） */
enum class FollowProblem { LOGIN, DEAD, LATER }

object FollowRules {
    const val LIST = "list"
    const val VIDEO = "video"
    /** 记住多少个见过的视频：只用来判断是不是新的，太多了文件大、比较慢 */
    const val SEEN_MAX = 5000
    /** 一次最多加入几个新视频。一下子多出来很多，多半是网站改了列表的格式或顺序：不自动下，让用户自己去选 */
    const val MAX_NEW = 20
    /** 一个新视频解析失败几次后不再试（刚投稿的视频，B站 有时要过一会儿才能解析） */
    const val MAX_RETRIES = 3
    /** 后台一次最多查几个追更（其余的下一轮查）：不要在系统给的那几分钟里塞太多，也别一下子问太多次网站 */
    const val PER_RUN = 6
    val INTERVALS = listOf(6, 12, 24)
    const val DEFAULT_HOURS = 12
    private const val HOUR = 3_600_000L

    fun hours(h: Int) = if (h in INTERVALS) h else DEFAULT_HOURS

    /**
     * 列表里一个视频的编号：同一个视频换了写法（多了 spm 等参数、末尾斜杠、http）也认得出是同一个。
     * B站 按 BV 号（多P 带上第几P），YouTube 按视频 ID，抖音按作品号；别的网站去掉 #… 和常见的跟踪参数。
     */
    fun entryId(url: String): String {
        val u = url.trim()
        Regex("""bilibili\.com/(?:video|bangumi/play)/(BV[0-9A-Za-z]{10}|av\d+|ep\d+|ss\d+)""", RegexOption.IGNORE_CASE).find(u)?.let { m ->
            val id = m.groupValues[1].let { if (it.startsWith("BV", ignoreCase = true)) "BV" + it.substring(2) else it.lowercase() }
            val p = Regex("""[?&]p=(\d+)""").find(u)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            return "bili:$id" + if (p > 1) "/p$p" else ""
        }
        Regex("""(?:youtube\.com/(?:watch\?(?:[^#]*&)?v=|shorts/|live/|embed/)|youtu\.be/)([\w-]{11})""", RegexOption.IGNORE_CASE).find(u)?.let {
            return "yt:" + it.groupValues[1]
        }
        Regex("""douyin\.com/(?:video|note)/(\d+)""").find(u)?.let { return "dy:" + it.groupValues[1] }
        val noFrag = u.substringBefore('#')
        val base = noFrag.substringBefore('?').removeSuffix("/").replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
        val query = noFrag.substringAfter('?', "").split('&').filter { kv ->
            val k = kv.substringBefore('=').lowercase()
            kv.isNotEmpty() && !k.startsWith("utm_") && k !in TRACKING
        }.sorted()
        return if (query.isEmpty()) base else base + "?" + query.joinToString("&")
    }

    private val TRACKING = setOf("spm_id_from", "vd_source", "share_source", "share_medium", "share_from", "share_plat",
        "share_session_id", "share_tag", "unique_k", "bbid", "ts", "from_spmid", "si", "feature", "pp", "timestamp")

    /** 列表里还没见过的，按列表里的先后，不重复 */
    fun newEntries(seen: Collection<String>, ids: List<String>): List<String> {
        val known = seen.toHashSet()
        return ids.filter { known.add(it) }
    }

    /** 把 [ids] 记成见过的：原来的顺序不动，新的接在后面，超过 [cap] 个时丢掉最早的 */
    fun remember(seen: List<String>, ids: Collection<String>, cap: Int = SEEN_MAX): List<String> {
        val all = LinkedHashSet(seen)
        all.addAll(ids)
        return all.toList().takeLast(cap)
    }

    /** 列表是不是新的在前（UP 主投稿、频道、收藏夹）。合集、系列、播放列表一般是按集数从前往后排 */
    fun newestFirst(kind: String, source: String): Boolean =
        source.startsWith("up:") || source.startsWith("fav:") ||
            listOf("UP 主", "投稿", "频道", "主页", "收藏").any { it in kind }

    /** 「也下载已有的最近 N 个」：最近的 [n] 个，按列表里的先后 */
    fun recent(ids: List<String>, n: Int, newestFirst: Boolean): List<String> =
        if (n <= 0) emptyList() else if (newestFirst) ids.take(n) else ids.takeLast(n)

    /**
     * 下次什么时候查。出错一次隔两倍，最多八倍（最长 3 天）。[seed]（追更的编号）决定再往后错开多少（最多间隔的十分之一），
     * 好几个追更不会挤在同一时刻去问网站。
     */
    fun nextCheck(now: Long, hours: Int, fails: Int, seed: String): Long {
        val base = hours(hours) * HOUR
        val wait = minOf(base shl minOf(fails, 3).coerceAtLeast(0), 72 * HOUR)
        val spread = (abs(seed.hashCode().toLong()) % 1000) * (base / 10) / 1000
        return now + wait + spread
    }

    /** 现在该查的：没暂停、没停下来、到时间了的，先到期的先查，最多 [max] 个 */
    fun due(follows: List<Follow>, now: Long, max: Int = PER_RUN): List<Follow> =
        follows.filter { it.active && it.nextCheck <= now }.sortedBy { it.nextCheck }.take(max)

    /** 最早的下次检查时间；没有要查的返回 0 */
    fun earliest(follows: List<Follow>): Long = follows.filter { it.active }.minOfOrNull { it.nextCheck } ?: 0L

    /**
     * 解析出错怎么办。[act]、[dead] 是解析结果里的（app/explain.py：login / again / import 是要登录，dead 是链接本身不对）；
     * B站 列表的报错只有文字（app/bili_lists.py），按文字认。
     */
    fun problem(error: String, act: String = "", dead: Boolean = false): FollowProblem = when {
        act in setOf("login", "again", "import") -> FollowProblem.LOGIN
        Regex("登录(?:已过期|已失效|失效|过期)|(?:需要|要先|请先|请)登录|未登录|没有登录|没登录|私密").containsMatchIn(error) -> FollowProblem.LOGIN
        dead -> FollowProblem.DEAD
        Regex("不存在|已删除|已失效|已被删除|没有这个列表|不认识的 B站 链接|列表是空的").containsMatchIn(error) -> FollowProblem.DEAD
        else -> FollowProblem.LATER
    }

    /** B站 列表的来源键（app/bili_lists.py 的 key）→ 打开这个来源的链接，重新解析时默认就是它 */
    fun biliSourceUrl(key: String): String? {
        val p = key.split(':')
        fun digits(vararg s: String) = s.all { it.isNotEmpty() && it.all(Char::isDigit) }
        return when {
            p.size == 2 && p[0] == "up" && digits(p[1]) -> "https://space.bilibili.com/${p[1]}"
            p.size == 2 && p[0] == "fav" && digits(p[1]) -> "https://www.bilibili.com/medialist/detail/ml${p[1]}"
            p.size == 3 && p[0] in setOf("season", "series") && digits(p[1], p[2]) ->
                "https://space.bilibili.com/${p[1]}/lists/${p[2]}?type=${p[0]}"
            key == "watchlater" -> "https://www.bilibili.com/watchlater"
            else -> null
        }
    }

    /**
     * 从选集窗口追更：追的是现在看着的这个来源。B站 的来源换成它自己的链接（主页里的某个合集、我的收藏夹里的某个收藏夹），
     * 其它的用打开选集时的链接（[origin]，[fromVideo]：是从视频卡片上的「合集 · 选集」打开的）。都没有返回 null（不能追更）。
     */
    fun target(origin: String, fromVideo: Boolean, source: String): FollowTarget? {
        biliSourceUrl(source)?.let { return FollowTarget(it, "", LIST) }
        if (origin.isBlank()) return null
        return FollowTarget(origin, source, if (fromVideo) VIDEO else LIST)
    }
}

/**
 * 各家手机系统要另外允许的地方（不允许的话，App 不在前台时闹钟、后台任务常常被系统拦掉或者推迟很久）。
 * [manufacturer]：Build.MANUFACTURER。系统设置里的叫法各个版本略有不同，写的是最常见的路径
 */
fun romTip(manufacturer: String): String {
    val m = manufacturer.lowercase()
    val steps = when {
        listOf("xiaomi", "redmi", "poco").any { it in m } ->
            "小米 / 红米（MIUI、HyperOS）：设置 → 应用设置 → 应用管理 → 链接解析下载器，打开自启动，省电策略选无限制。"
        listOf("oppo", "realme", "oneplus").any { it in m } ->
            "OPPO / 一加 / realme（ColorOS）：设置 → 电池 → 应用耗电管理 → 链接解析下载器，打开允许完全后台行为、允许自启动。"
        listOf("huawei", "honor").any { it in m } ->
            "华为 / 荣耀（EMUI、HarmonyOS 2～4、MagicOS）：设置 → 电池 → 应用启动管理 → 链接解析下载器，关掉自动管理，" +
                "在弹出的窗口里打开允许自启动、允许关联启动、允许后台活动。"
        listOf("vivo", "iqoo").any { it in m } ->
            "vivo / iQOO（OriginOS）：设置 → 电池 → 后台耗电管理 → 链接解析下载器，选允许后台高耗电；i 管家 → 应用管理 → 权限管理 → 自启动，打开本应用。"
        "samsung" in m ->
            "三星（One UI）：设置 → 电池 → 后台使用限制，把本应用从休眠应用、深度休眠应用里移出来；应用信息 → 电池 选不受限制。"
        else -> "在系统设置的电池、应用管理里找到链接解析下载器，允许自启动、允许后台运行（不受电池优化限制）。"
    }
    return steps + "\n再在最近任务里把本应用锁住（下拉或长按卡片上的锁），一键清理时就不会被关掉。" +
        "万一被清理掉了，重新打开一次 App，定时和追更会重新安排好。"
}
