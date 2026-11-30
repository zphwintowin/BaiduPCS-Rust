package com.baidupcs.rust.files

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.os.BatteryManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.IntOffset
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.FileEntry
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PreviewSupport
import com.baidupcs.rust.ui.humanSize
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.ChevronBackward
import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.icon.extended.Folder
import top.yukonga.miuix.kmp.icon.extended.Lock
import top.yukonga.miuix.kmp.icon.extended.Pause
import top.yukonga.miuix.kmp.icon.extended.Play
import top.yukonga.miuix.kmp.icon.extended.Unlock
import top.yukonga.miuix.kmp.icon.extended.VolumeOff
import top.yukonga.miuix.kmp.icon.extended.VolumeUp
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "StreamVideoActivity"
private const val CONTROLS_HIDE_DELAY_MS = 4_000L
private const val MAX_NETWORK_RETRIES = 3
private val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

private enum class PlayerGestureMode { None, Brightness, Volume, Seek }

private fun speedLabel(speed: Float) = if (speed == 1f) "1×" else "${speed}×"

/** Matches BiliPai's duration-scaled seek feel: a full-screen drag skips more on longer videos. */
private fun swipeSeekSecondsPerScreen(durationMs: Long): Float {
    val seconds = durationMs.coerceAtLeast(0L) / 1_000.0
    return when {
        seconds <= 0.0 -> 0f
        seconds < 60.0 -> seconds.toFloat()
        seconds < 1_380.0 -> {
            val offset = (seconds - 1_380.0) / 209.0
            (100.0 - offset * offset).toFloat()
        }
        seconds < 2_700.0 -> {
            val offset = (seconds - 1_380.0) / 295.0
            (100.0 + offset * offset).toFloat()
        }
        else -> (177.0 * kotlin.math.atan((seconds - 2_700.0) / 1_000.0) + 120.0).toFloat()
    }
}

/** Online playback of Baidu's signed HLS playlist. No media segment is written to disk. */
@UnstableApi
class StreamVideoActivity : BaseActivity() {
    companion object {
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_SIZE = "extra_size"
        const val EXTRA_COLLECTION_PATH = "extra_collection_path"
        private const val EXTRA_QUEUE_PATHS = "extra_queue_paths"
        private const val EXTRA_QUEUE_NAMES = "extra_queue_names"
        private const val EXTRA_QUEUE_SIZES = "extra_queue_sizes"
        private const val EXTRA_QUEUE_INDEX = "extra_queue_index"
        private const val EXTRA_QUEUE_NEXT_PAGE = "extra_queue_next_page"
        private const val EXTRA_QUEUE_HAS_MORE = "extra_queue_has_more"
        private const val EXTRA_QUEUE_ORDER = "extra_queue_order"
        private const val EXTRA_QUEUE_DESCENDING = "extra_queue_descending"

        fun intent(
            context: Context,
            remotePath: String,
            displayName: String,
            size: Long,
            collectionPath: String,
            queue: List<FileEntry>,
            nextQueuePage: Int,
            queueHasMore: Boolean,
            queueOrder: String,
            queueDescending: Boolean,
        ) =
            Intent(context, StreamVideoActivity::class.java).apply {
                putExtra(EXTRA_PATH, remotePath)
                putExtra(EXTRA_NAME, displayName)
                putExtra(EXTRA_SIZE, size)
                putExtra(EXTRA_COLLECTION_PATH, collectionPath)
                putStringArrayListExtra(EXTRA_QUEUE_PATHS, ArrayList(queue.map { it.path }))
                putStringArrayListExtra(EXTRA_QUEUE_NAMES, ArrayList(queue.map { it.filename }))
                putExtra(EXTRA_QUEUE_SIZES, queue.map { it.size }.toLongArray())
                putExtra(EXTRA_QUEUE_INDEX, queue.indexOfFirst { it.path == remotePath })
                putExtra(EXTRA_QUEUE_NEXT_PAGE, nextQueuePage)
                putExtra(EXTRA_QUEUE_HAS_MORE, queueHasMore)
                putExtra(EXTRA_QUEUE_ORDER, queueOrder)
                putExtra(EXTRA_QUEUE_DESCENDING, queueDescending)
            }
    }

    private data class QueueVideo(val path: String, val name: String, val size: Long)

    private lateinit var playerView: PlayerView
    private lateinit var positions: PlaybackPositionStore
    private var player: ExoPlayer? = null
    private var credentials: BaiduCredentials? = null
    private var remotePath = ""
    private var displayName = ""
    private var fileSize = 0L
    private var collectionPath = "/"
    private var queueVideos: List<QueueVideo> = emptyList()
    private var queueIndex = -1
    private var queueNextPage = 1
    private var queueHasMore = false
    private var queueLoading by mutableStateOf(false)
    private var queueOrder = "name"
    private var queueDescending = false
    private var playlistText: String? = null
    private var resumePositionMs = 0L
    private var lastSavedAt = 0L
    private var retryCount = 0
    private var playbackGeneration = 0
    private var refreshingPlaylist = false
    private var released = false

