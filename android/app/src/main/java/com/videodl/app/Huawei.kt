package com.videodl.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.delay

/**
 * 华为手机和鸿蒙 2～4（能装安卓安装包的鸿蒙）要多做的事。
 *
 * 对应用来说鸿蒙 2 就是安卓 10，鸿蒙 3、4 就是安卓 12，存储、通知、剪贴板的规矩都按安卓的版本号走，**不要按鸿蒙的版本号写判断**：
 * 同一个鸿蒙版本在不同机型上底子可能不一样。这里只管安卓里没有、华为自己加的东西：「应用启动管理」会在锁屏后把后台的下载关掉，
 * 安卓那个「不受电池优化限制」管不到它。
 */
internal object Huawei {
    val isHuawei: Boolean by lazy { maker(Build.MANUFACTURER, Build.BRAND) }

    /** 是不是鸿蒙。系统自己给的说法，读不到就当不是（EMUI、别的牌子都没有这个类） */
    val isHarmony: Boolean by lazy {
        runCatching { Class.forName("com.huawei.system.BuildEx").getMethod("getOsBrand").invoke(null) as? String }
            .getOrNull().equals("harmony", ignoreCase = true)
    }

    internal fun maker(vararg names: String?): Boolean = names.any { it.equals("HUAWEI", true) }

    // 「应用启动管理」在手机管家里，各版本的页面名字不一样，从新到旧挨个试。没有公开的接口，都打不开就去本软件的系统设置页
    private val PAGES = listOf(
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
    )

    /** 打开「应用启动管理」。打不开那一页时打开本软件的系统设置页，返回 false */
    fun openLaunchManager(ctx: Context): Boolean {
        for ((pkg, cls) in PAGES) {
            // 页面不在（ActivityNotFoundException）、不让别的应用打开（SecurityException）都换下一个
            if (runCatching { ctx.startActivity(Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return true
        }
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return false
    }

    /** 步骤照华为官网「应用无法后台运行怎么办」（鸿蒙 4 及以下）写 */
    const val STEPS = "华为手机锁屏一会儿以后，会自己关掉后台的应用，下载就停了。照着设一次就好：\n\n" +
        "1. 点下面的「去设置」，找到「链接解析下载器」，关掉右边的开关（自动管理），弹出来的三项全部打开\n" +
        "2. 打开本软件，进入多任务界面，把它的卡片往下拉一下，出现小锁就是锁住了\n" +
        "3. 设置 → 电池 → 更多电池设置，打开「休眠时始终保持网络连接」\n\n" +
        "省电模式开着时后台还是会受限制，下大文件时先关掉。"
}

/**
 * 通知被关掉了才出现的一行。安卓 13 起软件自己会弹窗申请，更早的（包括鸿蒙 2～4）没有这个弹窗，
 * 第一次通知时手一滑点了「不允许」，以后下载进度、下完的提醒就都看不到，也没有地方说。
 */
@Composable
internal fun NotificationRow(vm: MainViewModel) {
    val ctx = LocalContext.current
    fun allowed() = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    var on by remember { mutableStateOf(allowed()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); on = allowed() } }          // 从系统设置回来马上就变
    if (on) return
    SettingsRow(LineIcons.Bell, "通知被关掉了", "下载照常进行，但是看不到进度，下完了也不提醒", subtitleColor = P.warn, onClick = {
        runCatching {
            ctx.startActivity(if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
        }.onFailure { vm.toast("请在系统设置的「通知」里允许本软件") }
    }) { Text("去打开", color = P.accent, fontSize = 14.sp) }
}

/** 设置 → 后台与网站登录：只在华为手机上出现 */
@Composable
internal fun HuaweiRows(vm: MainViewModel) {
    if (!Huawei.isHuawei) return
    var help by remember { mutableStateOf(false) }
    SettingsRow(LineIcons.Lock, "华为手机：锁屏后不被关掉", "上面那一项开了还是会停的话，再把「应用启动管理」设一下", onClick = { help = true }) {
        Text("怎么设", color = P.accent, fontSize = 14.sp)
    }
    if (help) HuaweiDialog(vm) { help = false }
}

@Composable
internal fun HuaweiDialog(vm: MainViewModel, onClose: () -> Unit) {
    val ctx = LocalContext.current
    VdAlert("让华为手机锁屏后接着下载", Huawei.STEPS, "去设置", dismiss = "关闭", onDismiss = onClose, onConfirm = {
        onClose()
        if (!Huawei.openLaunchManager(ctx)) vm.toast("没能直接打开，请在系统设置里搜「应用启动管理」")
    })
}
