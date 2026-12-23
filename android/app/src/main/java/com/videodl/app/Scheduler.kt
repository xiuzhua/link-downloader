package com.videodl.app

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/*
 * 定时下载、追更：App 不在前台（甚至进程已经被系统收掉、手机重启过）时怎么醒过来开始下载。
 *
 * 真正的下载一直交给前台服务 DownloadService（通知栏有进度，锁屏、切走都不停）。难的是「从后台把前台服务叫起来」：
 *  · 安卓 7（24、25）：后台随便 startService。
 *  · 安卓 8～11（26～30）：后台可以 startForegroundService，5 秒内转到前台就行（DownloadService.onCreate 里就转）。
 *  · 安卓 12 起（31+）：后台一般不让启动前台服务，会抛 ForegroundServiceStartNotAllowedException。允许的几种里和这里有关的：
 *      1. 精确闹钟（setExactAndAllowWhileIdle）响的那一下：系统临时放行几秒（官方列的例外：精确闹钟完成用户要的操作）；
 *      2. 用户允许了「不受电池优化限制」（App 已有的「后台下载不限速」，见 SettingsModel.maybeAskBattery）；
 *      3. 开机广播、点通知（用户点的都算）。
 *    JobScheduler 的后台任务本身不在例外里（安卓 14 的「用户发起的数据传输任务」要另申请权限、只能在前台安排，这里不用）。
 *
 * 所以：
 *  · 定时（到某个时间）：AlarmManager。安卓 12 起能精确定时要用户在系统里允许（SCHEDULE_EXACT_ALARM；不用 USE_EXACT_ALARM，
 *    那个只给闹钟、日历类 App）。允许了用 setExactAndAllowWhileIdle，响了直接起前台服务；没允许就用 setAndAllowWhileIdle
 *    （不用权限，省电模式里也会响，但系统可能推迟，最多约一小时），响了先试着起前台服务，起不来就发通知「点一下开始」。
 *    安卓 12 以前精确闹钟不用权限。闹钟重启手机会丢：开机广播里按记下的时间重新定（ScheduleReceiver）。
 *  · 等连上 Wi-Fi 并充电：JobScheduler（不计费网络 + 充电 + 最早时间，persisted，重启后系统自己恢复，要 RECEIVE_BOOT_COMPLETED）。
 *    条件满足时任务被叫醒，按 [kick] 的顺序把前台服务叫起来。
 *  · 追更：JobScheduler 的一次性任务（最早时间 + 有网络），检查（读列表、比对、解析新视频）就在任务里做，
 *    几分钟以内做得完；找到新视频后同样按 [kick] 交给前台服务下载。
 *  · [kick]：①直接起前台服务（安卓 12 以前、或者已经不受电池优化限制、或者 App 在前台时都行）；
 *    ②起不来、又能用精确闹钟：定一个 1 秒后响的精确闹钟，响的时候再起（例外 1）；③都不行：发通知「点一下开始」，
 *    任务在下载列表里写着「等待开始」，打开 App 也会自动开始。
 *  · 省电模式（Doze）：闹钟都用 AllowWhileIdle 的写法；JobScheduler 由系统在维护窗口里跑，追更会晚一些，没关系。
 *  · 小米 / OPPO / vivo / 华为 / 荣耀 / 三星等系统会额外拦后台：开追更、定时时提醒允许自启动、后台运行（romTip、帮助里的说明）。
 *    被一键清理（强行停止）后闹钟和后台任务都会被系统清掉：重新打开 App 时 [sync]、FollowJobs.schedule 会重新安排。
 */
object Scheduler {
    const val ACTION_ALARM = "com.videodl.app.SCHEDULE_ALARM"
    /** [kick] 里借用的马上就响的精确闹钟 */
    const val ACTION_RELAY = "com.videodl.app.SCHEDULE_RELAY"
    const val EXTRA_WHY = "why"
    const val FOLLOW_JOB = 7101
    const val WAIT_JOB = 7102
    private const val PREFS = "schedule"
    private const val TAG = "schedule"

