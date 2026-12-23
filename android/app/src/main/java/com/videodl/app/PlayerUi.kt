package com.videodl.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs

/** 播放器界面要显示的东西。真正的播放在 PlayerActivity，这里和安卓的播放器没有关系，界面可以单独画出来检查 */
internal class PlayerState {
    var title by mutableStateOf("")
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(true)
    var ended by mutableStateOf(false)
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var speed by mutableFloatStateOf(1f)
    /** 正按着屏幕快放：显示的是临时的倍速 */
    var holding by mutableFloatStateOf(0f)
    /** 画面的宽高比（已经算上旋转和像素比例）；0 = 还不知道 */
    var aspect by mutableFloatStateOf(0f)
    /** 没有画面，只有声音 */
    var audioOnly by mutableStateOf(false)
    /** 画面铺满屏幕，多出来的裁掉 */
    var fill by mutableStateOf(false)
    /** 放不了的原因；空 = 正常 */
    var problem by mutableStateOf("")
    /** 能选的字幕；[subtitle] 是正在显示的第几个，-1 = 关 */
    var subtitles by mutableStateOf(listOf<String>())
    var subtitle by mutableIntStateOf(-1)
    var cue by mutableStateOf("")
    /** 控制条要不要显示。横屏时系统的状态栏、导航栏一直藏着，竖屏时跟着它一起出来 */
    var controls by mutableStateOf(true)
    var locked by mutableStateOf(false)
    /** 打开时说一句「接着上次」之类的，几秒后自己消失 */
    var note by mutableStateOf("")
}

/** 界面能让播放器做的事 */
internal interface PlayerActions {
    fun toggle()
    /** [exact] = false：拖进度条时先落在最近的关键帧上，老手机也跟得上手指 */
    fun seekTo(ms: Long, exact: Boolean = true)
    fun setSpeed(v: Float)
    fun hold(on: Boolean)
    fun rotate()
    fun chooseSubtitle(index: Int)
    /** 亮度、音量：0 到 1 */
    fun brightness(): Float
    fun setBrightness(v: Float)
    fun volume(): Float
    fun setVolume(v: Float)
    fun openElsewhere()
    fun back()
}

private val Shade = Color(0xB3000000)
private val Bubble = Color(0x99000000)
private enum class Panel { NONE, SPEED, SUBTITLE }
private enum class Drag { NONE, SEEK, BRIGHT, VOLUME }

