package com.videodl.app

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/*
 * 追更：关注一个列表（B站 UP 主主页、合集、系列、收藏夹，抖音合集，YouTube 频道 / 播放列表……凡是解析出来是选集的都行），
 * 隔一段时间重新解析一次，和见过的比，有新视频就按追更时选的清晰度加入下载。
 * 规则（哪些算新的、多久查一次、出错了怎么办）在 ScheduleRules.kt；后台怎么醒过来见 Scheduler.kt 开头。
 * 读列表、解析新视频都走和界面一样的 Python 解析（PyBridge.parse / collectionSwitch / collectionEntries），下载走 DownloadRepo.enqueue。
 */

/** 追更的列表，存在 files/follows.json。[follows] 只在主线程改，文件在后台写 */
object FollowStore {
    val follows = mutableStateListOf<Follow>()
    private var loaded = false
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val loadLock = Mutex()

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "follows.json")

    /** 直接读文件（开机广播里重新安排后台任务用，不经过界面状态） */
    fun readFile(ctx: Context): List<Follow> =
        runCatching { file(ctx).takeIf { it.isFile }?.readText()?.let { Follow.parseAll(it) } }.getOrNull() ?: emptyList()

    suspend fun load(ctx: Context) = loadLock.withLock {
        if (loaded) return@withLock
        val list = withContext(disk) { readFile(ctx) }
        withContext(Dispatchers.Main) {
            follows.clear()
            follows.addAll(list)
            loaded = true
        }
    }

    /** 主线程 */
    fun snapshot(): List<Follow> = follows.toList()

    /** 主线程：还没读出来（解析组件没起来就返回了）时直接读文件，免得按空的列表把后台检查取消掉 */
    fun current(ctx: Context): List<Follow> = if (loaded) follows.toList() else readFile(ctx)

    fun get(id: String) = follows.firstOrNull { it.id == id }

    /** 主线程：加一个或换掉同编号的那个，然后存盘 */
    fun put(ctx: Context, f: Follow) {
        val i = follows.indexOfFirst { it.id == f.id }
        if (i >= 0) follows[i] = f else follows.add(0, f)
        save(ctx)
    }

    /** 主线程：按编号改一个（检查期间用户可能暂停、删掉了：删掉了就不改） */
    fun update(ctx: Context, id: String, change: (Follow) -> Follow) {
        val i = follows.indexOfFirst { it.id == id }
        if (i < 0) return
        follows[i] = change(follows[i])
        save(ctx)
    }

    fun remove(ctx: Context, id: String) {
        if (follows.removeAll { it.id == id }) save(ctx)
    }

    /** 先写临时文件再换过去：写到一半没电了，原来的还在 */
    private fun save(ctx: Context) {
        val app = ctx.applicationContext
        val text = Follow.dumpAll(follows.toList())
        scope.launch(disk) {
            runCatching {
                val dest = file(app)
                val tmp = File(dest.parentFile, "follows.json.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(dest)) {
                    dest.delete()
                    check(tmp.renameTo(dest))
                }
            }.onFailure { Log.w("follow", "保存追更失败", it) }
        }
    }
}

/** 按最早要查的那个追更安排后台任务（JobScheduler，有网络时才跑，重启后系统恢复）。没有要查的就取消 */
object FollowJobs {
    /** [minDelay]：最早多久以后（后台任务跑完再排时给 15 分钟：解析组件起不来之类查不了的情况，不至于一直被叫醒） */
    fun schedule(ctx: Context, follows: List<Follow>, minDelay: Long = 0) {
        val app = ctx.applicationContext
        val js = app.getSystemService(JobScheduler::class.java) ?: return
        // 正在查：查完会再安排（现在重排会把正在跑的这个任务停掉）
        if (FollowChecker.running > 0) return
        val at = FollowRules.earliest(follows)
        if (at <= 0) {
            js.cancel(Scheduler.FOLLOW_JOB)
            return
        }
        // 设置里选了「只用 Wi-Fi」：连读列表也等 Wi-Fi
        val wifiOnly = app.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("metered_mode", "ask") == "wifi"
        val job = JobInfo.Builder(Scheduler.FOLLOW_JOB, ComponentName(app, ScheduleJobService::class.java))
            .setMinimumLatency((at - System.currentTimeMillis()).coerceAtLeast(minDelay))
            .setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        runCatching { js.schedule(job) }.onFailure { Log.w("follow", "安排追更检查失败", it) }
    }
}