    /** 正在后台准备（初始化解析组件、恢复下载列表）。前台服务这时不能因为「没有任务」自己停掉（见 DownloadService.working） */
    @Volatile var waking = 0
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** 系统刚因为「连着 Wi-Fi 并在充电」叫醒过 WAIT_JOB：这之后一会儿按系统说的算。
     *  自己查的网络（开着 VPN 时）可能和系统的看法不一样，不然会出现任务被叫醒、又不算满足、又被叫醒的来回 */
    @Volatile var idleSeenAt = 0L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ 手机现在的状态

    /** 能不能定精确闹钟（安卓 12 起要用户在系统设置里允许） */
    fun canExact(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    /** 连着不计费的网络（Wi-Fi、网线）。开着 VPN 时按它底下实际走的网络算（和 NetGuard 一样） */
    fun unmetered(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }.getOrDefault(false)

    /** 插着电（充满了还插着也算） */
    fun charging(ctx: Context): Boolean = runCatching {
        // 粘性广播：不注册接收器，只读最后一次的电池状态
        val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }.getOrDefault(false)

    // ------------------------------------------------------------ 定闹钟、后台任务

    private fun alarmIntent(ctx: Context, action: String, why: String = ""): PendingIntent =
        PendingIntent.getBroadcast(ctx, if (action == ACTION_RELAY) 2 else 1,
            Intent(ctx, ScheduleReceiver::class.java).setAction(action).putExtra(EXTRA_WHY, why),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** 定闹钟。返回是不是精确的。RTC_WAKEUP：手机睡着也叫醒；AllowWhileIdle：省电模式（Doze）里也响 */
    private fun arm(ctx: Context, at: Long, pi: PendingIntent): Boolean {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return false
        if (canExact(ctx)) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                return true
            } catch (_: SecurityException) {
                // 刚好被用户收回了精确闹钟的权限：下面退回不精确的
            }
        }
        // 不精确的：系统可能推迟（安卓 12 起最多约一小时），不需要任何权限
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }.onFailure { Log.w(TAG, "定闹钟失败", it) }
        return false
    }

    /**
     * 按下载列表里等着的任务定好闹钟、后台任务；没有等着的就取消。只在主线程调用（读下载列表）。
     * 每次加入、开始、取消、移除定时任务，恢复下载列表以后都调一次。
     */
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val rules = DownloadRepo.tasks.filter { it.status == TaskStatus.PAUSED }.mapNotNull { it.startRule }
        // 只等时间的：最早的那个定闹钟（同时也记下来，重启手机后重新定）
        val at = rules.filter { !it.idle && !it.timeReached(now) }.minOfOrNull { it.at } ?: 0L
        // 每次都重新定：被一键清理（强行停止）过的话，系统已经把闹钟清掉了，记下的时间还在。同一个 PendingIntent 会替换掉原来的
        prefs(app).edit().putLong("alarm_at", at).apply()
        val pi = alarmIntent(app, ACTION_ALARM)
        if (at > 0) arm(app, at, pi) else app.getSystemService(AlarmManager::class.java)?.cancel(pi)
        // 要等 Wi-Fi 和充电的：一个后台任务，最早的那个时间以后，条件满足时系统叫醒
        val idle = rules.filter { it.idle }
        val js = app.getSystemService(JobScheduler::class.java) ?: return
        if (idle.isEmpty()) {
            prefs(app).edit().remove("wait_job_at").apply()
            js.cancel(WAIT_JOB)
            return
        }
        val earliest = idle.minOf { it.at }.coerceAtLeast(0)
        // 一样的任务已经排着：不重排（重排会让系统从头算，等着的条件又要重新等）
        if (js.getPendingJob(WAIT_JOB) != null && prefs(app).getLong("wait_job_at", -1) == earliest) return
        val job = JobInfo.Builder(WAIT_JOB, ComponentName(app, ScheduleJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresCharging(true)
            .setMinimumLatency((earliest - now).coerceAtLeast(0))
            .setPersisted(true)
            .build()
        if (runCatching { js.schedule(job) }.onFailure { Log.w(TAG, "安排等 Wi-Fi 的任务失败", it) }.getOrDefault(0) == JobScheduler.RESULT_SUCCESS)
            prefs(app).edit().putLong("wait_job_at", earliest).apply()
    }

    /** 开机、App 更新后：闹钟被系统清掉了，按记下的时间重新定（错过了的 1 分钟后响）。后台任务是 persisted 的，系统自己会恢复 */
    fun rearm(ctx: Context) {
        val app = ctx.applicationContext
        val at = prefs(app).getLong("alarm_at", 0)
        if (at > 0) arm(app, maxOf(at, System.currentTimeMillis() + 60_000), alarmIntent(app, ACTION_ALARM))
    }

    /**
     * 有任务现在就该开始了（定时到点、Wi-Fi 和充电都有了、追更找到了新视频）。按顺序试（为什么见文件开头）：
     * ①直接叫起前台服务；②叫不起来、能用精确闹钟：借一个 1 秒后响的精确闹钟再叫；③发通知「点一下开始」。
     * [why]：发通知时写什么
     */
    fun kick(ctx: Context, why: String) {
        val app = ctx.applicationContext
        if (DownloadService.wake(app)) return
        if (Build.VERSION.SDK_INT >= 31 && canExact(app) &&
            arm(app, System.currentTimeMillis() + 1_000, alarmIntent(app, ACTION_RELAY, why))) return
        Notifier.tapToStart(app, why)
    }

    /** 前台服务被叫醒了（DownloadService.onStartCommand）：准备好、恢复下载列表，开始到点的任务。主线程调用 */
    fun onWake(ctx: Context) {
        val app = ctx.applicationContext as Application
        waking++
        scope.launch {
            try {
                if (Background.prepare(app)) startDue(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "后台开始下载失败", e)
            } finally {
                waking--
            }
        }
    }

    /** 主线程：开始到点了的（条件都满足的）任务，返回开始了几个。之后重新定闹钟 */
    fun startDue(ctx: Context): Int {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val idleOk = now - idleSeenAt < 10 * 60_000L || unmetered(app) && charging(app)
        // 下载列表是新的在前：从旧的开始
        val due = DownloadRepo.tasks.filter { it.status == TaskStatus.PAUSED && it.startRule?.due(now, idleOk, idleOk) == true }.reversed()
        due.forEach { DownloadRepo.startWaiting(it, sync = false) }
        sync(app)
        if (due.isNotEmpty()) Notifier.cancelTapToStart(app)
        return due.size
    }

    /** 回到 App（界面在前台，可以直接开始）：下载列表恢复好了的话，开始已经到点的，重新定闹钟（被一键清理过的话闹钟已经没了） */
    fun onForeground(ctx: Context) {
        if (!DownloadRepo.restored) return
        startDue(ctx)
    }
}

