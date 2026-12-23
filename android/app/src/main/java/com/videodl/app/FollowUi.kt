package com.videodl.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

// ================================================================ 追更页

/** 清晰度的几个选项（和选集里的「解析完自动下载」一样） */
private val RES_CHOICES = listOf(0 to "最高", 1080 to "1080p", 720 to "720p", 480 to "480p")

private fun resLabel(f: Follow) = if (f.audioOnly) "仅音频" else RES_CHOICES.firstOrNull { it.first == f.res }?.second ?: "最高"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FollowsScreen(vm: MainViewModel, back: () -> Unit) {
    val follows = vm.follow.follows
    LaunchedEffect(Unit) { vm.follow.refresh(); vm.refreshBattery() }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        TopBar("追更", back) {
            if (follows.any { !it.paused }) TextButton(onClick = { vm.follow.checkAll() }, enabled = FollowChecker.checking.isEmpty()) {
                Text("全部检查", color = P.brand)
            }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (follows.isEmpty()) item {
                EmptyState("还没有追更", "粘贴 UP 主主页、合集、收藏夹、播放列表、频道的链接，在选集窗口里点「追更」。" +
                    "以后有新视频会自动加入下载")
            } else item(key = "info") {
                val limited = !vm.bgUnrestricted || !vm.follow.exactAllowed
                Column {
                    Text("每 ${vm.follow.hours} 小时检查一次（设置 → 后台与网站登录 里可以改）。只下追更以后的新视频。",
                        fontSize = 13.sp, color = P.text3, lineHeight = 19.sp)
                    if (limited) Text("App 不在前台时可能被系统拦着，到时间不检查、不下载：点这里看怎么允许",
                        fontSize = 13.sp, color = P.warn, lineHeight = 19.sp,
                        modifier = Modifier.padding(top = 4.dp).clip(RoundedCornerShape(6.dp)).clickable { vm.follow.hint = true })
                }
            }
            items(follows, key = { "f${it.id}" }) { FollowCard(it, vm) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FollowCard(f: Follow, vm: MainViewModel) {
    var confirm by remember(f.id) { mutableStateOf(false) }
    val now = System.currentTimeMillis()
    val checking = FollowChecker.checking == f.id
    CardBox(padding = 12.dp) {
        Text(f.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold, color = P.text,
            fontSize = 15.sp, lineHeight = 20.sp)
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (f.platform.isNotEmpty()) { PlatformTag(f.platform); Spacer(Modifier.width(6.dp)) }
            Text(listOf(f.kind, resLabel(f), if (f.idle) "Wi-Fi 和充电时下" else "").filter { it.isNotEmpty() }.joinToString(" · "),
                fontSize = 12.sp, color = P.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val (status, color) = when {
            checking -> "正在检查…" to P.brand
            f.stop.isNotEmpty() -> f.stop to P.err
            f.paused -> "已暂停，不会自动检查" to P.warn
            else -> f.message to P.text2
        }
        if (status.isNotEmpty()) Text(status, fontSize = 13.sp, lineHeight = 18.sp, color = color, modifier = Modifier.padding(top = 8.dp))
        if (f.stop.isNotEmpty() && f.message.isNotEmpty()) Text(f.message, fontSize = 12.sp, lineHeight = 17.sp, color = P.text3)
        val meta = listOfNotNull(
            if (f.lastCheck > 0) "上次检查 ${ClockRules.moment(f.lastCheck, now)}" else null,
            if (f.active && f.nextCheck > now) "下次约 ${ClockRules.moment(f.nextCheck, now)}" else null,
            if (f.found > 0) "共加入下载 ${f.found} 个" else null,
        )
        if (meta.isNotEmpty()) Text(meta.joinToString(" · "), fontSize = 12.sp, color = P.text3, modifier = Modifier.padding(top = 2.dp))
        FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { confirm = true }) { Text("取消追更", color = P.text3) }
            TextButton(onClick = { vm.follow.open(f) }) { Text("打开列表", color = P.text2) }
            OutlineButton(if (f.paused) "继续追更" else "暂停", icon = if (f.paused) LineIcons.Play else LineIcons.Pause) {
                vm.follow.setPaused(f, !f.paused)
            }
            PrimaryButton(if (checking) "正在检查…" else "立即检查", icon = LineIcons.Refresh,
                enabled = FollowChecker.checking.isEmpty()) { vm.follow.checkNow(f) }
        }
    }
    if (confirm) VdAlert("取消追更？", "以后不再检查「${f.title}」有没有新视频。已经下载的、在下载列表里的不受影响。", "取消追更", danger = true,
        dismiss = "不了", onConfirm = { confirm = false; vm.follow.remove(f) }, onDismiss = { confirm = false })
}

// ================================================================ 开始追更

@Composable
internal fun FollowDialog(a: FollowAsk, vm: MainViewModel) {
    var res by remember { mutableIntStateOf(0) }
    var audio by remember { mutableStateOf(vm.wantAudioOnly) }
    var idle by remember { mutableStateOf(false) }
    var backfill by remember { mutableIntStateOf(0) }
    val have = a.sheet.episodes.count { !it.invalid }
    Dialog(onDismissRequest = { vm.follow.ask = null }) {
        Surface(shape = RoundedCornerShape(22.dp), color = P.surface) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                Text("追更", fontSize = 18.sp, color = P.text)
                Text(a.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = P.text, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                Text("每 ${vm.follow.hours} 小时检查一次，有新视频就按下面的清晰度加入下载。现在已有的 $have 个不下载。" +
                    "B站 UP 主的投稿每次只看最新一页。",
                    fontSize = 13.sp, color = P.text3, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp))
                Spacer(Modifier.height(14.dp))
                Text("清晰度", fontSize = 14.sp, color = P.text2)
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (audio) Text("仅音频（声音最好的那条）", fontSize = 13.sp, color = P.text2, modifier = Modifier.weight(1f))
                    else Box(Modifier.weight(1f)) { Choice(RES_CHOICES, res) { res = it } }
                }
                ToggleLine("仅音频", audio) { audio = it }
                ToggleLine("只在连着 Wi-Fi 并充电时下载新视频", idle) { idle = it }
                Text("也下载已有的最近几个", fontSize = 14.sp, color = P.text2, modifier = Modifier.padding(top = 8.dp))
                Box(Modifier.padding(top = 6.dp)) {
                    Choice(listOf(0 to "不下", 1 to "1 个", 3 to "3 个", 5 to "5 个", 10 to "10 个"), backfill) { backfill = it }
                }
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { vm.follow.ask = null }) { Text("取消", color = P.text2) }
                    Spacer(Modifier.width(6.dp))
                    PrimaryButton("开始追更", icon = LineIcons.Bookmark) { vm.follow.create(a, res, audio, idle, backfill) }
                }
            }
        }
    }
}