/** 检查追更：读列表 → 比对 → 解析新视频 → 加入下载。一次只查一个（[lock]），查之间隔几秒，不连着问网站 */
object FollowChecker {
    private const val TAG = "follow"
    const val UNNAMED = "未命名列表"
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** 正在查哪个（界面上转圈）；只在主线程改 */
    var checking by mutableStateOf("")
        private set
    /** 正在跑的检查（后台任务、界面点的）有几轮：跑着时不重排后台任务，跑完再排 */
    @Volatile var running = 0
        private set

    private class Row(val id: String, val url: String, val playlet: String)
    private class Listed(val rows: List<Row>, val title: String)
    private class Failed(val text: String, val problem: FollowProblem) : Exception(text)

    /** 后台任务（ScheduleJobService）：查到期的，最多 FollowRules.PER_RUN 个、最多 6 分钟（系统给后台任务大约 10 分钟） */
    suspend fun runDue(app: Application) {
        running++
        try {
            if (!Background.prepare(app)) return
            FollowStore.load(app)
            val started = SystemClock.elapsedRealtime()
            val due = withContext(Dispatchers.Main) { FollowRules.due(FollowStore.snapshot(), System.currentTimeMillis()) }
            for ((i, f) in due.withIndex()) {
                if (SystemClock.elapsedRealtime() - started > 6 * 60_000L) break
                if (i > 0) delay(5_000L + (0..10_000).random())          // 错开，不连着问
                check(app, f.id)
            }
        } finally {
            running--
        }
    }

    /** 界面上点「立即检查」「全部检查」：在 App 自己的协程里查（离开页面也接着查完） */
    fun checkNow(app: Application, ids: List<String>) {
        running++
        scope.launch {
            try {
                if (!Background.prepare(app)) return@launch
                ids.forEachIndexed { i, id ->
                    if (i > 0) delay(3_000)
                    check(app, id, manual = true)
                }
            } finally {
                running--
                FollowJobs.schedule(app, FollowStore.snapshot())
            }
        }
    }

