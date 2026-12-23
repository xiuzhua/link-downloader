package com.videodl.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 前台服务：有下载任务（视频、网盘、软件的新版安装包）时保持运行（切到后台、锁屏都继续下载），通知栏显示汇总进度。 */
class DownloadService : Service() {
    companion object {
        private const val ONGOING_ID = 1
        /** 通知里的「继续用流量下载」 */
        const val ACTION_METERED_CONTINUE = "com.videodl.app.METERED_CONTINUE"
        var running = false             // 只在主线程改
            private set

        // 请求发出时、系统稍后让服务转到前台时，App 都可能已经退到后台。
        // 拒绝保活不应中断任务调度，回到 App 时再按实际任务补启动。
        private inline fun tryForeground(start: () -> Unit): Boolean {
            try {
                start()
                return true
            } catch (_: IllegalStateException) {
                // 包括安卓 12 起的 ForegroundServiceStartNotAllowedException
            } catch (_: SecurityException) {
                // 系统限制了前台服务权限
            }
            return false
        }

        fun start(ctx: Context) {
            tryForeground { ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)) }
        }

        /** 定时下载、追更叫醒（见 Scheduler）：服务起来后恢复下载列表、开始到点的任务 */
        const val ACTION_WAKE = "com.videodl.app.WAKE"
        /** 叫醒的请求发出去了、服务还没转到前台：这时转前台失败的话发通知让用户点（只在主线程改） */
        private var wakePending = false

        /** 返回 false：现在不让从后台启动前台服务（安卓 12 起），由 Scheduler.kick 换别的办法 */
        fun wake(ctx: Context): Boolean {
            wakePending = true
            val ok = tryForeground {
                ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java).setAction(ACTION_WAKE))
            }
            if (!ok) wakePending = false
            return ok
        }

        private fun working(video: Boolean) =
            video || PanEngine.activeCount > 0 || PanEngine.retrying || CloudKeepAlive.active || AppUpdate.active || Scheduler.waking > 0

        fun keepRunning(ctx: Context) {
            if (!running && (working(DownloadRepo.tasks.any { it.active }) || NetGuard.holding)) start(ctx)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLocks: List<WifiManager.WifiLock> = emptyList()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppInit.ensure(this)
        Notifier.ensureChannels(this)
        // 安卓 15 起，dataSync 类型的前台服务在后台一天最多跑 6 小时，到点系统会让软件闪退（挂机下大种子、等 Wi-Fi 时会碰到）。
        // specialUse 没有这个限制，安卓 14 才有。带类型的 startForeground 要安卓 10：ServiceCompat 在老系统上不带类型
        val notification = Notifier.progress(this, DownloadRepo.activeTasks)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (!tryForeground { ServiceCompat.startForeground(this, ONGOING_ID, notification, type) }) {
            // 定时下载、追更叫醒的：转不到前台就开始不了，发通知让用户点一下
            if (wakePending) Notifier.tapToStart(this, "定时下载、追更的视频等着开始")
            wakePending = false
            stopSelf()
            return
        }
        running = true
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videodl:download").apply { setReferenceCounted(false) }
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val modes = if (Build.VERSION.SDK_INT >= 29) listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WifiManager.WIFI_MODE_FULL_LOW_LATENCY)
                    else listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF)       // 低延迟锁安卓 10 才有
        wifiLocks = modes.mapNotNull { mode ->
            runCatching { wifi.createWifiLock(mode, "videodl:download:$mode").apply { setReferenceCounted(false) } }.getOrNull()
        }
        job = scope.launch {
            var idle = 0
            while (true) {
                delay(1000)
                if (NetGuard.blocked) NetGuard.check()      // 在移动数据下新开始的网盘 / BT / Telegram 任务也先暂停
                NetGuard.tidy()
                val active = DownloadRepo.activeTasks
                val working = working(active.isNotEmpty())
                // 流量保护暂停着任务时也保持运行：连回 Wi-Fi 时才能自动继续（进程不会被系统收掉）
                if (!working && !NetGuard.holding) {
                    if (++idle >= 2) break            // 连续 2 秒没有任务才停，避免刚加入的任务还没登记
                    continue
                }
                idle = 0
                keepAwake(working)
                if (NotificationManagerCompat.from(this@DownloadService).areNotificationsEnabled()) {
                    getSystemService(NotificationManager::class.java).notify(ONGOING_ID, Notifier.progress(this@DownloadService, active))
                }
            }
            running = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** 锁屏后 CPU、Wi-Fi 也保持运行（不进省电模式），后台下载不会被挂起、限速。没有在下的、只是等着连上 Wi-Fi 时放开，
     *  手机能睡，省电；连上了再拿回来（[onStartCommand]） */
    private fun keepAwake(on: Boolean) {
        wakeLock?.let { if (!on) { if (it.isHeld) it.release() } else if (!it.isHeld) it.acquire(6 * 60 * 60 * 1000L) }
        wifiLocks.forEach { runCatching { if (!on) { if (it.isHeld) it.release() } else if (!it.isHeld) it.acquire() } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        keepAwake(true)             // 有新任务、接着下：马上拿着，不等下一轮检查
        if (intent?.action == ACTION_METERED_CONTINUE) NetGuard.continueOnMetered()
        if (intent?.action == ACTION_WAKE) {
            wakePending = false
            if (running) Scheduler.onWake(this)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        job?.cancel()
        keepAwake(false)
        super.onDestroy()
    }
}

object Notifier {
    private const val CH_PROGRESS = "progress"
    private const val CH_RESULT = "result"
    private const val CH_SCHEDULE = "schedule"

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return          // 安卓 8 以前没有通知渠道（NotificationCompat 会忽略渠道名）
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "下载进度", NotificationManager.IMPORTANCE_LOW)
            .apply { description = "正在下载时的进度"; setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(CH_RESULT, "下载完成", NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = "下载完成或失败时提醒" })
        nm.createNotificationChannel(NotificationChannel(CH_SCHEDULE, "追更和定时下载", NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = "追更找到新视频、定时下载到点了要点一下才能开始、追更要重新登录时提醒" })
    }

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun doneOf(done: Long, total: Long) = (if (done > 0) "${fmtSize(done)} / " else "") + fmtSize(total)

    fun progress(ctx: Context, active: List<DownloadTask>): Notification {
        val running = active.filter { it.status != TaskStatus.QUEUED }
        val pan = PanEngine.tasks.values.filter { it.active }
        val total = active.sumOf { it.total } + pan.sumOf { maxOf(0L, it.size) }
        // 还不知道多大的（比如只下载一段、正在定位）：有别的任务时它不算进合计，不然「已下」会比总数还大
        val done = active.sumOf {
            if (it.status in setOf(TaskStatus.MERGING, TaskStatus.CONVERTING, TaskStatus.BURNING, TaskStatus.SAVING, TaskStatus.FINISHING)) it.total
            else if (it.total > 0 || total == 0L) it.done else 0L
        } + pan.sumOf { if (it.size > 0 || total == 0L) maxOf(0L, it.downloaded) else 0L }
        val speed = running.sumOf { it.speed } + PanEngine.totalSpeed
        if (active.isEmpty() && pan.isEmpty() && AppUpdate.active) return updateProgress(ctx)
        if (active.isEmpty() && pan.isEmpty() && CloudKeepAlive.active) return cloudProgress(ctx)
        if (active.isEmpty() && pan.isEmpty() && NetGuard.holding) return heldProgress(ctx)
        val title = when {
            active.isEmpty() && pan.isEmpty() -> if (PanEngine.retrying) "下载断了，等一下自己再试" else "准备下载…"
            pan.isEmpty() && active.size == 1 -> active[0].title
            pan.isEmpty() -> "正在下载 ${active.size} 个视频"
            active.isEmpty() && pan.size == 1 -> pan[0].name
            active.isEmpty() -> "正在下载 ${pan.size} 个网盘文件"
            else -> "正在下载 ${active.size} 个视频、${pan.size} 个网盘文件"
        }
        val one = if (pan.isEmpty()) active.singleOrNull() else null
        val text = when {
            one?.status == TaskStatus.MERGING -> "合并音视频" + postText(one.postProgress, one.postLeft).ifEmpty { "…" }
            one?.status == TaskStatus.CONVERTING -> (if (one.stage == "转成 GIF") "转成 GIF" else "转换为 MP4") +
                postText(one.postProgress, one.postLeft).ifEmpty { "…" }
            one?.status == TaskStatus.BURNING -> "生成弹幕版 ${(one.progress * 100).toInt()}%"
            one?.status == TaskStatus.SAVING -> "保存到下载文件夹…"
            one?.status == TaskStatus.FINISHING -> "正在收尾…"
            else -> listOfNotNull(
                if (total > 0) doneOf(done, total) else if (done > 0) "已下 ${fmtSize(done)}" else null,
                if (speed > 0) "${fmtSize(speed)}/s" else null,
                active.count { it.status == TaskStatus.BURNING }.takeIf { it > 0 }?.let { "$it 个正在生成弹幕版" },
            ).joinToString("  ·  ").ifEmpty { "等待中" }
        }
        val pct = if (one?.status == TaskStatus.BURNING) (one.progress * 100).toInt()
                  else if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
        return NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)        // 安卓 8 以前没有渠道，按这个排（和渠道的 IMPORTANCE_LOW 一样）
            .setContentIntent(openApp(ctx))
            .build()
    }

    fun done(ctx: Context, task: DownloadTask) {
        val uri = task.savedUri ?: return
        val view = (if (PlayerLogic.handles(task.mime) && PlayerPrefs.builtin(ctx)) PlayerActivity.intent(ctx, uri, task.mime, task.title)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, task.mime))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        // 安卓 7～9 媒体库没登记上时是 file:// 地址，不能交给别的 App（会抛 FileUriExposedException）：点通知打开本软件
        val pi = runCatching { PendingIntent.getActivity(ctx, task.id.toInt(), view, PendingIntent.FLAG_IMMUTABLE) }.getOrElse { openApp(ctx) }
        post(ctx, task, NotificationCompat.Builder(ctx, CH_RESULT)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("下载完成 · ${task.tag}")
            .setContentText(task.title)
            .setContentIntent(pi)
            .setAutoCancel(true))
    }

    fun failed(ctx: Context, task: DownloadTask) {
        post(ctx, task, NotificationCompat.Builder(ctx, CH_RESULT)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("下载失败")
            .setContentText("${task.title}：${task.error}")
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true))
    }

    private const val METERED_ID = 9001

    private fun meteredContinue(ctx: Context): PendingIntent {
        val i = Intent(ctx, DownloadService::class.java).setAction(DownloadService.ACTION_METERED_CONTINUE)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        // 安卓 8 以前没有 getForegroundService，普通的 getService 就能启动
        return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(ctx, 9001, i, flags)
               else PendingIntent.getService(ctx, 9001, i, flags)
    }

    /** 流量保护把下载暂停了：提醒一次（App 在后台时也能看到），可以直接点「继续用流量下载」 */
    fun metered(ctx: Context, remaining: Long) {
        notify(ctx, METERED_ID, NotificationCompat.Builder(ctx, CH_RESULT)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("正在用移动数据，下载已暂停")
            .setContentText((if (remaining > 0) "还剩约 ${fmtSize(remaining)} · " else "") + "连上 Wi-Fi 后自动继续")
            .setContentIntent(openApp(ctx))
            .addAction(0, "继续用流量下载", meteredContinue(ctx))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true))
    }

    fun cancelMetered(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(METERED_ID)

    /** 只有流量保护暂停着的任务时，常驻通知显示「等连上 Wi-Fi」 */
    private fun heldProgress(ctx: Context): Notification {
        val left = NetGuard.remaining()
        return NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("等连上 Wi-Fi 再下载")
            .setContentText("${NetGuard.heldCount()} 个下载已暂停" + if (left > 0) "，还剩约 ${fmtSize(left)}" else "")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)        // 安卓 8 以前没有渠道，按这个排（和渠道的 IMPORTANCE_LOW 一样）
            .setContentIntent(openApp(ctx))
            .addAction(0, "继续用流量下载", meteredContinue(ctx))
            .build()
    }

    /** 只在下载软件的新版安装包时的通知 */
    private fun updateProgress(ctx: Context): Notification {
        val u = AppUpdate
        val size = if (u.total > 0) u.total else u.release?.size ?: 0L
        return NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("正在下载新版本 ${u.release?.version.orEmpty()}")
            .setContentText(u.note.ifEmpty {
                listOfNotNull(if (size > 0) doneOf(u.done, size) else null,
                    if (u.speed > 0) "${fmtSize(u.speed)}/s" else null).joinToString("  ·  ")
            })
            .setProgress(100, (u.fraction * 100).toInt(), size <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)        // 安卓 8 以前没有渠道，按这个排（和渠道的 IMPORTANCE_LOW 一样）
            .setContentIntent(openApp(ctx))
            .build()
    }

    private const val UPDATE_ID = 9002

    private fun openUpdate(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, UPDATE_ID, Intent(ctx, MainActivity::class.java).setAction(AppUpdate.ACTION_INSTALL).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** 新版安装包下好了，但是更新窗口没开着（App 在后台时也没法直接弹安装界面）：点通知接着装 */
    fun updateReady(ctx: Context, version: String) = notify(ctx, UPDATE_ID, NotificationCompat.Builder(ctx, CH_RESULT)
        .setSmallIcon(R.drawable.ic_stat_download)
        .setContentTitle("新版本 $version 已经下好")
        .setContentText("核对过没有问题，点这里安装")
        .setContentIntent(openUpdate(ctx))
        .setAutoCancel(true))

    fun updateFailed(ctx: Context, version: String) = notify(ctx, UPDATE_ID, NotificationCompat.Builder(ctx, CH_RESULT)
        .setSmallIcon(R.drawable.ic_stat_download)
        .setContentTitle("新版本 $version 没有下成")
        .setContentText("点这里看原因、重试")
        .setContentIntent(openUpdate(ctx))
        .setAutoCancel(true))

    fun cancelUpdateReady(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(UPDATE_ID)

    private const val TAP_ID = 9003

    /**
     * 定时下载到点了、追更找到新视频，但手机不让从后台开始下载（安卓 12 起，没允许精确定时、也没开「后台下载不限速」时）：
     * 点一下打开 App 就开始（MainActivity.onResume → Scheduler.onForeground）
     */
    fun tapToStart(ctx: Context, why: String) {
        ensureChannels(ctx)
        notify(ctx, TAP_ID, NotificationCompat.Builder(ctx, CH_SCHEDULE)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(why)
            .setContentText("点一下开始下载（在设置 → 后台与网站登录 里允许后台运行、精确定时后会自动开始）")
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText("点一下开始下载。\n想让它以后自动开始：设置 → 后台与网站登录，打开「后台下载不限速」和「精确定时」。"))
            .setContentIntent(openApp(ctx))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true))
    }

    fun cancelTapToStart(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(TAP_ID)

    private fun followId(title: String) = 9100 + (title.hashCode() and 0x3ff)

    /** 追更找到新视频、已经加入下载列表 */
    fun followFound(ctx: Context, title: String, count: Int, waiting: Boolean) {
        ensureChannels(ctx)
        notify(ctx, followId(title), NotificationCompat.Builder(ctx, CH_SCHEDULE)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("追更：$title 有 $count 个新视频")
            .setContentText(if (waiting) "已加入下载列表，连上 Wi-Fi 并充电时开始下载" else "已加入下载列表")
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true))
    }

    /** 追更停下来了（要登录、链接失效）：要用户处理 */
    fun followStopped(ctx: Context, title: String, reason: String) {
        ensureChannels(ctx)
        notify(ctx, followId(title), NotificationCompat.Builder(ctx, CH_SCHEDULE)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("追更已暂停：$title")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true))
    }

    /** 只在上传到谷歌云盘（或者等着在浏览器里授权登录）时的通知 */
    private fun cloudProgress(ctx: Context): Notification {
        val k = CloudKeepAlive
        val titles = k.titles
        val title = when {
            k.busy && titles.isEmpty() -> "正在连接谷歌云盘…"
            titles.size == 1 -> "上传到谷歌云盘 · ${titles[0]}"
            titles.isNotEmpty() -> "正在上传 ${titles.size} 项到谷歌云盘"
            k.pending == 0 && k.waitingSignIn -> "正在登录 ${k.signIn}…"
            else -> "正在上传到谷歌云盘…"
        }
        val text = listOfNotNull(
            if (k.total > 0) doneOf(k.done, k.total) else null,
            if (k.speed > 0) "${fmtSize(k.speed)}/s" else null,
        ).joinToString("  ·  ").ifEmpty { if (k.busy || k.waitingSignIn) "在浏览器里完成授权后回到 App" else "准备上传…" }
        val pct = if (k.total > 0) (k.done * 100 / k.total).toInt().coerceIn(0, 100) else 0
        return NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, k.total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)        // 安卓 8 以前没有渠道，按这个排（和渠道的 IMPORTANCE_LOW 一样）
            .setContentIntent(openApp(ctx))
            .build()
    }

    /** 一项（一个视频连同字幕，或一批网盘文件）上传完 / 失败 */
    fun cloudDone(ctx: Context, g: CloudGroup) {
        val ok = g.state == TaskStatus.DONE
        val view = if (ok) Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/drive/my-drive"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else Intent(ctx, MainActivity::class.java)
        val pi = PendingIntent.getActivity(ctx, g.title.hashCode(), view, PendingIntent.FLAG_IMMUTABLE)
        notify(ctx, 7000 + (g.title.hashCode() and 0xfff), NotificationCompat.Builder(ctx, CH_RESULT)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(if (ok) "已上传到谷歌云盘" + if (g.n > 1) " · ${g.n} 个文件" else ""
                else if (g.state == "partial") g.partialText() else "上传到谷歌云盘失败")
            .setContentText(if (ok) g.title else "${g.title}：${g.error}")
            .setContentIntent(pi)
            .setAutoCancel(true))
    }

    /** 网盘的一批文件下完了（点通知打开系统的「下载」文件夹） */
    fun panDone(ctx: Context, title: String, count: Int, dir: String, what: String = "网盘") {
        val view = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(ctx, title.hashCode(), view, PendingIntent.FLAG_IMMUTABLE)
        val where = dir.substringAfter("/Download/", dir)
        notify(ctx, 5000 + (title.hashCode() and 0xfff), NotificationCompat.Builder(ctx, CH_RESULT)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("${what}下载完成 · $count 个文件")
            .setContentText("$title（已存到 下载/$where）")
            .setContentIntent(pi)
            .setAutoCancel(true))
    }

    private fun post(ctx: Context, task: DownloadTask, b: NotificationCompat.Builder) = notify(ctx, 1000 + task.id.toInt(), b)

    private fun notify(ctx: Context, id: Int, b: NotificationCompat.Builder) {
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return
        try {
            NotificationManagerCompat.from(ctx).notify(id, b.build())
        } catch (_: SecurityException) {
            // 用户没给通知权限：不提醒，不影响下载
        }
    }
}
