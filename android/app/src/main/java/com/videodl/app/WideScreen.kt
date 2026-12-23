package com.videodl.app

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 平板、展开的折叠屏、横过来的手机：一行字拉满整个屏幕读起来费劲，按钮也离得太远 */
internal object Wide {
    const val FROM_DP = 600
    /** 页面内容最宽多少，居中放 */
    val PAGE: Dp = 720.dp
    /** 弹窗最宽多少 */
    val DIALOG: Dp = 560.dp
    val DRAWER: Dp = 380.dp

    fun isWide(screenWidthDp: Int) = screenWidthDp >= FROM_DP

    @Composable
    @ReadOnlyComposable
    fun now(): Boolean = isWide(LocalConfiguration.current.screenWidthDp)
}

/** 内容放在中间，最宽 [max]；手机竖屏时和原来一样占满 */
internal fun Modifier.centerPage(max: Dp = Wide.PAGE): Modifier =
    wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = max).fillMaxWidth()