    /** 查一个。[manual]：用户点的，停下来的（要登录）也查 */
    suspend fun check(app: Application, id: String, manual: Boolean = false) = lock.withLock {
        val f = withContext(Dispatchers.Main) { FollowStore.get(id) } ?: return@withLock
        if (f.paused && !manual || f.stop.isNotEmpty() && !manual) return@withLock
        withContext(Dispatchers.Main) { checking = id }
        val hours = FollowRules.hours(app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getInt("follow_hours", FollowRules.DEFAULT_HOURS))
        val now = System.currentTimeMillis()
        try {
            val listed = withContext(Dispatchers.IO) {
                val me = coroutineContext[kotlinx.coroutines.Job]
                readList(f) { me?.isActive != false }
            }
            val byId = listed.rows.associateBy { it.id }
            val fresh = FollowRules.newEntries(f.seen, listed.rows.map { it.id })
            var queued = 0
            var later = 0
            val done = mutableListOf<String>()
            val retries = f.retries.toMutableMap()
            val note: String
            if (fresh.size > FollowRules.MAX_NEW) {
                // 一下子多出很多：多半是网站改了列表的格式或顺序。不自动下，记成见过的，让用户自己去选
                done += fresh
                note = "一下子多出 ${fresh.size} 个视频（可能是网站改了列表），没有自动下载：点「打开列表」自己选"
            } else {
                for ((k, entry) in fresh.withIndex()) {
                    if (k > 0) delay(2_000L + (0..2_000).random())
                    val row = byId.getValue(entry)
                    when (queue(app, f, row)) {
                        Queued.ADDED -> { queued++; done += entry; retries.remove(entry) }
                        Queued.SKIPPED -> { done += entry; retries.remove(entry) }
                        Queued.LATER -> {
                            val n = (retries[entry] ?: 0) + 1
                            if (n >= FollowRules.MAX_RETRIES) { done += entry; retries.remove(entry) } else { retries[entry] = n; later++ }
                        }
                    }
                }
                note = when {
                    fresh.isEmpty() -> "没有新视频"
                    later > 0 -> "找到 ${fresh.size} 个新视频：已加入下载 $queued 个，$later 个暂时解析不了，下次再试"
                    queued == 0 -> "找到 ${fresh.size} 个新视频，都已经下载过了"
                    else -> "找到 ${fresh.size} 个新视频，已加入下载 $queued 个"
                }
            }
            withContext(Dispatchers.Main) {
                FollowStore.update(app, id) {
                    // 还要再试的只留这次仍在列表里的（从列表里消失的就不试了）
                    it.copy(seen = FollowRules.remember(it.seen, done), retries = retries.filterKeys { k -> k in fresh },
                        title = it.title.takeUnless { t -> t.isEmpty() || t == UNNAMED } ?: listed.title.ifEmpty { it.title },
                        lastCheck = now, fails = 0, stop = "",
                        nextCheck = FollowRules.nextCheck(now, hours, 0, it.id), message = note, found = it.found + queued)
                }
                if (queued > 0) {
                    Notifier.followFound(app, listed.title.ifEmpty { f.title }, queued, f.idle)
                    // 加进来的都还等着：现在就开始（要等 Wi-Fi 和充电的，由 enqueue 里的 Scheduler.sync 安排）
                    if (!f.idle) Scheduler.kick(app, "追更：${listed.title.ifEmpty { f.title }} 有 $queued 个新视频")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val problem = (e as? Failed)?.problem ?: FollowProblem.LATER
            val text = (e as? Failed)?.text ?: "检查出错（${e.javaClass.simpleName}）"
            if (e !is Failed) Log.w(TAG, "检查追更出错", e)
            withContext(Dispatchers.Main) {
                FollowStore.update(app, id) {
                    val fails = it.fails + 1
                    when (problem) {
                        FollowProblem.LATER -> {
                            val next = FollowRules.nextCheck(now, hours, fails, it.id)
                            it.copy(lastCheck = now, fails = fails, nextCheck = next,
                                message = "检查失败：$text（${ClockRules.moment(next, now)} 再试）")
                        }
                        FollowProblem.LOGIN -> it.copy(lastCheck = now, fails = fails,
                            stop = "要登录：$text", message = "要登录才能读这个列表：登录后点「立即检查」")
                        FollowProblem.DEAD -> it.copy(lastCheck = now, fails = fails,
                            stop = "读不到列表：$text", message = "这个列表读不到了（被删除、设成私密或者链接不对）")
                    }
                }
                if (problem != FollowProblem.LATER)
                    Notifier.followStopped(app, f.title, if (problem == FollowProblem.LOGIN) "要登录才能读这个列表：$text" else text)
            }
        } finally {
            // 被叫停（协程取消）时也要把「正在检查」清掉
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { if (checking == id) checking = "" }
        }
    }

    /** 重新解析追更的链接，读出现在的列表（在 IO 线程）。[alive]：返回 false 时（后台任务被系统叫停）要多等的解析不再等 */
    private fun readList(f: Follow, alive: () -> Boolean): Listed {
        val r = PyBridge.parse(f.url, f.mode == FollowRules.VIDEO, "", ParseNote { alive() })
        try {
            val p = r.optJSONObject("playlist")
            var entries: JSONArray
            var title = ""
            when {
                p != null -> {
                    entries = p.optJSONArray("entries") ?: JSONArray()
                    title = p.optString("title")
                    if (f.source.isNotEmpty() && f.source != p.optString("source")) {
                        val s = PyBridge.collectionSwitch(p.optString("key"), f.source)
                        if (s.has("error")) throw Failed(s.optString("error"), FollowRules.problem(s.optString("error")))
                        entries = s.optJSONArray("entries") ?: JSONArray()
                    }
                }
                r.has("error") -> {
                    val error = r.optString("error")
                    throw Failed(error, FollowRules.problem(error, r.optString("act"), r.optBoolean("dead")))
                }
                r.optJSONObject("collection") != null && r.optString("key").isNotEmpty() -> {
                    val c = PyBridge.collectionEntries(r.getString("key"))
                    if (c.has("error")) throw Failed(c.optString("error"), FollowRules.problem(c.optString("error")))
                    entries = c.optJSONArray("entries") ?: JSONArray()
                    title = c.optString("title")
                }
                else -> throw Failed("这个链接现在解析出来不是列表了", FollowProblem.DEAD)
            }
            val rows = (0 until entries.length()).map { entries.getJSONObject(it) }
                .filter { !it.optBoolean("invalid") && it.optString("url").isNotEmpty() }
                .map { Row(FollowRules.entryId(it.getString("url")), it.getString("url"), it.optJSONObject("playlet")?.toString().orEmpty()) }
            return Listed(rows, title)
        } finally {
            PyBridge.releaseParsed(r)
        }
    }

    private enum class Queued { ADDED, SKIPPED, LATER }

    /** 解析一个新视频，按追更选的清晰度加入下载（先不开始，见 Scheduler.kick） */
    private suspend fun queue(app: Application, f: Follow, row: Row): Queued {
        val r = withContext(Dispatchers.IO) {
            val me = coroutineContext[kotlinx.coroutines.Job]
            runCatching { PyBridge.parse(row.url, false, row.playlet, ParseNote { me?.isActive != false }) }
                .getOrElse { JSONObject().put("error", it.message ?: "解析出错") }
        }
        try {
            if (r.has("error") && !r.has("videos")) {
                Log.w(TAG, "追更的新视频解析失败：${r.optString("error")}")
                return if (r.optBoolean("dead")) Queued.SKIPPED else Queued.LATER
            }
            val results = r.optJSONArray("videos")?.let { a -> List(a.length()) { a.getJSONObject(it) } }
                ?: listOf(r).filter { it.optString("key").isNotEmpty() }
            if (results.isEmpty()) return Queued.SKIPPED          // 解析出来又是一个列表：不往下追
            var added = false
            withContext(Dispatchers.Main) {
                for (v in results) {
                    val item = parsedVideo(v, row.url)
                    if (item.options.isEmpty()) continue
                    val pick = if (f.audioOnly) pickAudio(item.options) else pickByRes(item.options, f.res)
                    val tag = item.options[pick].tag + if (DownloadRepo.willBurn(item, pick)) DownloadTask.DANMAKU_SUFFIX else ""
                    if (item.history.any { it.quality == tag }) continue      // 下载过（同一个清晰度）
                    if (DownloadRepo.enqueue(item, pick, rule = if (f.idle) StartRule(idle = true) else StartRule.NOW)) added = true
                }
            }
            return if (added) Queued.ADDED else Queued.SKIPPED
        } finally {
            PyBridge.releaseParsed(r)
        }
    }

    private var itemIds = -1L

    /** 解析结果 → 一个不显示的视频卡片（只用来加入下载，和 MainViewModel.applyParse 填的一样）。主线程 */
    private fun parsedVideo(r: JSONObject, url: String) = VideoItem(itemIds--, url, 0).apply {
        key = r.getString("key")
        videoKey = r.optString("video_key")
        title = r.optString("title")
        platform = r.optString("platform")
        uploader = r.optString("uploader")
        duration = r.optDouble("duration", 0.0)
        thumbnail = r.optString("thumbnail")
        options = runCatching { qualityOptions(r) }.getOrDefault(emptyList())
        danmaku = r.optBoolean("danmaku")
        gallery = r.optString("gallery")
        images = galleryImages(r)
        subs = subtitleNames(r)
        history = historyHits(r)
        state = "ok"
    }
}

/** 选集窗口里点了「追更」：先问清晰度、要不要下已有的（FollowDialog） */
class FollowAsk(val sheet: EpisodeSheet, val target: FollowTarget, val title: String, val kind: String, val platform: String)

/** 界面用的追更操作（MainViewModel.follow） */
class FollowModel(private val vm: MainViewModel, private val app: Application) {
    val follows get() = FollowStore.follows
    var ask by mutableStateOf<FollowAsk?>(null)
    /** 开了追更或定时以后，提醒一次允许后台运行、自启动（BackgroundHintDialog） */
    var hint by mutableStateOf(false)
    /** 要不要显示「追更」页上的「精确定时」提示：安卓 12 起没允许精确闹钟时 */
    var exactAllowed by mutableStateOf(true)
        private set
    var hours by mutableStateOf(FollowRules.hours(vm.prefs.getInt("follow_hours", FollowRules.DEFAULT_HOURS)))
        private set

    /** 打开 App 时：读出追更、重新安排后台任务（被一键清理过的话已经没了） */
    suspend fun start() {
        FollowStore.load(app)
        withContext(Dispatchers.Main) { FollowJobs.schedule(app, FollowStore.snapshot()) }
    }

    fun refresh() {
        exactAllowed = Scheduler.canExact(app)
    }

    fun reschedule() = FollowJobs.schedule(app, FollowStore.current(app))

    fun chooseHours(h: Int) {
        hours = FollowRules.hours(h)
        vm.prefs.edit().putInt("follow_hours", hours).apply()
        // 已经排好的下次时间按新的间隔重新算（没查过的从现在算）
        val now = System.currentTimeMillis()
        FollowStore.snapshot().forEach { f ->
            FollowStore.update(app, f.id) { it.copy(nextCheck = FollowRules.nextCheck(maxOf(it.lastCheck, it.created), hours, it.fails, it.id)
                .coerceAtLeast(now)) }
        }
        FollowJobs.schedule(app, FollowStore.snapshot())
        vm.toast("以后每 $hours 小时检查一次追更")
    }

    /** 选集窗口里的「追更」 */
    fun askFor(sheet: EpisodeSheet) {
        val target = FollowRules.target(sheet.origin, sheet.fromVideo, sheet.source)
        if (target == null) { vm.toast("这个列表没法追更：请粘贴它的链接再试"); return }
        if (follows.any { it.url == target.url && it.source == target.source }) { vm.toast("已经在追更这个列表了"); return }
        val src = sheet.sources.firstOrNull { it.key == sheet.source }
        // B站 主页里换到了某个合集 / 收藏夹：名字写成「UP 主 · 合集 · 名字」
        val title = if (src != null && sheet.sources.size > 1 && !sheet.source.startsWith("up:"))
            "${sheet.title} · ${src.label}" else sheet.title.ifEmpty { src?.label.orEmpty() }
        val kind = when {
            sheet.source.startsWith("up:") -> "UP 主投稿"
            src != null && sheet.sources.size > 1 -> src.label.substringBefore(" · ")
            else -> sheet.kind
        }
        ask = FollowAsk(sheet, target, title.ifEmpty { FollowChecker.UNNAMED }, kind, sheet.platform)
    }

    /** 列表卡片（B站 主页 / 收藏夹 / 播放列表）上的「追更」 */
    fun askForCard(item: VideoItem) {
        val p = item.sheet ?: return
        askFor(sheetOf(p).also { it.origin = item.url; it.platform = item.platform })
    }

    /**
     * 开始追更。已有的视频记成见过的，之后只下新的；[backfill] > 0：已有的最近几个也下（马上查一次，按新视频的路子加入下载）。
     */
    fun create(a: FollowAsk, res: Int, audioOnly: Boolean, idle: Boolean, backfill: Int) {
        ask = null
        val now = System.currentTimeMillis()
        val ids = a.sheet.episodes.filter { !it.invalid }.map { FollowRules.entryId(it.url) }.distinct()
        val recent = FollowRules.recent(ids, backfill, FollowRules.newestFirst(a.kind, a.sheet.source)).toSet()
        val id = UUID.randomUUID().toString()
        val f = Follow(id, a.target.url, a.title, a.target.source, a.target.mode, a.kind, a.platform, res, audioOnly, idle,
            seen = FollowRules.remember(emptyList(), ids.filter { it !in recent }), created = now,
            nextCheck = if (recent.isEmpty()) FollowRules.nextCheck(now, hours, 0, id) else now,
            message = "已开始追更：之后有新视频会自动加入下载")
        FollowStore.put(app, f)
        if (recent.isNotEmpty()) FollowChecker.checkNow(app, listOf(id))
        else FollowJobs.schedule(app, FollowStore.snapshot())
        vm.toast(if (recent.isEmpty()) "✓ 已追更「${a.title}」，每 $hours 小时检查一次" else "✓ 已追更「${a.title}」，正在加入最近 ${recent.size} 个")
        afterEnabling()
    }

    /** 开了追更、定时下载以后：第一次提醒允许后台运行（没开「后台下载不限速」时） */
    fun afterEnabling() {
        vm.refreshBattery()
        refresh()
        if ((!vm.bgUnrestricted || !exactAllowed) && !vm.prefs.getBoolean("bg_hint_shown", false)) {
            vm.prefs.edit().putBoolean("bg_hint_shown", true).apply()
            hint = true
        }
    }

    fun setPaused(f: Follow, paused: Boolean) {
        val now = System.currentTimeMillis()
        FollowStore.update(app, f.id) {
            it.copy(paused = paused, nextCheck = if (paused) it.nextCheck else maxOf(it.nextCheck, now))
        }
        FollowJobs.schedule(app, FollowStore.snapshot())
    }

    fun remove(f: Follow) {
        FollowStore.remove(app, f.id)
        FollowJobs.schedule(app, FollowStore.snapshot())
        vm.toast("已取消追更「${f.title}」，已经下载的不受影响")
    }

    fun checkNow(f: Follow) {
        if (FollowChecker.checking.isNotEmpty()) { vm.toast("正在检查别的追更，稍等一下"); return }
        FollowStore.update(app, f.id) { it.copy(stop = "", message = "正在检查…") }
        FollowChecker.checkNow(app, listOf(f.id))
    }

    fun checkAll() {
        val ids = follows.filter { !it.paused }.map { it.id }
        if (ids.isEmpty()) return
        if (FollowChecker.checking.isNotEmpty()) { vm.toast("正在检查，稍等一下"); return }
        ids.forEach { id -> FollowStore.update(app, id) { it.copy(stop = "") } }
        FollowChecker.checkNow(app, ids)
        vm.toast("开始检查 ${ids.size} 个追更，查之间隔几秒")
    }

    /** 「打开列表」：和粘贴链接一样解析，弹出选集 */
    fun open(f: Follow) = vm.submit(f.url)
}
