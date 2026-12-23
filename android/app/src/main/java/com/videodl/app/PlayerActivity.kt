package com.videodl.app

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.FileUriExposedException
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** 播放器的设置，和每个视频看到哪了 */
internal object PlayerPrefs {
    private const val KEEP = 200
    private fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)

    // 设置页上的开关：界面要跟着变，读一次以后记在内存里
    private var builtinState by mutableStateOf<Boolean?>(null)
    fun builtin(ctx: Context): Boolean = builtinState ?: prefs(ctx).getBoolean("builtin", true).also { builtinState = it }
    fun setBuiltin(ctx: Context, on: Boolean) {
        builtinState = on
        prefs(ctx).edit().putBoolean("builtin", on).apply()
    }

    fun speed(ctx: Context): Float = PlayerLogic.nearestSpeed(prefs(ctx).getFloat("speed", 1f))
    fun saveSpeed(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("speed", v).apply()

    fun position(ctx: Context, uri: String): Long =
        prefs(ctx).getString("at:$uri", null)?.substringBefore('|')?.toLongOrNull() ?: 0L

    fun savePosition(ctx: Context, uri: String, at: Long) {
        val p = prefs(ctx)
        val e = p.edit()
        if (at <= 0) e.remove("at:$uri") else e.putString("at:$uri", "$at|${System.currentTimeMillis()}")
        stale(p.all.filterKeys { it.startsWith("at:") }.mapValues { it.value.toString() }, KEEP).forEach { e.remove(it) }
        e.apply()
    }

    /** 只留最近看的 [keep] 个，不让这份记录一直变大 */
    internal fun stale(all: Map<String, String>, keep: Int): List<String> =
        if (all.size <= keep) emptyList()
        else all.entries.sortedByDescending { it.value.substringAfter('|', "0").toLongOrNull() ?: 0L }.drop(keep).map { it.key }
}