@Composable
internal fun PlayerScreen(s: PlayerState, a: PlayerActions, video: @Composable (Modifier) -> Unit) {
    var panel by remember { mutableStateOf(Panel.NONE) }
    var hint by remember { mutableStateOf("") }             // 划动时屏幕中间的提示
    var sliding by remember { mutableStateOf(false) }       // 手指在进度条上
    var touched by remember { mutableIntStateOf(0) }        // 每动一下加一，控制条重新开始倒数
    val poke: () -> Unit = { touched++ }

    LaunchedEffect(s.controls, s.playing, touched, panel, sliding) {
        if (s.controls && s.playing && panel == Panel.NONE && !sliding) { delay(3500); s.controls = false }
    }
    LaunchedEffect(s.controls) { if (!s.controls) panel = Panel.NONE }
    LaunchedEffect(s.note) { if (s.note.isNotEmpty()) { delay(3500); s.note = "" } }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val wide = maxWidth > maxHeight
        val picture = if (s.aspect <= 0f || s.audioOnly) Modifier.fillMaxSize() else {
            val box = maxWidth / maxHeight
            // 铺满：窄的那一边对齐屏幕，另一边超出去；完整：反过来，留黑边
            if ((s.aspect > box) != s.fill) Modifier.requiredSize(maxWidth, maxWidth / s.aspect)
            else Modifier.requiredSize(maxHeight * s.aspect, maxHeight)
        }
        video(picture.align(Alignment.Center))

        if (s.audioOnly && s.problem.isEmpty()) Column(Modifier.align(Alignment.Center).padding(32.dp).padding(bottom = 210.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            LIcon(LineIcons.Music, Color.White.copy(alpha = 0.7f), 56.dp)
            Spacer(Modifier.height(14.dp))
            Text("这个文件只有声音", color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp)
        }

        Gestures(s, a, onHint = { hint = it }, onTap = {
            if (panel != Panel.NONE) panel = Panel.NONE else s.controls = !s.controls
            poke()
        })

        AnimatedVisibility(s.controls && !s.locked, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(110.dp).background(Brush.verticalGradient(listOf(Shade, Color.Transparent))))
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(if (wide) 140.dp else 190.dp)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Shade))))
                TopRow(s, a, wide, Modifier.align(Alignment.TopCenter), poke)
                if (s.problem.isEmpty()) BottomBar(s, a, wide, panel, Modifier.align(Alignment.BottomCenter),
                    onPanel = { panel = if (panel == it) Panel.NONE else it; poke() }, onSliding = { sliding = it }, poke = poke)
            }
        }

        // 字幕：控制条出来时往上让，也不被它的阴影盖暗
        if (s.cue.isNotEmpty() && s.problem.isEmpty()) Text(s.cue, color = Color.White, fontSize = if (wide) 20.sp else 17.sp,
            lineHeight = if (wide) 27.sp else 23.sp, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium,
            style = TextStyle(shadow = Shadow(Color.Black, Offset(0f, 1f), 6f)),
            modifier = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).widthIn(max = 760.dp)
                .padding(start = 24.dp, end = 24.dp, bottom = (if (s.controls && !s.locked) (if (wide) 96.dp else 128.dp) else 22.dp) + if (panel != Panel.NONE) 40.dp else 0.dp))

        // 锁：防误触。锁上以后点一下屏幕只出来这把锁
        AnimatedVisibility(s.controls && s.problem.isEmpty(), enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.CenterStart).windowInsetsPadding(WindowInsets.safeDrawing).padding(start = 14.dp)) {
            PlayerButton(LineIcons.Lock, if (s.locked) "解锁" else "锁住屏幕", back = Bubble, tint = if (s.locked) P.brand else Color.White) {
                s.locked = !s.locked
                panel = Panel.NONE
                poke()
            }
        }

        Box(Modifier.align(Alignment.Center)) {
            when {
                s.problem.isNotEmpty() -> ProblemBox(s.problem, a)
                hint.isNotEmpty() -> HintBox(hint)
                s.holding > 0f -> HintBox("${PlayerLogic.speedText(s.holding)} 快放中，松手恢复")
                s.buffering && !s.ended -> CircularProgressIndicator(Modifier.size(44.dp), color = Color.White, strokeWidth = 3.dp)
                s.controls && !s.locked -> PlayerButton(if (s.ended) LineIcons.Refresh else if (s.playing) LineIcons.Pause else LineIcons.Play,
                    if (s.ended) "从头再放" else if (s.playing) "暂停" else "播放", size = 68.dp, iconSize = 34.dp, back = Bubble) { a.toggle(); poke() }
            }
        }
        AnimatedVisibility(s.note.isNotEmpty() && s.problem.isEmpty(), enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 64.dp)) {
            var last by remember { mutableStateOf("") }
            if (s.note.isNotEmpty()) last = s.note
            HintBox(last)
        }
    }
}

