package com.videodl.app

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp

/**
 * 「粘贴并解析」的快捷入口：下拉栏（鸿蒙叫控制中心）里的按钮，和桌面图标长按出来的菜单、单独放到桌面的图标。
 *
 * 安卓 10（鸿蒙 2）起，只有正在前台、窗口拿到焦点的应用才读得到剪贴板，下拉栏的按钮自己在后台读，拿到的是空的。
 * 所以按钮只负责把主界面叫出来，等窗口真的拿到焦点那一刻再读（见 [PasteWhenFocused]）。安卓 7～9 也走这条路，不分两套。
 */
object PasteEntry {
    const val ACTION = "com.videodl.app.PASTE"
    const val LABEL = "粘贴并解析"

    fun intent(ctx: Context): Intent = Intent(ctx, MainActivity::class.java).setAction(ACTION)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun clipboardText(ctx: Context): String = runCatching {
        val clip = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        if (clip == null || clip.itemCount == 0) "" else clip.getItemAt(0).coerceToText(ctx)?.toString().orEmpty()
    }.getOrDefault("")          // 有的系统让用户选「禁止读取」，会抛 SecurityException

    /** 安卓 13 起可以直接弹出「要不要加到下拉栏」；更早的（包括鸿蒙 2～4）只能自己去编辑页加 */
    fun canAskTile() = Build.VERSION.SDK_INT >= 33

    fun askTile(ctx: Context, onDone: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 33) return
        runCatching {
            ctx.getSystemService(StatusBarManager::class.java).requestAddTileService(ComponentName(ctx, PasteTileService::class.java), LABEL,
                Icon.createWithResource(ctx, R.drawable.ic_tile_paste), ctx.mainExecutor) { r ->
                when (r) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> onDone("已经加到下拉栏")
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> onDone("下拉栏里已经有了")
                }
            }
        }.onFailure { onDone("没能弹出添加窗口，请到下拉栏的编辑页里手动加") }
    }

    fun canPin(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 26 &&
        runCatching { ctx.getSystemService(ShortcutManager::class.java).isRequestPinShortcutSupported }.getOrDefault(false)

    /** 在桌面放一个单独的图标：点一下就解析刚复制的链接 */
    fun pin(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        return runCatching {
            val info = ShortcutInfo.Builder(ctx, "paste_pinned").setShortLabel(LABEL).setLongLabel(LABEL)
                .setIcon(Icon.createWithResource(ctx, R.drawable.ic_shortcut_paste)).setIntent(intent(ctx)).build()
            ctx.getSystemService(ShortcutManager::class.java).requestPinShortcut(info, null)
        }.getOrDefault(false)
    }
}

/** 下拉栏里的按钮。没有开和关两种状态，点一下就干活 */
class PasteTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = PasteEntry.LABEL
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = "解析刚复制的链接"
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        // 锁着屏时先让用户解锁，不然界面开在锁屏后面，看着像没反应
        if (isLocked) unlockAndRun { open() } else open()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open() {
        val go = PasteEntry.intent(this)
        // 安卓 14 起只认 PendingIntent，传 Intent 会直接崩
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 1, go,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else @Suppress("DEPRECATION") startActivityAndCollapse(go)
    }
}

/**
 * 等窗口拿到焦点再读剪贴板。[focusChanged] 从 Activity 的 onWindowFocusChanged 调。
 * 有的手机刚拿到焦点那一下还读不到（下拉栏还在收起来），空的就隔一会儿再读，一共读 [TRIES] 次。
 */
internal class PasteWhenFocused(private val hasFocus: () -> Boolean, private val read: () -> String,
                                private val later: (Long, () -> Unit) -> Unit, private val done: (String) -> Unit) {
    companion object {
        const val TRIES = 4
        const val GAP_MS = 250L

        fun of(activity: ComponentActivity, done: (String) -> Unit): PasteWhenFocused {
            val main = Handler(Looper.getMainLooper())
            return PasteWhenFocused({ activity.hasWindowFocus() }, { PasteEntry.clipboardText(activity) },
                { ms, run -> main.postDelayed(run, ms) }, done)
        }
    }

    private var waiting = false
    private var round = 0

    /** 点了按钮。软件本来就开着、下拉栏已经收好时，不会再有「拿到焦点」的通知，所以现在就看一眼 */
    fun request() {
        waiting = true
        round++
        if (hasFocus()) attempt(TRIES, round)
    }

    fun focusChanged(focused: Boolean) {
        if (focused && waiting) attempt(TRIES, ++round)
    }

    private fun attempt(left: Int, mine: Int) {
        if (!waiting || mine != round) return           // 又点了一次、又换了一次焦点：旧的那轮作废，不会解析两遍
        if (!hasFocus()) return                         // 又被别的窗口盖住了，等下次拿到焦点
        val text = read()
        if (text.isBlank() && left > 1) { later(GAP_MS) { attempt(left - 1, mine) }; return }
        waiting = false
        done(text)
    }
}

/** 设置 → 后台与网站登录 → 快捷入口 */
@Composable
internal fun PasteEntryRows(vm: MainViewModel) {
    val ctx = LocalContext.current
    var help by remember { mutableStateOf(false) }
    val pin = remember { PasteEntry.canPin(ctx) }
    SettingsRow(LineIcons.Clipboard, "下拉栏按钮「${PasteEntry.LABEL}」", "复制链接以后，从屏幕顶上往下划，点一下就开始解析",
        divider = pin, onClick = { if (PasteEntry.canAskTile()) PasteEntry.askTile(ctx) { vm.toast(it) } else help = true }) {
        Text(if (PasteEntry.canAskTile()) "去添加" else "怎么加", color = P.accent, fontSize = 14.sp)
    }
    if (pin) SettingsRow(LineIcons.Home, "放到桌面", "单独一个图标，点一下就解析刚复制的链接。长按本软件的图标也能找到它", divider = false,
        onClick = { if (!PasteEntry.pin(ctx)) vm.toast("桌面没有答应，请长按本软件的图标，把「${PasteEntry.LABEL}」拖出来") }) {
        Text("添加", color = P.accent, fontSize = 14.sp)
    }
    if (help) VdAlert("把按钮加到下拉栏", tileSteps(Huawei.isHarmony), "知道了", onConfirm = { help = false }, onDismiss = { help = false })
}

internal fun tileSteps(harmony: Boolean): String = if (harmony)
    "1. 从屏幕顶部的右侧往下划，打开控制中心\n2. 点右上角的图标，选「编辑快捷开关」\n3. 找到「${PasteEntry.LABEL}」，按住它拖到上面\n4. 点「完成」\n\n" +
        "鸿蒙 4.3 是点编辑图标，再点它旁边的加号，最后保存。\n\n以后复制了链接，打开控制中心点它就行。找不到的话，用「放到桌面」也一样快。"
else "1. 从屏幕顶部往下划两次，展开全部开关\n2. 点编辑（铅笔图标）\n3. 找到「${PasteEntry.LABEL}」，拖到上面去\n\n以后复制了链接，下拉点它就行。"