@Composable
private fun ToggleLine(text: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onChange(!on) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(text, fontSize = 14.sp, color = P.text, modifier = Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = onChange)
    }
}

// ================================================================ 定时下载

/** 要定时下载的卡片：一张（卡片上的时钟按钮），或者全部（「全部下载」旁边的时钟） */
class ScheduleAsk(val items: List<VideoItem>)

/** 打开系统的「闹钟和提醒」权限页（安卓 12 起才有），打不开就打开本应用的设置页 */
internal fun openExactAlarmSettings(ctx: Context) {
    val pkg = Uri.parse("package:${ctx.packageName}")
    runCatching {
        if (Build.VERSION.SDK_INT >= 31) ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg))
        else error("安卓 12 以前不用这个权限")
    }.recoverCatching {
        ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScheduleDialog(ask: ScheduleAsk, vm: MainViewModel) {
    val ctx = LocalContext.current
    var timed by remember { mutableStateOf(true) }
    var idle by remember { mutableStateOf(false) }
    var hour by remember { mutableIntStateOf(2) }
    var minute by remember { mutableIntStateOf(0) }
    var inHour by remember { mutableStateOf(false) }          // 选的是「1 小时后」
    LaunchedEffect(Unit) { vm.follow.refresh() }
    val now = System.currentTimeMillis()
    val at = if (!timed) 0L else if (inHour) ClockRules.later(60, now) else ClockRules.nextAt(hour, minute, now)
    val rule = StartRule(at, idle)
    val n = ask.items.count { it.state == "ok" }
    Dialog(onDismissRequest = { vm.scheduleFor = null }) {
        Surface(shape = RoundedCornerShape(22.dp), color = P.surface) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                Text("定时下载", fontSize = 18.sp, color = P.text)
                Text((if (n == 1) "这个视频" else "$n 个视频") + "按卡片上选好的清晰度加入下载列表，先不开始。",
                    fontSize = 13.sp, color = P.text3, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp))
                Spacer(Modifier.height(10.dp))
                ToggleLine("到点再开始", timed) { timed = it }
                if (timed) {
                    // 字大、屏幕窄时放不下：换行
                    FlowRow(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        TimeChip("1 小时后", inHour) { inHour = true }
                        listOf(23 to 0, 2 to 0, 7 to 0).forEach { (h, m) ->
                            TimeChip("%d:%02d".format(java.util.Locale.ROOT, h, m), !inHour && hour == h && minute == m) {
                                inHour = false; hour = h; minute = m
                            }
                        }
                    }
                    // 选的是「1 小时后」时显示那个时间；一点加减号就换成按小时、分钟定
                    val shownH = if (inHour) ClockRules.hm(at).take(2).toInt() else hour
                    val shownM = if (inHour) ClockRules.hm(at).takeLast(2).toInt() else minute
                    fun fromChip() { if (inHour) { hour = shownH; minute = shownM; inHour = false } }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TimeStepper("%02d".format(java.util.Locale.ROOT, shownH)) { d -> fromChip(); hour = (hour + d + 24) % 24 }
                        Text(" : ", fontSize = 18.sp, color = P.text)
                        TimeStepper("%02d".format(java.util.Locale.ROOT, shownM)) { d -> fromChip(); minute = (minute / 5 * 5 + d * 5 + 60) % 60 }
                    }
                    if (!vm.follow.exactAllowed) Text("系统没允许本应用「精确定时」：可能会晚一些开始（最多约一小时），App 不在前台时可能要点一下通知才开始。点这里去允许",
                        fontSize = 12.sp, color = P.warn, lineHeight = 17.sp,
                        modifier = Modifier.padding(top = 6.dp).clip(RoundedCornerShape(6.dp)).clickable { openExactAlarmSettings(ctx) })
                }
                ToggleLine("等连上 Wi-Fi 并在充电时再下", idle) { idle = it }
                Text(if (rule.waits) "将在下载列表里显示「${ClockRules.waitLabel(rule, now)}」" else "请至少选一个条件",
                    fontSize = 13.sp, color = if (rule.waits) P.text2 else P.warn, lineHeight = 19.sp, modifier = Modifier.padding(top = 8.dp))
                if (LocalShowTips.current) Text("到时间手机要开着机。等着的任务可以在下载页点「现在开始」或取消；网盘、BT、Telegram 的下载不能定时。",
                    fontSize = 12.sp, color = P.text3, lineHeight = 17.sp, modifier = Modifier.padding(top = 6.dp))
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { vm.scheduleFor = null }) { Text("取消", color = P.text2) }
                    Spacer(Modifier.width(6.dp))
                    PrimaryButton("加入定时下载", icon = LineIcons.Clock, enabled = rule.waits && n > 0) {
                        // 按点下去这一刻重新算一次：对话框开着的时候时间在走
                        val t = System.currentTimeMillis()
                        val chosen = StartRule(if (!timed) 0L else if (inHour) ClockRules.later(60, t) else ClockRules.nextAt(hour, minute, t), idle)
                        vm.downloadLater(ask.items, chosen)
                    }
                }
            }
        }
    }
}