/** 整个画面都是触摸区：点一下出控制条，双击暂停 / 跳 10 秒，按住快放，横划调进度，左边上下划调亮度，右边调音量 */
@Composable
private fun Gestures(s: PlayerState, a: PlayerActions, onHint: (String) -> Unit, onTap: () -> Unit) {
    val tap by rememberUpdatedState(onTap)
    val tell by rememberUpdatedState(onHint)
    var flash by remember { mutableIntStateOf(0) }
    // 手指最先按在哪。拖动那边报的起点是已经划出去一截以后的，从屏幕边上开始的划动会漏判
    val down = remember { floatArrayOf(0f, 0f) }
    LaunchedEffect(flash) { if (flash > 0) { delay(700); tell("") } }
    // 两段手势的先后：里面（后写）的先拿到触摸。按住快放以后手指再动，不会变成拖进度
    Box(Modifier.fillMaxSize().testTag("player-touch")
        .pointerInput(s, a) {
            var kind = Drag.NONE
            var from = 0L
            var level = 0f
            var target = 0L
            var dx = 0f
            var dy = 0f
            detectDragGestures(
                onDragStart = {
                    dx = 0f; dy = 0f
                    kind = Drag.NONE
                },
                onDragEnd = {
                    if (kind == Drag.SEEK) a.seekTo(target)
                    if (kind != Drag.NONE) tell("")
                    kind = Drag.NONE
                },
                onDragCancel = { if (kind != Drag.NONE) tell(""); kind = Drag.NONE },
            ) { change, amount ->
                dx += amount.x; dy += amount.y
                if (s.locked || s.problem.isNotEmpty() || s.holding > 0f || PlayerLogic.fromEdge(down[0], down[1], size.width.toFloat(),
                        size.height.toFloat(), 24.dp.toPx(), 40.dp.toPx())) return@detectDragGestures
                change.consume()
                if (kind == Drag.NONE) {            // 第一下往哪划，就一直是哪种，中途不变
                    if (abs(dx) >= abs(dy)) {
                        if (s.duration <= 0) return@detectDragGestures
                        kind = Drag.SEEK
                        from = s.position
                    } else {
                        kind = if (down[0] < size.width / 2) Drag.BRIGHT else Drag.VOLUME
                        level = if (kind == Drag.BRIGHT) a.brightness() else a.volume()
                    }
                }
                when (kind) {
                    Drag.SEEK -> {
                        target = PlayerLogic.dragTo(from, dx / size.width, s.duration)
                        val moved = target - from
                        tell("${PlayerLogic.clock(target)} / ${PlayerLogic.clock(s.duration)}\n${if (moved < 0) "后退" else "前进"} ${PlayerLogic.clock(abs(moved))}")
                    }
                    Drag.BRIGHT, Drag.VOLUME -> {
                        val v = PlayerLogic.level(level, -dy / size.height)
                        if (kind == Drag.BRIGHT) a.setBrightness(v) else a.setVolume(v)
                        tell("${if (kind == Drag.BRIGHT) "亮度" else "音量"} ${(v * 100).toInt()}%")
                    }
                    Drag.NONE -> {}
                }
            }
        }
        .pointerInput(s, a) {
            detectTapGestures(
                onTap = { tap() },
                onDoubleTap = { p ->
                    if (s.locked || s.problem.isNotEmpty()) tap() else when (PlayerLogic.zone(p.x, size.width.toFloat())) {
                        PlayerLogic.Zone.MIDDLE -> a.toggle()
                        PlayerLogic.Zone.LEFT -> { a.seekTo((s.position - PlayerLogic.STEP_MS).coerceAtLeast(0)); tell("后退 10 秒"); flash++ }
                        PlayerLogic.Zone.RIGHT -> {
                            a.seekTo((s.position + PlayerLogic.STEP_MS).let { if (s.duration > 0) it.coerceAtMost(s.duration) else it })
                            tell("前进 10 秒"); flash++
                        }
                    }
                },
                onLongPress = { if (!s.locked && s.problem.isEmpty() && s.playing) a.hold(true) },
                onPress = { p ->
                    down[0] = p.x; down[1] = p.y
                    try { tryAwaitRelease() } finally { if (s.holding > 0f) a.hold(false) }
                },
            )
        })
}

@Composable
private fun TopRow(s: PlayerState, a: PlayerActions, wide: Boolean, modifier: Modifier, poke: () -> Unit) {
    Row(modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        PlayerButton(LineIcons.ArrowLeft, "返回") { a.back() }
        Text(s.title, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp))
        if (s.problem.isEmpty() && !s.audioOnly) TextChip(if (s.fill) "完整画面" else "铺满") { s.fill = !s.fill; poke() }
        PlayerButton(LineIcons.External, "用其他应用打开") { a.openElsewhere() }
        if (!wide && s.problem.isEmpty()) PlayerButton(LineIcons.Rotate, "旋转屏幕") { a.rotate(); poke() }
    }
}

@Composable
private fun BottomBar(s: PlayerState, a: PlayerActions, wide: Boolean, panel: Panel, modifier: Modifier, onPanel: (Panel) -> Unit,
                      onSliding: (Boolean) -> Unit, poke: () -> Unit) {
    // 平板上整条拉满太长，手够不着两头：最宽 960
    Column(modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
        .widthIn(max = 960.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        when (panel) {
            Panel.SPEED -> ChipRow(PlayerLogic.SPEEDS.map { PlayerLogic.speedText(it) }, PlayerLogic.SPEEDS.indexOf(s.speed)) {
                a.setSpeed(PlayerLogic.SPEEDS[it]); onPanel(Panel.SPEED)
            }
            Panel.SUBTITLE -> ChipRow(listOf("关字幕") + s.subtitles, s.subtitle + 1) { a.chooseSubtitle(it - 1); onPanel(Panel.SUBTITLE) }
            Panel.NONE -> {}
        }
        if (wide) Row(verticalAlignment = Alignment.CenterVertically) {
            Clock(s.position)
            SeekBar(s, a, Modifier.weight(1f).padding(horizontal = 10.dp), onSliding)
            Clock(s.duration)
            Spacer(Modifier.width(10.dp))
            Tools(s, a, onPanel, poke, rotate = true)
        } else {
            SeekBar(s, a, Modifier.fillMaxWidth(), onSliding)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${PlayerLogic.clock(s.position)} / ${PlayerLogic.clock(s.duration)}", color = Color.White, fontSize = 13.sp,
                    maxLines = 1, softWrap = false)
                Spacer(Modifier.weight(1f))
                Tools(s, a, onPanel, poke, rotate = false)
            }
        }
    }
}