/**
 * 没打开界面时（闹钟、后台任务叫醒的）也能下载：准备好解析组件、下载设置（和 MainViewModel.init 读的是同一组）、流量保护，
 * 恢复下载列表。界面开着时调用也没关系：做过的不再做，设置本来就一样。
 */
object Background {
    private val lock = Mutex()
    private var applied = false

    suspend fun prepare(app: Application): Boolean {
        if (!AppInit.ensure(app).await()) return false
        lock.withLock {
            if (!applied) {
                val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
                withContext(Dispatchers.Main) {
                    DownloadRepo.attach(app)
                    DownloadRepo.wantSubs = prefs.getBoolean("want_subs", true)
                    DownloadRepo.wantCover = prefs.getBoolean("want_cover", false)
                    DownloadRepo.wantDanmaku = prefs.getBoolean("want_danmaku", false)
                    DownloadRepo.danmakuFps = prefs.getInt("danmaku_fps", 60).let { if (it == 120) 120 else 60 }
                    DownloadRepo.danmakuArea = prefs.getInt("danmaku_area", 75).let { if (it in MainViewModel.DANMAKU_AREAS) it else 75 }
                    DownloadRepo.danmakuHevc = prefs.getBoolean("danmaku_hevc", false)
                    DownloadRepo.danmakuPreferFps = prefs.getBoolean("danmaku_prefer_fps", false)
                    NetGuard.attach(app)
                    NetGuard.changeMode(prefs.getString("metered_mode", "ask").let { if (it == "continue" || it == "wifi") it else "ask" })
                }
                val codec = prefs.getString("codec_pref", null)?.takeIf { it == "quality" || it == "best" || it in MainViewModel.CODECS } ?: "compat"
                withContext(Dispatchers.IO) {
                    runCatching { PyBridge.setCodecPref(codec) }
                    runCatching { PyBridge.setShowHdr(prefs.getBoolean("show_hdr", true)) }
                    runCatching { PyBridge.setConnections(prefs.getInt("connections", 8).coerceIn(1, 32)) }
                }
                applied = true
            }
        }
        DownloadRepo.restore()
        (app as LinkApplication).cloud.start()
        return true
    }
}