@Composable
private fun TimeChip(text: String, on: Boolean, onClick: () -> Unit) {
    Text(text, fontSize = 13.sp, color = if (on) P.accent else P.text2,
        modifier = Modifier.clip(CircleShape).background(if (on) P.tintAccent else Color.Transparent)
            .border(1.dp, if (on) P.accent.copy(alpha = 0.4f) else P.borderStrong, CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 6.dp))
}

/** 「−  02  +」：点减号、加号改小时 / 分钟 */
@Composable
private fun TimeStepper(value: String, onStep: (Int) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(10.dp)).background(P.subtle).padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
        for (d in listOf(-1, 0, 1)) {
            if (d == 0) {
                Text(value, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = P.text, modifier = Modifier.padding(horizontal = 10.dp))
                continue
            }
            Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable { onStep(d) }.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text(if (d < 0) "−" else "+", fontSize = 18.sp, color = P.text)
            }
        }
    }
}

// ================================================================ 后台运行的提醒、设置

/** 开了追更或定时以后提醒一次：App 不在前台时，很多手机会拦着闹钟和后台任务 */
@Composable
internal fun BackgroundHintDialog(vm: MainViewModel) {
    val ctx = LocalContext.current
    val text = listOfNotNull(
        if (!vm.bgUnrestricted) "· 允许本应用不受电池优化限制（设置里的「后台下载不限速」）：后台到点了才能直接开始下载。" else null,
        if (!vm.follow.exactAllowed) "· 允许「精确定时」（闹钟和提醒）：定时下载按时开始。" else null,
        "· " + romTip(Build.MANUFACTURER),
    ).joinToString("\n")
    AlertDialog(onDismissRequest = { vm.follow.hint = false }, containerColor = P.surface, shape = RoundedCornerShape(22.dp),
        title = { Text("让追更、定时下载按时进行", color = P.text, fontSize = 18.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("App 不在前台时，手机系统常常拦着后台的闹钟和任务。要按时检查、按时开始，请：\n$text",
                    color = P.text2, fontSize = 14.sp, lineHeight = 21.sp)
                if (!vm.follow.exactAllowed) TextButton(onClick = { openExactAlarmSettings(ctx) }) { Text("去允许精确定时", color = P.accent) }
                // 华为（鸿蒙 4 及以下、EMUI）：电池优化管不到「应用启动管理」，直接带过去（Huawei.kt）
                if (Huawei.isHuawei) TextButton(onClick = {
                    if (!Huawei.openLaunchManager(ctx)) vm.toast("没能直接打开，请在系统设置里搜「应用启动管理」")
                }) { Text("去「应用启动管理」", color = P.accent) }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.follow.hint = false; if (!vm.bgUnrestricted) requestUnrestricted(ctx, vm) }) {
                Text(if (vm.bgUnrestricted) "知道了" else "去开启", color = P.accent)
            }
        },
        dismissButton = if (vm.bgUnrestricted) null else ({ TextButton(onClick = { vm.follow.hint = false }) { Text("以后再说", color = P.text2) } }))
}