/**
 * 内置播放器：下完直接看，倍速、接着上次看、按住快放、同名字幕自动带上。
 *
 * 用的是 Media3 的 ExoPlayer，弹幕版的转码库本来就带着它，安装包不会因此变大。
 * 转屏、折叠屏开合时不重建界面（清单里的 configChanges），画面不断。切到后台就停下并记住位置：没有后台播放。
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {
    companion object {
        private const val TITLE = "title"

        fun intent(ctx: Context, uri: Uri, mime: String, title: String): Intent =
            Intent(ctx, PlayerActivity::class.java).setDataAndType(uri, mime).putExtra(TITLE, title)

        /** 是视频、而且设置里没关掉内置播放器：在软件里放，返回 true。别的返回 false，照旧交给系统 */
        fun open(ctx: Context, uri: Uri, mime: String, title: String = ""): Boolean {
            if (!PlayerLogic.handles(mime) || !PlayerPrefs.builtin(ctx)) return false
            return runCatching { ctx.startActivity(intent(ctx, uri, mime, title)) }.isSuccess
        }
    }

    private val state = PlayerState()
    private var player: ExoPlayer? = null
    private var ticker: Job? = null
    private var uri: Uri = Uri.EMPTY
    private var mime = "video/*"
    private var chosenTurn: PlayerLogic.Turn? = null
    private var videoW = 0
    private var videoH = 0
    private var textTracks: List<Tracks.Group> = emptyList()
    private var subtitleFiles: List<MediaItem.SubtitleConfiguration>? = null
    /** 切走时停在哪；-1 = 还没放过，用存下来的位置 */
    private var stoppedAt = -1L
    private var playWhenBack = true
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private var volumeLevel = -1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.data
        if (data == null) { finish(); return }
        uri = data
        mime = intent.type ?: "video/*"
        state.title = intent.getStringExtra(TITLE).orEmpty()
        state.speed = PlayerPrefs.speed(this)
        savedInstanceState?.let {                 // 切到后台时进程被系统收走过：回到原来的地方，先别自己响起来
            stoppedAt = it.getLong("at", -1L)
            playWhenBack = false
            chosenTurn = it.getString("turn")?.let { t -> runCatching { PlayerLogic.Turn.valueOf(t) }.getOrNull() }
        }
        val dark = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = dark, navigationBarStyle = dark)
        // 刘海、挖孔两边也用上，不然横屏时一边会多一条黑边
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        setContent {
            VdTheme("dark") {
                LaunchedEffect(state.controls, state.locked) { showBars() }
                PlayerScreen(state, actions) { modifier ->
                    AndroidView(factory = { SurfaceView(it).also { v -> surface = v; player?.setVideoSurfaceView(v) } }, modifier = modifier)
                }
            }
        }
    }

    private var surface: SurfaceView? = null

    // 分屏、智慧多窗里另一个应用在前面时，这里只是 onPause，画面还看得见，接着放；真的看不见了（onStop）才停
    override fun onStart() {
        super.onStart()
        if (uri != Uri.EMPTY && player == null) lifecycleScope.launch { start() }
    }

    override fun onStop() {
        super.onStop()
        release()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("at", player?.currentPosition ?: stoppedAt)
        chosenTurn?.let { outState.putString("turn", it.name) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyTurn()               // 折叠屏展开、合上：要不要横过来得重新算
        showBars()
    }

    private suspend fun start() {
        val (name, subs) = withContext(Dispatchers.IO) {
            val n = displayName()
            n to (subtitleFiles ?: findSubtitles(n))
        }
        subtitleFiles = subs
        if (state.title.isEmpty()) state.title = name.substringBeforeLast('.', name)
        if (player != null || isFinishing || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        // 有的手机第一个解码器起不来（正被别的应用占着、参数不认），让它换下一个再试
        val p = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setEnableDecoderFallback(true))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)          // 耳机拔掉、蓝牙断开：自动暂停，不外放
            .build()
        player = p
        p.addListener(listener)
        surface?.let { p.setVideoSurfaceView(it) }
        p.setMediaItem(MediaItem.Builder().setUri(uri).setSubtitleConfigurations(subs).build())
        p.setPlaybackSpeed(state.speed)
        val first = stoppedAt < 0
        val at = if (first) PlayerLogic.resumeAt(PlayerPrefs.position(this, uri.toString()), 0) else stoppedAt
        if (at > 0) p.seekTo(at)
        p.playWhenReady = playWhenBack
        p.prepare()
        if (first) state.note = listOfNotNull(if (at > 0) "接着上次的 ${PlayerLogic.clock(at)} 播放" else null,
            if (state.speed != 1f) "${PlayerLogic.speedText(state.speed)} 倍速" else null).joinToString("，")
        checkedResume = !first || at <= 0
        ticker = lifecycleScope.launch {
            var n = 0
            while (isActive) {
                state.position = p.currentPosition
                state.duration = p.duration.coerceAtLeast(0)
                if (++n % 20 == 0 && p.isPlaying) savePosition(p)          // 每 5 秒存一次：没电关机、被系统收走也能接着看
                delay(250)
            }
        }
    }

    /** 打开时还不知道视频多长；知道以后再看一眼存的位置是不是快到头了，是就从头放 */
    private var checkedResume = false

    private fun savePosition(p: Player) = PlayerPrefs.savePosition(this, uri.toString(), PlayerLogic.resumeAt(p.currentPosition, p.duration.coerceAtLeast(0)))

    private fun release() {
        ticker?.cancel()
        ticker = null
        val p = player ?: return
        player = null
        if (p.playbackState != Player.STATE_ENDED) { savePosition(p); stoppedAt = p.currentPosition }
        else { PlayerPrefs.savePosition(this, uri.toString(), 0); stoppedAt = 0 }
        playWhenBack = false              // 回来时停在原处，不突然出声
        state.playing = false
        window.decorView.keepScreenOn = false
        state.holding = 0f
        state.controls = true
        p.removeListener(listener)
        p.release()
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            state.playing = isPlaying
            window.decorView.keepScreenOn = isPlaying          // 放着的时候不熄屏，暂停了照常熄
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = player ?: return
            state.buffering = playbackState == Player.STATE_BUFFERING
            state.ended = playbackState == Player.STATE_ENDED
            if (playbackState == Player.STATE_READY && !checkedResume) {
                checkedResume = true
                if (PlayerLogic.resumeAt(p.currentPosition, p.duration.coerceAtLeast(0)) == 0L) { p.seekTo(0); state.note = "" }
            }
            if (state.ended) {
                PlayerPrefs.savePosition(this@PlayerActivity, uri.toString(), 0)
                state.controls = true
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            state.aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            videoW = (videoSize.width * videoSize.pixelWidthHeightRatio).roundToInt()
            videoH = videoSize.height
            applyTurn()
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (tracks.isEmpty) return
            val hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
            state.audioOnly = !hasVideo
            // 解不了画面时播放器不报错，只出声音、一片黑：要自己看
            if (hasVideo && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) {
                val f = tracks.groups.first { it.type == C.TRACK_TYPE_VIDEO }.getTrackFormat(0)
                fail("这台手机放不了这个视频的画面（${codecName(f.sampleMimeType)}${if (f.height > 0) " ${f.width}×${f.height}" else ""}）。\n" +
                    "可以用自带解码的播放器打开，或者重新下载时在 设置 → 下载 →「编码偏好」选「兼容」。")
            }
            textTracks = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
            state.subtitles = textTracks.map { it.getTrackFormat(0).let { f -> f.label ?: PlayerLogic.languageName(f.language) } }
            state.subtitle = textTracks.indexOfFirst { it.isSelected }
        }

        override fun onCues(cueGroup: CueGroup) {
            state.cue = cueGroup.cues.mapNotNull { it.text?.toString()?.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        }

        override fun onPlayerError(error: PlaybackException) = fail(when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, PlaybackException.ERROR_CODE_IO_NO_PERMISSION, PlaybackException.ERROR_CODE_IO_UNSPECIFIED ->
                "打不开这个文件，可能已经被移动或删除了。"
            in 3000..3999 -> "内置播放器不认识这个文件的格式。"
            in 4000..4999 -> "这台手机放不了这个视频的编码。"
            else -> "播放出错了（${error.errorCodeName}）。"
        })
    }

    private fun fail(text: String) {
        state.problem = text
        state.controls = true
        state.locked = false
        player?.pause()
    }

    private fun codecName(mime: String?): String = when (mime) {
        MimeTypes.VIDEO_H265 -> "H.265"
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_DOLBY_VISION -> "杜比视界"
        else -> mime?.substringAfter('/') ?: "未知编码"
    }

    // ------------------------------------------------------------ 屏幕方向、状态栏

    private fun applyTurn() {
        val want = when (PlayerLogic.turn(videoW, videoH, resources.configuration.smallestScreenWidthDp, chosenTurn)) {
            // sensor：手机倒过来拿，画面跟着翻过来
            PlayerLogic.Turn.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            PlayerLogic.Turn.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            PlayerLogic.Turn.FREE -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (requestedOrientation != want) runCatching { requestedOrientation = want }
    }

    private val landscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** 横屏一直全屏；竖屏时状态栏跟着控制条一起出来 */
    private fun showBars() {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (state.controls && !state.locked && !landscape) c.show(WindowInsetsCompat.Type.systemBars())
        else c.hide(WindowInsetsCompat.Type.systemBars())
    }

    // ------------------------------------------------------------ 界面上的操作

    private val actions = object : PlayerActions {
        override fun toggle() {
            val p = player ?: return
            when {
                p.playbackState == Player.STATE_ENDED -> { p.seekTo(0); p.play() }
                p.playWhenReady -> p.pause()
                else -> p.play()
            }
        }

        override fun seekTo(ms: Long, exact: Boolean) {
            val p = player ?: return
            p.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
            p.seekTo(ms)
            state.position = ms
        }

        override fun setSpeed(v: Float) {
            state.speed = v
            player?.setPlaybackSpeed(v)
            PlayerPrefs.saveSpeed(this@PlayerActivity, v)
        }

        override fun hold(on: Boolean) {
            state.holding = if (on) PlayerLogic.holdSpeed(state.speed) else 0f
            player?.setPlaybackSpeed(if (on) state.holding else state.speed)
        }

        override fun rotate() {
            chosenTurn = if (landscape) PlayerLogic.Turn.PORTRAIT else PlayerLogic.Turn.LANDSCAPE
            applyTurn()
        }

        override fun chooseSubtitle(index: Int) {
            val p = player ?: return
            val b = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, index < 0)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            textTracks.getOrNull(index)?.let { b.setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, 0)) }
            p.trackSelectionParameters = b.build()
            state.subtitle = if (index in textTracks.indices) index else -1
            if (index < 0) state.cue = ""
        }

        // 只改这个窗口的亮度，退出播放器就恢复系统的
        override fun brightness(): Float = window.attributes.screenBrightness.takeIf { it >= 0f }
            ?: runCatching { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f }
                .getOrDefault(0.5f).coerceIn(0f, 1f)

        override fun setBrightness(v: Float) {
            window.attributes = window.attributes.apply { screenBrightness = v.coerceIn(0.01f, 1f) }          // 0 在有的手机上是直接黑屏
        }

        // 系统音量一格一格的：手指划到两格中间时记着小数，慢慢划也动得了
        override fun volume(): Float {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            return if (volumeLevel >= 0f && (volumeLevel * max).roundToInt() == now) volumeLevel else now.toFloat() / max
        }

        override fun setVolume(v: Float) {
            volumeLevel = v
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            // 免打扰时系统可能不让改音量，会抛 SecurityException
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, (v * max).roundToInt(), 0) }
        }

        override fun openElsewhere() {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(Intent.createChooser(view, "用哪个应用打开"))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this@PlayerActivity, "没有能打开这个文件的应用", Toast.LENGTH_SHORT).show()
            } catch (_: SecurityException) {
                Toast.makeText(this@PlayerActivity, "没有权限把这个文件交给别的应用", Toast.LENGTH_SHORT).show()
            } catch (_: FileUriExposedException) {
                // 安卓 7～9 媒体库没登记上时是 file:// 地址（见 Storage.register），不能交给别的应用，不然直接崩
                Toast.makeText(this@PlayerActivity, "这个文件只能在本软件里播放", Toast.LENGTH_SHORT).show()
            }
        }

        override fun back() = finish()
    }

    /** 平板接键盘、蓝牙遥控、电脑投屏时用键盘控制。音量键不管，还是系统的 */
    @SuppressLint("RestrictedApi")    // 重写的是 Activity 的公开方法，androidx 在自己那层标了限制，代码检查误报
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && state.problem.isEmpty()) when (event.keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> { if (event.repeatCount == 0) actions.toggle(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player?.play(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player?.pause(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val to = state.position + if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -PlayerLogic.STEP_MS else PlayerLogic.STEP_MS
                actions.seekTo(to.coerceAtLeast(0).let { if (state.duration > 0) it.coerceAtMost(state.duration) else it })
                state.controls = true
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------ 文件名、同名字幕

    private fun displayName(): String {
        if (uri.scheme == "file") return uri.lastPathSegment.orEmpty()
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull().orEmpty()
    }

    /** 下载视频时一起下的字幕在「字幕」文件夹里，和视频同名（见 DownloadRepo）。找不到就没有，不影响播放 */
    private fun findSubtitles(video: String): List<MediaItem.SubtitleConfiguration> {
        if (video.isEmpty()) return emptyList()
        val files = runCatching { subtitleDir() }.getOrDefault(emptyMap())
        return PlayerLogic.subtitlesOf(video, files.keys.toList()).mapIndexed { i, (name, lang) ->
            MediaItem.SubtitleConfiguration.Builder(files.getValue(name))
                .setMimeType(if (name.endsWith(".vtt", true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                .setLanguage(lang.ifEmpty { null })
                .setLabel(PlayerLogic.languageName(lang))
                .setSelectionFlags(if (i == 0) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
    }

    /** 「字幕」文件夹里的文件名 → 地址。自己选的文件夹、安卓 10 起的媒体库、更早的直接读文件夹，三种存法各有各的读法 */
    private fun subtitleDir(): Map<String, Uri> {
        val out = HashMap<String, Uri>()
        val tree = Storage.tree(this)
        if (tree != null && uri.authority == tree.authority) {
            fun list(id: String, each: (id: String, name: String) -> Unit) {
                contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id),
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                    ?.use { while (it.moveToNext()) each(it.getString(0), it.getString(1) ?: "") }
            }
            var dir = ""
            list(DocumentsContract.getTreeDocumentId(tree)) { id, name -> if (name == Storage.SUBS_FOLDER) dir = id }
            if (dir.isNotEmpty()) list(dir) { id, name -> out[name] = DocumentsContract.buildDocumentUriUsingTree(tree, id) }
            return out
        }
        if (Build.VERSION.SDK_INT >= 29) {
            contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("%/${Storage.FOLDER}/${Storage.SUBS_FOLDER}/%"), null)?.use {
                while (it.moveToNext()) out[it.getString(1) ?: continue] = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it.getLong(0))
            }
        } else {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "${Storage.FOLDER}/${Storage.SUBS_FOLDER}")
                .listFiles()?.forEach { out[it.name] = Uri.fromFile(it) }
        }
        return out
    }
}