/** 闹钟（定时下载到点、[Scheduler.kick] 借的精确闹钟）、开机、App 更新、精确闹钟权限变了 */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Scheduler.ACTION_ALARM, Scheduler.ACTION_RELAY -> {
                // 精确闹钟响的这一下系统允许启动前台服务；不精确的闹钟（没允许精确定时）多半不行，那就发通知让用户点
                val why = intent.getStringExtra(Scheduler.EXTRA_WHY).orEmpty().ifEmpty { "定时下载到时间了" }
                if (!DownloadService.wake(ctx)) Notifier.tapToStart(ctx, why)
            }
            Intent.ACTION_BOOT_COMPLETED, "android.intent.action.QUICKBOOT_POWERON", Intent.ACTION_MY_PACKAGE_REPLACED,
            // 安卓 12 起用户在系统里允许了精确定时（AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED，安卓 12 才有这个常量）
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" -> {
                Scheduler.rearm(ctx)
                // 追更的后台任务也重新安排一次（个别系统重启后不恢复 persisted 的任务）。读文件放到后台线程
                val pending = goAsync()
                Thread {
                    try {
                        FollowJobs.schedule(ctx.applicationContext, FollowStore.readFile(ctx.applicationContext))
                    } catch (e: Exception) {
                        Log.w("schedule", "重新安排追更失败", e)
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
        }
    }
}

/**
 * JobScheduler 叫醒的：WAIT_JOB 连上 Wi-Fi 并充电了；FOLLOW_JOB 该检查追更了。
 * 后台任务里不能直接起前台服务（安卓 12 起），所以下载交给 [Scheduler.kick]；追更的检查（几分钟以内）就在这里做。
 */
class ScheduleJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var follow: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        when (params.jobId) {
            Scheduler.WAIT_JOB -> {
                Scheduler.idleSeenAt = System.currentTimeMillis()
                Scheduler.kick(this, "已连上 Wi-Fi 并在充电，可以开始定时下载了")
                return false
            }
            Scheduler.FOLLOW_JOB -> {
                val app = application
                follow?.cancel()
                follow = scope.launch {
                    try {
                        FollowChecker.runDue(app)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("follow", "检查追更失败", e)
                    } finally {
                        jobFinished(params, false)
                        // 不论查完没有，按各个追更的下次时间重新安排（被系统叫停时，没查到的还是到期的，会尽快再来）
                        FollowJobs.schedule(app, FollowStore.current(app), minDelay = 15 * 60_000L)
                    }
                }
                return true
            }
        }
        return false
    }

    /** 系统叫停（没网了、超时了）：停下手里的，下一次由上面的 finally 安排 */
    override fun onStopJob(params: JobParameters): Boolean {
        if (params.jobId == Scheduler.FOLLOW_JOB) follow?.cancel()
        return false
    }

    override fun onDestroy() {
        follow?.cancel()
        super.onDestroy()
    }
}