    private var isPlaying by mutableStateOf(false)
    private var isBuffering by mutableStateOf(true)
    private var controlsVisible by mutableStateOf(true)
    private var speedMenuVisible by mutableStateOf(false)
    private var playbackSpeed by mutableFloatStateOf(1f)
    private var isScrubbing by mutableStateOf(false)
    private var scrubPositionMs by mutableLongStateOf(0L)
    private var positionMs by mutableLongStateOf(0L)
    private var durationMs by mutableLongStateOf(0L)
    private var bufferedPositionMs by mutableLongStateOf(0L)
    private var isFullscreen by mutableStateOf(false)
    private var seekFeedback by mutableStateOf("")
    private var failureDialogVisible by mutableStateOf(false)
    private var failureMessage by mutableStateOf("")
    private var failureRetryable by mutableStateOf(false)
    private var controlsLocked by mutableStateOf(false)
    private var fullscreenLeftCutoutInsetDp by mutableIntStateOf(0)
    private var playlistVisible by mutableStateOf(false)
    private var playlistLoading by mutableStateOf(false)
    private var playlistLoaded by mutableStateOf(false)
    private var playlistReversed by mutableStateOf(false)
    private var aspectMenuVisible by mutableStateOf(false)
    private var resizeMode by mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT)
    private var longPressSpeedActive by mutableStateOf(false)
    private var fullscreenClock by mutableStateOf("")
    private var batteryPercent by mutableIntStateOf(-1)
    private var gestureMode by mutableStateOf(PlayerGestureMode.None)
    private var gestureValue by mutableFloatStateOf(0.5f)
    private var gestureDeltaX = 0f
    private var gestureDeltaY = 0f
    private var gestureStartPositionMs = 0L
    private var originalWindowBrightness: Float? = null
    private var originalStatusBarColor = android.graphics.Color.BLACK
    private var originalNavigationBarColor = android.graphics.Color.BLACK
    private var originalWindowBackground: android.graphics.drawable.Drawable? = null
    private var originalLightStatusBar = false
    private var originalLightNavigationBar = false
    private var originalNavigationBarContrastEnforced = true
    private var originalStatusBarContrastEnforced = true
    private var shouldResumeAfterPause = false

    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            updatePlaybackPosition()
            ticker.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        originalStatusBarColor = window.statusBarColor
        originalNavigationBarColor = window.navigationBarColor
        originalWindowBackground = window.decorView.background?.constantState?.newDrawable()?.mutate()
            ?: window.decorView.background
        val initialInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        originalLightStatusBar = initialInsetsController.isAppearanceLightStatusBars
        originalLightNavigationBar = initialInsetsController.isAppearanceLightNavigationBars
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            originalNavigationBarContrastEnforced = window.isNavigationBarContrastEnforced
            originalStatusBarContrastEnforced = window.isStatusBarContrastEnforced
        }
        remotePath = intent.getStringExtra(EXTRA_PATH) ?: run { finish(); return }
        displayName = intent.getStringExtra(EXTRA_NAME) ?: remotePath.substringAfterLast('/')
        fileSize = intent.getLongExtra(EXTRA_SIZE, 0L)
        collectionPath = intent.getStringExtra(EXTRA_COLLECTION_PATH)
            ?: remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
        val queuePaths = intent.getStringArrayListExtra(EXTRA_QUEUE_PATHS).orEmpty()
        val queueNames = intent.getStringArrayListExtra(EXTRA_QUEUE_NAMES).orEmpty()
        val queueSizes = intent.getLongArrayExtra(EXTRA_QUEUE_SIZES) ?: longArrayOf()
        queueVideos = queuePaths.indices.mapNotNull { index ->
            val path = queuePaths.getOrNull(index) ?: return@mapNotNull null
            QueueVideo(path, queueNames.getOrNull(index) ?: path.substringAfterLast('/'), queueSizes.getOrElse(index) { 0L })
        }.ifEmpty { listOf(QueueVideo(remotePath, displayName, fileSize)) }
        queueIndex = intent.getIntExtra(EXTRA_QUEUE_INDEX, -1)
            .takeIf { it >= 0 } ?: queueVideos.indexOfFirst { it.path == remotePath }
        queueNextPage = intent.getIntExtra(EXTRA_QUEUE_NEXT_PAGE, 1)
        queueHasMore = intent.getBooleanExtra(EXTRA_QUEUE_HAS_MORE, false)
        queueOrder = intent.getStringExtra(EXTRA_QUEUE_ORDER) ?: "name"
        queueDescending = intent.getBooleanExtra(EXTRA_QUEUE_DESCENDING, false)
        title = displayName
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        positions = PlaybackPositionStore(this)
        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        }
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        startPlayback()
    }

    @Composable
    private fun Page() {
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        LaunchedEffect(landscape, isPlaying, controlsVisible, isScrubbing, speedMenuVisible, aspectMenuVisible, gestureMode, controlsLocked, longPressSpeedActive) {
            if (isPlaying && controlsVisible && !isScrubbing && !speedMenuVisible && !aspectMenuVisible && gestureMode == PlayerGestureMode.None && !controlsLocked && !longPressSpeedActive) {
                delay(CONTROLS_HIDE_DELAY_MS)
                controlsVisible = false
            }
        }
        LaunchedEffect(landscape) {
            setHorizontalSystemBarInsetsEnabled(!landscape)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (landscape) {
                isFullscreen = true
                window.decorView.requestApplyInsets()
                delay(40L)
                fullscreenLeftCutoutInsetDp = readLandscapeLeftCutoutInsetDp()
                // Android 15+ forces edge-to-edge and treats system-bar colors as transparent.
                // The decor background must therefore be black too; BaseActivity's inset host
                // can leave that background exposed along the rotated navigation edge.
                window.decorView.setBackgroundColor(android.graphics.Color.BLACK)
                val fullscreenBarColor = if (
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM
                ) android.graphics.Color.TRANSPARENT else android.graphics.Color.BLACK
                window.statusBarColor = fullscreenBarColor
                window.navigationBarColor = fullscreenBarColor
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                    window.isStatusBarContrastEnforced = false
                }
                controller.isAppearanceLightStatusBars = false
                controller.isAppearanceLightNavigationBars = false
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                isFullscreen = false
                fullscreenLeftCutoutInsetDp = 0
                window.statusBarColor = originalStatusBarColor
                window.navigationBarColor = originalNavigationBarColor
                window.decorView.background = originalWindowBackground
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = originalNavigationBarContrastEnforced
                    window.isStatusBarContrastEnforced = originalStatusBarContrastEnforced
                }
                controller.isAppearanceLightStatusBars = originalLightStatusBar
                controller.isAppearanceLightNavigationBars = originalLightNavigationBar
                controller.show(WindowInsetsCompat.Type.systemBars())
                restoreWindowBrightness()
            }
        }
        LaunchedEffect(landscape) {
            if (landscape) {
                while (true) {
                    fullscreenClock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                    batteryPercent = readBatteryPercent() ?: -1
                    delay(30_000L)
                }
            } else {
                batteryPercent = -1
            }
        }
        LaunchedEffect(seekFeedback, longPressSpeedActive) {
            if (seekFeedback.isNotEmpty() && !longPressSpeedActive) {
                delay(700L)
                seekFeedback = ""
            }
        }

        if (landscape) {
            FullscreenPlayerSurface()
        } else {
            PortraitSmallPlayer()
        }

        PcsConfirmDialog(
            show = failureDialogVisible,
            title = "在线播放失败",
            message = failureMessage,
            confirmLabel = if (failureRetryable) "重试" else "返回",
            cancelLabel = "返回",
            onConfirm = {
                failureDialogVisible = false
                if (failureRetryable) {
                    retryCount = 0
                    retryFromCurrentPosition()
                } else finish()
            },
            onDismiss = { failureDialogVisible = false; finish() },
        )
    }

    @Composable
    private fun PortraitSmallPlayer() {
        Column(Modifier.fillMaxSize().background(Color(0xFF101114))) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                PlayerSurfaceContent(fullscreen = false)
                if (controlsVisible) {
                    Column(Modifier.fillMaxSize()) {
                        Row(
                            Modifier.fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                                .padding(start = 8.dp, end = 10.dp, top = 4.dp, bottom = 18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PlayerIconButton(
                                icon = MiuixIcons.Back,
                                description = "返回",
                                buttonSize = 40.dp,
                                iconSize = 18.dp,
                            ) { finish() }
                        }
                        Spacer(Modifier.weight(1f))
                        Box(
                            Modifier.fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))))
                                .padding(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            ProgressScrubber(
                                positionMs = if (isScrubbing) scrubPositionMs else positionMs,
                                bufferedPositionMs = bufferedPositionMs,
                                durationMs = durationMs,
                                isScrubbing = isScrubbing,
                                onScrubStart = { isScrubbing = true; scrubPositionMs = positionMs },
                                onScrubChange = { scrubPositionMs = it },
                                onScrubEnd = { target ->
                                    isScrubbing = false
                                    player?.seekTo(target)
                                    positionMs = target
                                },
                            )
                        }
                    }
                }
                if (!isPlaying && !isBuffering) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CenterPlayButton() }
                }
            }
            if (speedMenuVisible) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) { SpeedOptionsRow() }
            }
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerIconButton(
                    icon = if (isPlaying) MiuixIcons.Pause else MiuixIcons.Play,
                    description = if (isPlaying) "暂停" else "播放",
                    onClick = { togglePlay() },
                    iconSize = 22.dp,
                    buttonSize = 40.dp,
                )
                Text(
                    "${formatTime(if (isScrubbing) scrubPositionMs else positionMs)} / ${formatTime(durationMs)}",
                    Modifier.weight(1f).padding(start = 4.dp),
                    color = Color.White.copy(alpha = 0.86f),
                    fontSize = 12.sp,
                )
                PlayerIconButton(text = speedLabel(playbackSpeed), description = "播放速度", buttonSize = 40.dp) {
                    speedMenuVisible = !speedMenuVisible
                }
                PlayerIconButton(
                    icon = null,
                    description = "横屏全屏",
                    buttonSize = 40.dp,
                    iconSize = 18.dp,
                    customContent = { FullscreenGlyph() },
                    onClick = { updateFullscreen(true) },
                )
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(displayName, maxLines = 2, color = Color.White)
                Text(
                    "在线播放 · ${humanSize(fileSize)} · 不占用本地空间",
                    Modifier.padding(top = 4.dp),
                    color = Color.White.copy(alpha = 0.58f),
                )
            }
            Spacer(Modifier.weight(1f))
        }
    }

    @Composable
    private fun FullscreenPlayerSurface() {
        val resizeModes = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT to "适应",
            AspectRatioFrameLayout.RESIZE_MODE_FILL to "拉伸",
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "裁切填满",
        )
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            PlayerSurfaceContent(fullscreen = true)
            if (controlsVisible && !controlsLocked) {
                Column(Modifier.fillMaxSize()) {
                    Row(
                        Modifier.fillMaxWidth()
                            .height(80.dp)
                            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlayerIconButton(
                            icon = MiuixIcons.Back,
                            description = "返回小窗",
                            buttonSize = 34.dp,
                            iconSize = 15.dp,
                        ) { updateFullscreen(false) }
                        Text(
                            displayName,
                            Modifier.weight(1f).padding(horizontal = 10.dp),
                            color = Color.White,
                            maxLines = 1,
                        )
                        if (batteryPercent >= 0) {
                            Text(
                                "$batteryPercent%",
                                Modifier.padding(start = 8.dp),
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 12.sp,
                            )
                        }
                        Text(fullscreenClock, Modifier.padding(start = 10.dp, end = 4.dp), color = Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    Column(
                        Modifier.fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))))
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                            .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 6.dp),
                    ) {
                        // Match BiliPai's landscape chrome: a dedicated seek strip above
                        // one shared left/right control row.
                        Box(Modifier.fillMaxWidth().height(22.dp), contentAlignment = Alignment.Center) {
                            ProgressScrubber(
                                positionMs = if (isScrubbing) scrubPositionMs else positionMs,
                                bufferedPositionMs = bufferedPositionMs,
                                durationMs = durationMs,
                                isScrubbing = isScrubbing,
                                modifier = Modifier.fillMaxWidth(),
                                onScrubStart = { isScrubbing = true; scrubPositionMs = positionMs },
                                onScrubChange = { scrubPositionMs = it },
                                onScrubEnd = { target ->
                                    isScrubbing = false
                                    player?.seekTo(target)
                                    positionMs = target
                                },
                            )
                        }
                        Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically) {
                            PlayerIconButton(
                                icon = if (isPlaying) MiuixIcons.Pause else MiuixIcons.Play,
                                description = if (isPlaying) "暂停" else "播放",
                                buttonSize = 32.dp,
                                iconSize = 16.dp,
                                onClick = { togglePlay() },
                            )
                            Text(
                                "${formatTime(if (isScrubbing) scrubPositionMs else positionMs)} / ${formatTime(durationMs)}",
                                Modifier.padding(start = 4.dp, end = 6.dp),
                                color = Color.White,
                                fontSize = 11.sp,
                                maxLines = 1,
                            )
                            PlayerIconButton(
                                icon = MiuixIcons.ChevronBackward,
                                description = "上一集",
                                buttonSize = 32.dp,
                                iconSize = 16.dp,
                                enabled = queueIndex > 0,
                            ) { playQueueItem(queueIndex - 1) }
                            PlayerIconButton(
                                icon = MiuixIcons.ChevronForward,
                                description = "下一集",
                                buttonSize = 32.dp,
                                iconSize = 16.dp,
                                enabled = (queueIndex < queueVideos.lastIndex || queueHasMore) && !queueLoading,
                            ) { playQueueItem(queueIndex + 1) }
                            Spacer(Modifier.weight(1f))
                            PlayerToolChip(
                                text = "播放列表",
                                icon = MiuixIcons.Folder,
                                description = "打开当前目录播放列表",
                                onClick = {
                                    playlistVisible = true
                                    loadDirectoryPlaylist()
                                },
                            )
                            PlayerToolChip(
                                text = resizeModeLabel(resizeMode),
                                description = "屏幕拉伸选项",
                                expanded = aspectMenuVisible,
                                dropdownOptions = resizeModes.map { it.second },
                                selectedOption = resizeModeLabel(resizeMode),
                                onExpandedChange = {
                                    aspectMenuVisible = it
                                    if (it) speedMenuVisible = false
                                },
                                onOptionSelected = { label ->
                                    resizeMode = resizeModes.first { it.second == label }.first
                                    playerView.resizeMode = resizeMode
                                    aspectMenuVisible = false
                                },
                                onClick = { aspectMenuVisible = !aspectMenuVisible },
                            )
                            PlayerToolChip(
                                text = speedLabel(playbackSpeed),
                                description = "倍速下拉菜单",
                                expanded = speedMenuVisible,
                                dropdownOptions = SPEED_OPTIONS.map(::speedLabel),
                                selectedOption = speedLabel(playbackSpeed),
                                onExpandedChange = {
                                    speedMenuVisible = it
                                    if (it) aspectMenuVisible = false
                                },
                                onOptionSelected = { label ->
                                    val speed = SPEED_OPTIONS.firstOrNull { speedLabel(it) == label } ?: 1f
                                    applyPlaybackSpeed(speed)
                                    speedMenuVisible = false
                                },
                                onClick = { speedMenuVisible = !speedMenuVisible },
                            )
                            PlayerIconButton(
                                icon = MiuixIcons.Back,
                                description = "取消全屏",
                                buttonSize = 32.dp,
                                iconSize = 14.dp,
                                onClick = { updateFullscreen(false) },
                            )
                        }
                    }
                }
            }
            if (isFullscreen && (controlsVisible || controlsLocked)) {
                Box(
                    Modifier.fillMaxSize()
                        .padding(start = (16 + fullscreenLeftCutoutInsetDp).dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    PlayerIconButton(
                        icon = if (controlsLocked) MiuixIcons.Lock else MiuixIcons.Unlock,
                        description = if (controlsLocked) "已锁定" else "未锁定",
                        buttonSize = 32.dp,
                        iconSize = 14.dp,
                        onClick = {
                            controlsLocked = !controlsLocked
                            controlsVisible = !controlsLocked
                            if (controlsLocked) {
                                speedMenuVisible = false
                                aspectMenuVisible = false
                            }
                        },
                    )
                }
            }
            if (playlistVisible) PlaylistPanel()
        }
    }

    @Composable
    private fun PlaylistPanel() {
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        LaunchedEffect(playlistVisible, queueIndex, playlistLoaded, playlistReversed) {
            if (playlistVisible && queueIndex in queueVideos.indices) {
                listState.scrollToItem(queueIndex)
            }
        }
        Dialog(
            onDismissRequest = { playlistVisible = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.48f))
                    .clickable { playlistVisible = false },
            ) {
                Column(
                    Modifier.align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .fillMaxWidth(0.44f)
                        .widthIn(min = 300.dp, max = 430.dp)
                        .background(Color(0xFF17181C), RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp))
                        .clickable { },
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                collectionPath.substringAfterLast('/').ifEmpty { "根目录" },
                                color = Color.White,
                                fontSize = 16.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "播放列表 · ${queueVideos.size} 个视频",
                                color = Color.White.copy(alpha = 0.62f),
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                        TextButton("定位当前", {
                            if (queueIndex in queueVideos.indices) {
                                scope.launch { listState.animateScrollToItem(queueIndex) }
                            }
                        })
                        TextButton(if (playlistReversed) "正序" else "倒序", {
                            if (!playlistLoading && queueVideos.isNotEmpty()) {
                                val currentPath = queueVideos.getOrNull(queueIndex)?.path ?: remotePath
                                queueVideos = queueVideos.asReversed()
                                queueIndex = queueVideos.indexOfFirst { it.path == currentPath }
                                playlistReversed = !playlistReversed
                            }
                        })
                        TextButton("关闭", { playlistVisible = false })
                    }
                    Box(Modifier.fillMaxWidth().padding(top = 10.dp).height(1.dp).background(Color.White.copy(alpha = 0.12f)))
                    if (playlistLoading) {
                        Text(
                            "正在读取当前目录视频…",
                            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 12.sp,
                        )
                    }
                    if (queueVideos.isEmpty()) {
                        Text(
                            "当前目录没有视频",
                            Modifier.fillMaxWidth().padding(18.dp),
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 13.sp,
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp),
                        ) {
                            itemsIndexed(queueVideos, key = { _, video -> video.path }) { index, video ->
                                val selected = index == queueIndex
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (selected) Color(0x333F8CFF) else Color.Transparent)
                                        .clickable {
                                            playlistVisible = false
                                            playQueueItem(index)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        (index + 1).toString().padStart(2, '0'),
                                        Modifier.widthIn(min = 34.dp),
                                        color = if (selected) Color(0xFF82B7FF) else Color.White.copy(alpha = 0.5f),
                                        fontSize = 11.sp,
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            video.name,
                                            color = if (selected) Color(0xFF82B7FF) else Color.White,
                                            fontSize = 13.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            humanSize(video.size),
                                            color = Color.White.copy(alpha = 0.48f),
                                            fontSize = 10.sp,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                    if (selected) {
                                        Text("正在播放", color = Color(0xFF82B7FF), fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PlayerSurfaceContent(fullscreen: Boolean) {
        AndroidView(
            factory = { playerView },
            modifier = Modifier.fillMaxSize(),
            update = {
                it.player = player
                it.resizeMode = resizeMode
            },
        )
        Box(
            Modifier.fillMaxSize()
                .pointerInput(durationMs, fullscreen, controlsLocked) {
                    detectTapGestures(
                        onTap = {
                            if (controlsLocked) controlsVisible = true else controlsVisible = !controlsVisible
                            speedMenuVisible = false
                        },
                        onDoubleTap = {
                            if (!controlsLocked) togglePlay()
                        },
                        onLongPress = {
                            if (fullscreen && !controlsLocked && player?.playWhenReady == true) {
                                longPressSpeedActive = true
                                player?.setPlaybackSpeed(2f)
                                seekFeedback = "2× 长按快进"
                            }
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (longPressSpeedActive) {
                                player?.setPlaybackSpeed(playbackSpeed)
                                longPressSpeedActive = false
                                seekFeedback = ""
                            }
                        },
                    )
                }
                .pointerInput(fullscreen, durationMs, controlsLocked) {
            if (!fullscreen) return@pointerInput
            var dragActive = false
            var swipeToExit = false
            detectDragGestures(
                onDragStart = { offset ->
                    val topControlEdge = size.height * 0.12f
                    val bottomControlEdge = size.height * 0.84f
                    dragActive = !controlsLocked && offset.y in topControlEdge..bottomControlEdge
                    swipeToExit = false
                    gestureDeltaX = 0f
                    gestureDeltaY = 0f
                    if (!dragActive) {
                        gestureMode = PlayerGestureMode.None
                        return@detectDragGestures
                    }
                    controlsVisible = true
                    gestureMode = when {
                        offset.x < size.width * 0.3f -> {
                            if (originalWindowBrightness == null) {
                                originalWindowBrightness = window.attributes.screenBrightness
                            }
                            val configuredBrightness = window.attributes.screenBrightness
                            gestureValue = if (configuredBrightness >= 0f) configuredBrightness else runCatching {
                                android.provider.Settings.System.getInt(
                                    contentResolver,
                                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                                ) / 255f
                            }.getOrDefault(0.5f)
                            gestureValue = gestureValue.coerceIn(0.02f, 1f)
                            seekFeedback = "亮度 ${(gestureValue * 100).roundToInt()}%"
                            PlayerGestureMode.Brightness
                        }
                        offset.x > size.width * 0.7f -> {
                            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            gestureValue = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume
                            seekFeedback = "音量 ${(gestureValue * 100).roundToInt()}%"
                            PlayerGestureMode.Volume
                        }
                        else -> {
                            gestureStartPositionMs = player?.currentPosition?.coerceAtLeast(0L) ?: positionMs
                            scrubPositionMs = gestureStartPositionMs
                            PlayerGestureMode.None
                        }
                    }
                },
                onDragEnd = {
                    when (gestureMode) {
                        PlayerGestureMode.Seek -> {
                            player?.seekTo(scrubPositionMs)
                            positionMs = scrubPositionMs
                            isScrubbing = false
                        }
                        PlayerGestureMode.Brightness,
                        PlayerGestureMode.Volume -> seekFeedback = ""
                        else -> Unit
                    }
                    if (swipeToExit) updateFullscreen(false)
                    gestureMode = PlayerGestureMode.None
                    dragActive = false
                    swipeToExit = false
                },
                onDragCancel = {
                    if (gestureMode == PlayerGestureMode.Seek) isScrubbing = false
                    if (gestureMode == PlayerGestureMode.Brightness || gestureMode == PlayerGestureMode.Volume) {
                        seekFeedback = ""
                    }
                    gestureMode = PlayerGestureMode.None
                    dragActive = false
                    swipeToExit = false
                },
                onDrag = { change, dragAmount ->
                    if (!dragActive) return@detectDragGestures
                    change.consume()
                    gestureDeltaX += dragAmount.x
                    gestureDeltaY += dragAmount.y
                    val safeDuration = (player?.duration?.takeIf { it > 0L } ?: durationMs).coerceAtLeast(0L)
                    when (gestureMode) {
                        PlayerGestureMode.Brightness -> {
                            gestureValue = (gestureValue - dragAmount.y / size.height).coerceIn(0.02f, 1f)
                            window.attributes = window.attributes.apply { screenBrightness = gestureValue }
                            seekFeedback = "亮度 ${(gestureValue * 100).roundToInt()}%"
                        }
                        PlayerGestureMode.Volume -> {
                            gestureValue = (gestureValue - dragAmount.y / size.height).coerceIn(0f, 1f)
                            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (gestureValue * maxVolume).roundToInt(), 0)
                            seekFeedback = "音量 ${(gestureValue * 100).roundToInt()}%"
                        }
                        PlayerGestureMode.None -> {
                            if (abs(gestureDeltaX) >= 1f && abs(gestureDeltaX) >= abs(gestureDeltaY) * 1.2f) {
                                gestureMode = PlayerGestureMode.Seek
                                isScrubbing = true
                            } else if (gestureDeltaY > size.height * 0.2f) {
                                swipeToExit = true
                            }
                        }
                        PlayerGestureMode.Seek -> {
                            val secondsPerScreen = swipeSeekSecondsPerScreen(safeDuration)
                            val deltaMs = (gestureDeltaX / size.width * secondsPerScreen * 1_000f).toLong()
                            scrubPositionMs = (gestureStartPositionMs + deltaMs).coerceIn(0L, safeDuration)
                            seekFeedback = "${formatTime(scrubPositionMs)} / ${formatTime(safeDuration)}"
                        }
                    }
                },
            )
                },
        ) {}
        if (isBuffering) {
            Column(Modifier.fillMaxSize(), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(size = 34.dp, strokeWidth = 3.dp)
                Text("正在缓冲", Modifier.padding(top = 10.dp), color = Color.White)
            }
        }
        if (seekFeedback.isNotEmpty()) {
            if (gestureMode == PlayerGestureMode.Brightness || gestureMode == PlayerGestureMode.Volume) {
                val onLeft = gestureMode == PlayerGestureMode.Brightness
                Box(
                    Modifier.fillMaxSize().padding(horizontal = 28.dp),
                    contentAlignment = if (onLeft) Alignment.CenterStart else Alignment.CenterEnd,
                ) {
                    Column(
                        Modifier.clip(RoundedCornerShape(28.dp))
                            .background(Color.Black.copy(alpha = 0.68f))
                            .padding(horizontal = 14.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (onLeft) {
                            BrightnessGlyph()
                        } else {
                            Icon(
                                imageVector = if (gestureValue <= 0f) MiuixIcons.VolumeOff else MiuixIcons.VolumeUp,
                                contentDescription = "音量",
                                tint = Color.White,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Box(
                            Modifier.padding(top = 14.dp).size(width = 4.dp, height = 88.dp)
                                .clip(CircleShape).background(Color.White.copy(alpha = 0.28f)),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            Box(
                                Modifier.fillMaxWidth().fillMaxHeight(gestureValue.coerceIn(0f, 1f))
                                    .clip(CircleShape).background(Color.White),
                            )
                        }
                        Text(
                            "${(gestureValue * 100).roundToInt()}%",
                            Modifier.padding(top = 10.dp),
                            color = Color.White,
                        )
                    }
                }
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        seekFeedback,
                        Modifier.clip(RoundedCornerShape(28.dp)).background(Color.Black.copy(alpha = 0.68f))
                            .padding(horizontal = 22.dp, vertical = 14.dp),
                        color = Color.White,
                    )
                }
            }
        }
    }

    @Composable
    private fun BrightnessGlyph() {
        Canvas(Modifier.size(22.dp)) {
            val center = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height / 2f)
            drawCircle(Color.White, radius = size.minDimension * 0.18f, center = center)
            repeat(8) { index ->
                val angle = index * (Math.PI / 4.0)
                val inner = size.minDimension * 0.30f
                val outer = size.minDimension * 0.44f
                val start = androidx.compose.ui.geometry.Offset(
                    center.x + kotlin.math.cos(angle).toFloat() * inner,
                    center.y + kotlin.math.sin(angle).toFloat() * inner,
                )
                val end = androidx.compose.ui.geometry.Offset(
                    center.x + kotlin.math.cos(angle).toFloat() * outer,
                    center.y + kotlin.math.sin(angle).toFloat() * outer,
                )
                drawLine(Color.White, start, end, strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round)
            }
        }
    }

    @Composable
    private fun CenterPlayButton() {
        IconButton(
            onClick = { togglePlay() },
            modifier = Modifier.size(56.dp),
            backgroundColor = Color.Black.copy(alpha = 0.54f),
            cornerRadius = 28.dp,
            minWidth = 56.dp,
            minHeight = 56.dp,
        ) {
            Icon(
                imageVector = if (isPlaying) MiuixIcons.Pause else MiuixIcons.Play,
                contentDescription = if (isPlaying) "暂停" else "播放",
                tint = Color.White,
                modifier = Modifier.size(28.dp),
            )
        }
    }

    @Composable
    private fun SpeedOptionsRow() {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp)
                .clip(RoundedCornerShape(24.dp)).background(Color.Black.copy(alpha = 0.08f))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SPEED_OPTIONS.forEach { speed ->
                TextButton(
                    text = speedLabel(speed),
                    onClick = { applyPlaybackSpeed(speed); speedMenuVisible = false },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    private fun startPlayback() {
        val cred = CredentialsStore(this).load()
        if (cred == null) {
            fail("未登录：请先回首页完成登录", retryable = false)
            return
        }
        credentials = cred
        val generation = ++playbackGeneration
        val requestedPath = remotePath
        resumePositionMs = positions.load(remotePath, 0L)
        isBuffering = true
        pageScope.launch {
            val playlist = loadPlaylist(cred, requestedPath)
            if (released || isFinishing || generation != playbackGeneration) return@launch
            if (playlist == null) {
                fail("百度网盘未返回可播放的 HLS 列表。请稍后重试，或下载到本机观看。", retryable = true)
                return@launch
            }
            playlistText = playlist
            createPlayer(playlist, resumePositionMs)
        }
    }

    private fun loadDirectoryPlaylist() {
        if (playlistLoaded || playlistLoading) return
        val cred = credentials ?: CredentialsStore(this).load()
        if (cred == null) {
            playlistLoaded = true
            return
        }
        credentials = cred
        playlistLoading = true
        pageScope.launch {
            try {
                var page = queueNextPage
                var hasMore = queueHasMore
                while (hasMore && !isFinishing && !isDestroyed) {
                    val entries = withContext(Dispatchers.IO) {
                        CoreBridge.listFilesCore(
                            cred,
                            collectionPath,
                            page,
                            FilesActivity.PAGE_SIZE,
                            queueOrder,
                            queueDescending,
                        )
                    }
                    page++
                    hasMore = entries.size >= FilesActivity.PAGE_SIZE
                    val additions = entries.asSequence()
                        .filter { !it.isDir && parentOf(it.path) == collectionPath && PreviewSupport.canStream(it.filename) }
                        .map { QueueVideo(it.path, it.filename, it.size) }
                        .filter { candidate -> queueVideos.none { it.path == candidate.path } }
                        .toList()
                    queueVideos = queueVideos + additions
                    queueNextPage = page
                    queueHasMore = hasMore
                }
                playlistLoaded = true
            } catch (error: Exception) {
                Logger.w(TAG, "读取当前目录播放列表失败：${error.message}", error)
                android.widget.Toast.makeText(this@StreamVideoActivity, "读取当前目录播放列表失败", android.widget.Toast.LENGTH_SHORT).show()
            } finally {
                playlistLoading = false
            }
        }
    }

    private fun playQueueItem(index: Int) {
        if (index < 0) return
        val item = queueVideos.getOrNull(index)
        if (item == null) {
            if (!queueHasMore || queueLoading) return
            val cred = credentials ?: CredentialsStore(this).load() ?: return
            queueLoading = true
            pageScope.launch {
                try {
                    var pagesFetched = 0
                    while (index >= queueVideos.size && queueHasMore && pagesFetched < 100) {
                        val pageEntries = withContext(Dispatchers.IO) {
                            CoreBridge.listFilesCore(
                                cred,
                                collectionPath,
                                queueNextPage,
                                FilesActivity.PAGE_SIZE,
                                queueOrder,
                                queueDescending,
                            )
                        }
                        queueNextPage++
                        pagesFetched++
                        queueHasMore = pageEntries.size >= FilesActivity.PAGE_SIZE
                        val videos = pageEntries.asSequence()
                            .filter { !it.isDir && parentOf(it.path) == collectionPath && PreviewSupport.canStream(it.filename) }
                            .map { QueueVideo(it.path, it.filename, it.size) }
                            .filter { candidate -> queueVideos.none { it.path == candidate.path } }
                            .toList()
                        queueVideos = queueVideos + videos
                    }
                    if (index < queueVideos.size) playQueueItem(index)
                    else android.widget.Toast.makeText(this@StreamVideoActivity, "没有更多视频", android.widget.Toast.LENGTH_SHORT).show()
                } catch (error: Exception) {
                    Logger.w(TAG, "读取下一页播放列表失败：${error.message}", error)
                    android.widget.Toast.makeText(this@StreamVideoActivity, "未能读取下一集列表", android.widget.Toast.LENGTH_SHORT).show()
                } finally {
                    queueLoading = false
                }
            }
            return
        }
        savePosition()
        playbackGeneration++
        playerView.player = null
        player?.release()
        player = null
        queueIndex = index
        remotePath = item.path
        displayName = item.name
        fileSize = item.size
        title = displayName
        positionMs = 0L
        durationMs = 0L
        bufferedPositionMs = 0L
        resumePositionMs = 0L
        retryCount = 0
        refreshingPlaylist = false
        lastSavedAt = 0L
        speedMenuVisible = false
        aspectMenuVisible = false
        failureDialogVisible = false
        isPlaying = false
        isBuffering = true
        controlsVisible = true
        startPlayback()
    }

    private suspend fun loadPlaylist(cred: BaiduCredentials, path: String = remotePath): String? = withContext(Dispatchers.IO) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        runCatching { CoreBridge.getStreamingPlaylistCore(cred, path) }
            .onFailure { Logger.w(TAG, "获取百度播放列表失败：${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
            ?.takeIf { it.trimStart().startsWith("#EXTM3U") }
            ?.also { Logger.i(TAG, "百度 HLS 列表就绪：${it.lineSequence().count()} 行，用时 ${android.os.SystemClock.elapsedRealtime() - startedAt}ms") }
    }

    @UnstableApi
    private fun createPlayer(playlist: String, startPositionMs: Long) {
        val sourceText = makeAbsolutePlaylist(playlist)
        val bytes = sourceText.toByteArray(Charsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(bytes)
        val playlistUri = Uri.parse("data:${MimeTypes.APPLICATION_M3U8};base64,$encoded")
        val item = MediaItem.Builder().setUri(playlistUri).setMimeType(MimeTypes.APPLICATION_M3U8).build()
        val exo = ExoPlayer.Builder(this).build()
        player = exo
        playerView.player = exo
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    val total = exo.duration.takeIf { it > 0L } ?: durationMs
                    if (total > 0L) {
                        durationMs = total
                        if (resumePositionMs > 0L && resumePositionMs >= total - 30_000L) {
                            exo.seekTo(0L)
                            positions.clear(remotePath)
                            resumePositionMs = 0L
                        }
                    }
                }
                if (playbackState == Player.STATE_ENDED) {
                    isPlaying = false
                    positions.clear(remotePath)
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) ticker.post(tick) else ticker.removeCallbacks(tick)
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                exo.duration.takeIf { it > 0L }?.let { durationMs = it }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                if (isRetryable(error) && retryCount < MAX_NETWORK_RETRIES && !refreshingPlaylist) {
                    retryFromCurrentPosition()
                } else {
                    Logger.w(TAG, "Media3 播放失败 ${error.errorCodeName}: ${error.message}", error)
                    fail("播放失败：${error.errorCodeName}。检查网络后可重试，或下载到本机观看。", retryable = true)
                }
            }
        })
        exo.setMediaSource(createHlsSource(item), startPositionMs.coerceAtLeast(0L))
        exo.setPlaybackSpeed(playbackSpeed)
        exo.prepare()
        exo.playWhenReady = true
        isBuffering = true
        if (startPositionMs > 0L) {
            positionMs = startPositionMs
            Logger.i(TAG, "从上次位置续播 ${formatTime(startPositionMs)}")
        }
    }

    @UnstableApi
    private fun createHlsSource(item: MediaItem): HlsMediaSource =
        HlsMediaSource.Factory(DefaultDataSource.Factory(this)).createMediaSource(item)

    private fun makeAbsolutePlaylist(text: String): String = text.lineSequence().joinToString("\n") { raw ->
        val line = raw.trim()
        when {
            line.isEmpty() || line.startsWith("#") || line.startsWith("http://") || line.startsWith("https://") -> raw
            line.startsWith("/") -> "https://pan.baidu.com$line"
            else -> "https://pan.baidu.com/$line"
        }
    }

    private fun isRetryable(error: PlaybackException): Boolean {
        if (error.errorCode in setOf(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            )
        ) return true
        var cause: Throwable? = error.cause
        while (cause != null) {
            if (cause is IOException) return true
            cause = cause.cause
        }
        return false
    }

    private fun retryFromCurrentPosition() {
        val oldPlayer = player
        val generation = playbackGeneration
        val requestedPath = remotePath
        val resumeAt = oldPlayer?.currentPosition?.takeIf { it > 0L } ?: positionMs
        val resumePlaying = oldPlayer?.playWhenReady ?: true
        if (retryCount >= MAX_NETWORK_RETRIES || refreshingPlaylist) {
            fail("网络波动后仍无法恢复播放。检查网络后点重试。", retryable = true)
            return
        }
        retryCount++
        refreshingPlaylist = true
        isBuffering = true
        controlsVisible = true
        Logger.w(TAG, "网络/分片请求失败，刷新百度播放列表并重试 $retryCount/$MAX_NETWORK_RETRIES")
        pageScope.launch {
            delay((retryCount * 600L).coerceAtMost(1_800L))
            val cred = credentials
            val fresh = if (cred != null) loadPlaylist(cred, requestedPath) else null
            if (generation != playbackGeneration) return@launch
            refreshingPlaylist = false
            if (released || isFinishing) return@launch
            if (fresh == null) {
                isBuffering = false
                fail("无法刷新百度播放地址。检查登录状态和网络后重试。", retryable = true)
                return@launch
            }
            playlistText = fresh
            val exo = player ?: return@launch
            val item = MediaItem.Builder()
                .setUri(Uri.parse("data:${MimeTypes.APPLICATION_M3U8};base64,${Base64.getEncoder().encodeToString(makeAbsolutePlaylist(fresh).toByteArray())}"))
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
            exo.setMediaSource(createHlsSource(item), resumeAt.coerceAtLeast(0L))
            exo.prepare()
            exo.playWhenReady = resumePlaying
        }
    }

    private fun togglePlay() {
        val exo = player ?: return
        exo.playWhenReady = !exo.playWhenReady
        controlsVisible = true
    }

    private fun applyPlaybackSpeed(speed: Float) {
        playbackSpeed = speed
        player?.setPlaybackSpeed(speed)
    }

    private fun updatePlaybackPosition() {
        val exo = player ?: return
        if (!isScrubbing) positionMs = exo.currentPosition.coerceAtLeast(0L)
        bufferedPositionMs = exo.bufferedPosition.coerceAtLeast(positionMs)
        val now = android.os.SystemClock.elapsedRealtime()
        if (exo.isPlaying && now - lastSavedAt >= 5_000L) {
            lastSavedAt = now
            savePosition()
        }
    }

    private fun savePosition() {
        if (!::positions.isInitialized || remotePath.isEmpty()) return
        runCatching { positions.save(remotePath, positionMs, durationMs) }
    }

    private fun updateFullscreen(fullscreen: Boolean) {
        if (isFullscreen == fullscreen) return
        isFullscreen = fullscreen
        if (!fullscreen) {
            controlsLocked = false
            speedMenuVisible = false
            aspectMenuVisible = false
            restoreWindowBrightness()
        }
        requestedOrientation = if (fullscreen) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) controller.hide(WindowInsetsCompat.Type.systemBars()) else controller.show(WindowInsetsCompat.Type.systemBars())
        controlsVisible = true
    }

    private fun restoreWindowBrightness() {
        originalWindowBrightness?.let { original ->
            window.attributes = window.attributes.apply { screenBrightness = original }
        }
        originalWindowBrightness = null
    }

    override fun onSystemBack(): Boolean {
        if (!isFullscreen) return false
        updateFullscreen(false)
        return true
    }

    override fun onPause() {
        super.onPause()
        shouldResumeAfterPause = player?.playWhenReady == true
        player?.playWhenReady = false
        savePosition()
        restoreWindowBrightness()
    }

    override fun onResume() {
        super.onResume()
        if (shouldResumeAfterPause) {
            player?.playWhenReady = true
            shouldResumeAfterPause = false
        }
    }

    override fun onDestroy() {
        released = true
        restoreWindowBrightness()
        savePosition()
        ticker.removeCallbacks(tick)
        playerView.player = null
        player?.release()
        player = null
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        super.onDestroy()
    }

    private fun fail(message: String, retryable: Boolean) {
        if (released || isFinishing) return
        isBuffering = false
        failureMessage = message
        failureRetryable = retryable
        failureDialogVisible = true
        Logger.w(TAG, message)
    }

    private fun readBatteryPercent(): Int? = runCatching {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level < 0 || scale <= 0) null else (level * 100f / scale).toInt().coerceIn(0, 100)
    }.getOrNull()

    private fun readLandscapeLeftCutoutInsetDp(): Int {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) return 0
        val insetPx = window.decorView.rootWindowInsets?.displayCutout?.safeInsetLeft ?: 0
        return (insetPx / resources.displayMetrics.density).roundToInt().coerceAtLeast(0)
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return "00:00"
        val seconds = ms / 1000L
        return String.format(Locale.US, "%02d:%02d", seconds / 60L, seconds % 60L)
    }
}