@Composable
private fun Clock(ms: Long) = Text(PlayerLogic.clock(ms), color = Color.White, fontSize = 13.sp, maxLines = 1, softWrap = false)

@Composable
private fun Tools(s: PlayerState, a: PlayerActions, onPanel: (Panel) -> Unit, poke: () -> Unit, rotate: Boolean) {
    if (s.subtitles.isNotEmpty()) TextChip("字幕", s.subtitle >= 0) { onPanel(Panel.SUBTITLE) }
    TextChip(if (s.speed == 1f) "倍速" else PlayerLogic.speedText(s.speed), s.speed != 1f) { onPanel(Panel.SPEED) }
    if (rotate) PlayerButton(LineIcons.Rotate, "旋转屏幕") { a.rotate(); poke() }
}

@Composable
private fun SeekBar(s: PlayerState, a: PlayerActions, modifier: Modifier, onSliding: (Boolean) -> Unit) {
    var at by remember { mutableFloatStateOf(-1f) }         // 手指拖到哪；-1 = 没在拖，跟着播放走
    val total = s.duration.coerceAtLeast(1)
    Slider(value = if (at >= 0f) at else (s.position.toFloat() / total).coerceIn(0f, 1f), enabled = s.duration > 0,
        onValueChange = { at = it; onSliding(true); a.seekTo((it * total).toLong(), exact = false) },
        onValueChangeFinished = { if (at >= 0f) a.seekTo((at * total).toLong()); at = -1f; onSliding(false) },
        colors = SliderDefaults.colors(thumbColor = P.brand, activeTrackColor = P.brand, inactiveTrackColor = Color.White.copy(alpha = 0.32f),
            disabledThumbColor = Color.White.copy(alpha = 0.5f), disabledActiveTrackColor = Color.White.copy(alpha = 0.3f),
            disabledInactiveTrackColor = Color.White.copy(alpha = 0.2f)),
        modifier = modifier.height(36.dp).semantics { contentDescription = "播放进度" })
}

/** 倍速、字幕的选项：手机窄，放不下的横着划 */
@Composable
private fun ChipRow(options: List<String>, selected: Int, onPick: (Int) -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(Unit) {                  // 选着 2 倍以上的，打开时别藏在右边看不见
        withFrameNanos { }
        if (selected > 0 && options.size > 1) scroll.scrollTo(scroll.maxValue * selected / (options.size - 1))
    }
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp).horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEachIndexed { i, t ->
            Box(Modifier.clip(CircleShape).background(if (i == selected) P.brand else Bubble).clickable { onPick(i) }
                .heightIn(min = 40.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                Text(t, color = Color.White, fontSize = 14.sp, maxLines = 1, softWrap = false,
                    fontWeight = if (i == selected) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun TextChip(text: String, on: Boolean = false, onClick: () -> Unit) {
    Box(Modifier.clip(CircleShape).clickable(onClick = onClick).heightIn(min = 44.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(text, color = if (on) P.brand else Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun PlayerButton(icon: ImageVector, name: String, size: Dp = 46.dp, iconSize: Dp = 23.dp, back: Color = Color.Transparent,
                         tint: Color = Color.White, onClick: () -> Unit) {
    Box(Modifier.size(size).clip(CircleShape).background(back).clickable(onClick = onClick).semantics { contentDescription = name },
        contentAlignment = Alignment.Center) { LIcon(icon, tint, iconSize) }
}

@Composable
private fun HintBox(text: String) {
    Text(text, color = Color.White, fontSize = 16.sp, lineHeight = 23.sp, textAlign = TextAlign.Center,
        modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(Bubble).padding(horizontal = 18.dp, vertical = 11.dp))
}

@Composable
private fun ProblemBox(text: String, a: PlayerActions) {
    Column(Modifier.padding(horizontal = 28.dp).widthIn(max = 420.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xF01F1F1F)).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, color = Color.White, fontSize = 15.sp, lineHeight = 22.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Box(Modifier.clip(CircleShape).background(P.brand).clickable { a.openElsewhere() }.padding(horizontal = 20.dp, vertical = 11.dp)) {
            Text("用其他应用打开", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