/** 设置 → 后台与网站登录：追更多久查一次、精确定时、各家手机要另外允许的 */
@Composable
internal fun ScheduleRows(vm: MainViewModel) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { vm.follow.refresh() }
    SettingsRow(LineIcons.Bookmark, "追更检查间隔", "每隔多久重新读一次追更的列表，有新视频就下载。隔得太近容易被网站限制",
        subtitleIsTip = true) {
        Choice(FollowRules.INTERVALS.map { it to "$it 小时" }, vm.follow.hours) { vm.follow.chooseHours(it) }
    }
    if (Build.VERSION.SDK_INT >= 31) SettingsRow(LineIcons.Clock, "精确定时",
        if (vm.follow.exactAllowed) "已允许：定时下载按时开始" else "未允许：定时下载可能晚一些开始，App 在后台时可能要点一下通知才开始",
        subtitleColor = if (vm.follow.exactAllowed) P.ok else P.warn,
        onClick = if (vm.follow.exactAllowed) null else ({ openExactAlarmSettings(ctx) })) {
        if (!vm.follow.exactAllowed) Text("去允许", color = P.accent, fontSize = 14.sp)
    }
    SettingsRow(LineIcons.Help, "自启动和后台运行", "小米、OPPO、vivo、华为、荣耀、三星等手机要在系统里另外允许，追更和定时下载才能按时进行",
        onClick = { vm.follow.hint = true }) {
        LIcon(LineIcons.ChevronRight, P.text3, 18.dp)
    }
}