@Composable
private fun PlayerIconButton(
    text: String? = null,
    icon: ImageVector? = null,
    description: String,
    buttonSize: androidx.compose.ui.unit.Dp = 48.dp,
    iconSize: androidx.compose.ui.unit.Dp = 20.dp,
    customContent: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(buttonSize).semantics { contentDescription = description },
        backgroundColor = Color.White.copy(alpha = if (enabled) 0.10f else 0.035f),
        cornerRadius = buttonSize / 2,
        minWidth = buttonSize,
        minHeight = buttonSize,
    ) {
        if (customContent != null) {
            customContent()
        } else if (icon != null) {
            Icon(icon, description, tint = Color.White.copy(alpha = if (enabled) 1f else 0.38f), modifier = Modifier.size(iconSize))
        } else {
            Text(text.orEmpty(), color = Color.White.copy(alpha = if (enabled) 1f else 0.38f))
        }
    }
}

@Composable
private fun PlayerToolChip(
    text: String,
    description: String,
    icon: ImageVector? = null,
    expanded: Boolean = false,
    dropdownOptions: List<String> = emptyList(),
    selectedOption: String = text,
    onExpandedChange: (Boolean) -> Unit = {},
    onOptionSelected: (String) -> Unit = {},
    onClick: () -> Unit,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val menuGapPx = with(density) { 6.dp.roundToPx() }
    val menuPositionProvider = androidx.compose.runtime.remember(menuGapPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: androidx.compose.ui.unit.IntRect,
                windowSize: androidx.compose.ui.unit.IntSize,
                layoutDirection: androidx.compose.ui.unit.LayoutDirection,
                popupContentSize: androidx.compose.ui.unit.IntSize,
            ): IntOffset {
                val x = (anchorBounds.right - popupContentSize.width)
                    .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
                val above = anchorBounds.top - popupContentSize.height - menuGapPx
                val y = if (above >= 0) above else (anchorBounds.bottom + menuGapPx)
                    .coerceAtMost((windowSize.height - popupContentSize.height).coerceAtLeast(0))
                return IntOffset(x, y)
            }
        }
    }
    Box {
        Row(
            Modifier.padding(horizontal = 3.dp).clip(RoundedCornerShape(18.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .clickable(onClickLabel = description) {
                    if (dropdownOptions.isNotEmpty()) onExpandedChange(!expanded) else onClick()
                }
                .height(32.dp).padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(icon, description, tint = Color.White, modifier = Modifier.size(14.dp))
                Spacer(Modifier.size(5.dp))
            }
            Text(
                text,
                Modifier.widthIn(max = 128.dp),
                color = Color.White,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (dropdownOptions.isNotEmpty() && expanded) {
            Popup(
                popupPositionProvider = menuPositionProvider,
                onDismissRequest = { onExpandedChange(false) },
                properties = PopupProperties(focusable = true, clippingEnabled = false),
            ) {
                Column(
                    Modifier.widthIn(min = 128.dp, max = 176.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xF0222328))
                        .padding(vertical = 4.dp),
                ) {
                    dropdownOptions.forEach { option ->
                        Row(
                            Modifier.fillMaxWidth().height(40.dp)
                                .background(if (option == selectedOption) Color.White.copy(alpha = 0.09f) else Color.Transparent)
                                .clickable { onOptionSelected(option) }
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                option,
                                Modifier.weight(1f),
                                color = if (option == selectedOption) Color(0xFF82B7FF) else Color.White,
                                fontSize = 13.sp,
                            )
                            if (option == selectedOption) {
                                Text("✓", color = Color(0xFF82B7FF), fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun resizeModeLabel(mode: Int): String = when (mode) {
    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "拉伸"
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "裁切"
    else -> "适应"
}

@Composable
private fun FullscreenGlyph() {
    Canvas(Modifier.size(18.dp)) {
        val corner = size.minDimension * 0.34f
        val inset = size.minDimension * 0.12f
        val right = size.width - inset
        val bottom = size.height - inset
        val stroke = 1.8.dp.toPx()
        listOf(
            Triple(androidx.compose.ui.geometry.Offset(inset, inset + corner), androidx.compose.ui.geometry.Offset(inset, inset), androidx.compose.ui.geometry.Offset(inset + corner, inset)),
            Triple(androidx.compose.ui.geometry.Offset(right - corner, inset), androidx.compose.ui.geometry.Offset(right, inset), androidx.compose.ui.geometry.Offset(right, inset + corner)),
            Triple(androidx.compose.ui.geometry.Offset(inset, bottom - corner), androidx.compose.ui.geometry.Offset(inset, bottom), androidx.compose.ui.geometry.Offset(inset + corner, bottom)),
            Triple(androidx.compose.ui.geometry.Offset(right - corner, bottom), androidx.compose.ui.geometry.Offset(right, bottom), androidx.compose.ui.geometry.Offset(right, bottom - corner)),
        ).forEach { (start, cornerPoint, end) ->
            drawLine(Color.White, start, cornerPoint, stroke, cap = StrokeCap.Round)
            drawLine(Color.White, cornerPoint, end, stroke, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun ProgressScrubber(
    positionMs: Long,
    bufferedPositionMs: Long,
    durationMs: Long,
    isScrubbing: Boolean,
    modifier: Modifier = Modifier,
    onScrubStart: () -> Unit,
    onScrubChange: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
) {
    val duration = durationMs.coerceAtLeast(0L)
    fun targetAt(x: Float, width: Int): Long = if (duration == 0L || width <= 0) 0L
    else ((x / width).coerceIn(0f, 1f) * duration).toLong()

    Box(
        modifier.fillMaxWidth().height(32.dp)
            .pointerInput(duration) {
                detectTapGestures { offset ->
                    val target = targetAt(offset.x, size.width)
                    onScrubStart(); onScrubChange(target); onScrubEnd(target)
                }
            }
            .pointerInput(duration) {
                var target = positionMs
                detectDragGestures(
                    onDragStart = { offset -> target = targetAt(offset.x, size.width); onScrubStart(); onScrubChange(target) },
                    onDragEnd = { onScrubEnd(target) },
                    onDragCancel = { onScrubEnd(target) },
                ) { change, _ ->
                    change.consume()
                    target = targetAt(change.position.x, size.width)
                    onScrubChange(target)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val side = 4.dp.toPx()
            val start = side
            val end = (size.width - side).coerceAtLeast(start)
            val y = size.height / 2f
            fun xAt(ms: Long) = start + (end - start) *
                if (duration == 0L) 0f else (ms.toFloat() / duration).coerceIn(0f, 1f)
            val playedX = xAt(positionMs)
            val bufferedX = xAt(bufferedPositionMs)
            val trackWidth = (if (isScrubbing) 5.dp else 2.dp).toPx()
            drawLine(Color.White.copy(alpha = 0.34f), androidx.compose.ui.geometry.Offset(start, y), androidx.compose.ui.geometry.Offset(end, y), trackWidth, cap = StrokeCap.Round)
            drawLine(Color.White.copy(alpha = 0.54f), androidx.compose.ui.geometry.Offset(start, y), androidx.compose.ui.geometry.Offset(bufferedX, y), trackWidth, cap = StrokeCap.Round)
            drawLine(Color.White.copy(alpha = 0.92f), androidx.compose.ui.geometry.Offset(start, y), androidx.compose.ui.geometry.Offset(playedX, y), trackWidth, cap = StrokeCap.Round)
            if (isScrubbing) drawCircle(Color.White, 5.dp.toPx(), androidx.compose.ui.geometry.Offset(playedX, y))
        }
    }
}

