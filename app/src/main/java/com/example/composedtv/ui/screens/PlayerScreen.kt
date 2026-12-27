package com.example.composedtv.ui.screens

import android.content.Context
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import android.view.LayoutInflater
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.State
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.foundation.focusable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import kotlin.math.abs
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import com.example.composedtv.R
import com.example.composedtv.debug.DebugDiagnostics
import com.example.composedtv.debug.DebugHudHost
import com.example.composedtv.player.PlayerEngine
import com.example.composedtv.player.PlayerState
import com.example.composedtv.data.remote.ApiClient
import com.example.composedtv.data.remote.OnlineSubtitleClient
import com.example.composedtv.player.PlaylistItem
import com.example.composedtv.ui.components.SettingsDrawer
import com.example.composedtv.ui.components.SidePanel
import com.example.composedtv.ui.components.LiveSubtitleOverlay
import com.example.composedtv.ui.components.SubtitleBar
import com.example.composedtv.ui.components.PetalSpinner
import com.example.composedtv.ui.components.ambientGradientBackdrop
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import com.example.composedtv.viewmodel.ChannelEntry
import com.example.composedtv.viewmodel.PlayerViewModel
import com.example.composedtv.viewmodel.SubtitleSource
import com.example.composedtv.asr.AsrEngineMode
import com.example.composedtv.data.local.LocalFavorite
import com.example.composedtv.data.local.LocalFavoritesStore
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.delay

/**
 * 监测系统软键盘（IME）是否可见。
 * 用于区分返回键是「收起键盘」还是「退出面板/搜索」，避免输入后按返回直接关闭面板。
 */
@Composable
private fun rememberImeState(): State<Boolean> {
    val imeState = remember { mutableStateOf(false) }
    val view = LocalView.current
    LaunchedEffect(view) {
        while (true) {
            // getRootWindowInsets() 仅 API23+ 可用；老设备（极米 API21/22）直接降级为不可见
            val visible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val root = view.rootWindowInsets
                WindowInsetsCompat.toWindowInsetsCompat(root)
                    .isVisible(WindowInsetsCompat.Type.ime())
            } else {
                false
            }
            if (imeState.value != visible) imeState.value = visible
            delay(100)
        }
    }
    return imeState
}

/** 点播快退/快进步长：15 秒（遥控器左右键、媒体键、控制条按钮、手机滑动共用） */
private const val VOD_SEEK_MS = 15_000L

/** 点播控制条按钮数：«15s / ⏸ / 15s» / 列表 / 收藏 / 字幕 / 重载 */
private const val VOD_BUTTON_COUNT = 7

/**
 * 全屏播放器界面
 *
 * 行为（直播）：
 * - 进入后立即开始播放初始频道（收藏第一个 / 游客默认）
 * - OK 键：切换左侧三排目录面板
 * - 上/下键：切换频道（面板关闭时）
 * - 返回键：先关闭面板，无面板时返回首页（首页再返回退出）
 *
 * 行为（点播）：上下键不切台、下键弹控制条、返回键暂停并弹节目栏、
 * OK 键暂停并弹控制条、左右键 ±15 秒；控制条聚焦期间所有方向键与确认键
 * 只在控制条内部作用（详见 handleVodRemoteKey）。
 */
@Composable
fun PlayerScreen(
    vm: PlayerViewModel,
    isGuest: Boolean,
    onExit: () -> Unit,
    onExitApp: () -> Unit,
    externalUri: Uri? = null
) {
    val context = LocalContext.current
    val uiState by vm.uiState.collectAsState()
    // 节目单手动刷新的状态提示（设置抽屉里显示）
    val guideStatus by vm.guideRefreshStatus.collectAsState()

    // 诊断中心初始化（无 ADB 环境下采集播放指标：解码器 / 丢帧 / Surface 注入等）
    LaunchedEffect(Unit) { DebugDiagnostics.init(context) }

    // 创建 PlayerEngine（随 Composable 生命周期管理）；注入窗口切台回调，
    // 使切台到 ±3 条窗口边缘时由 VM 按完整源滑动窗口，不再在窗口内回绕跳回上面频道
    val engine = remember(vm) {
        PlayerEngine(context).apply {
            playlistWindowProvider = { currentInWindowIndex, direction ->
                vm.slidePlaylistWindow(currentInWindowIndex, direction)
            }
        }
    }
    val playerState by engine.stateFlow.collectAsState()
    // 首帧是否已出画：决定是否显示渐变占位蒙版（取代起播黑屏）
    val firstFrameRendered by engine.firstFrameFlow.collectAsState()
    // 真实缓冲水位：驱动水杯注水动画
    val bufferProgress by engine.bufferProgressFlow.collectAsState()

    // ===== 诊断 HUD =====
    // 遥控器数字键 0：开关 HUD（无 ADB 时在画面上直接看解码器/丢帧/Surface 指标）
    // 采样状态由 DebugHudHost 自己持有（作用域隔离），避免 HUD 刷新引发整个
    // PlayerScreen 重组 → AndroidView.update → 重建 Surface → 重启解码器。
    // 开关状态持久化在 PlaybackSettings.diagHudEnabled（SharedPreferences），
    // 重启后保持上次选择；此处本地 state 仅用于即时响应，值由配置流同步。
    var diagVisible by remember { mutableStateOf(uiState.playbackSettings.diagHudEnabled) }

    // 持久化配置 → 本地 state（首次进入 / 其他入口修改设置时同步）
    LaunchedEffect(uiState.playbackSettings.diagHudEnabled) {
        diagVisible = uiState.playbackSettings.diagHudEnabled
        DebugDiagnostics.enabled = diagVisible
    }

    // 诊断开关：遥控器数字键与设置抽屉共用同一套逻辑（切换后写入持久化配置）
    val toggleDiag: () -> Unit = {
        val next = !diagVisible
        diagVisible = next
        DebugDiagnostics.enabled = next
        vm.updateDiagHud(next)
        Toast.makeText(
            context,
            if (next) "诊断 HUD 开" else "诊断 HUD 关",
            Toast.LENGTH_SHORT
        ).show()
    }
    // 收集 VM 发送的收藏信号 → 调用局部 engine 执行（不依赖 engine 引用传递）
    LaunchedEffect(Unit) {
        vm.toggleFavoriteSignal.collect {
            Log.d("PlayerScreen", "收到收藏信号，执行 toggleFavorite")
            engine.toggleFavorite()
        }
    }

    // 收集 VM 发送的重载信号 → 调用局部 engine 执行
    LaunchedEffect(Unit) {
        vm.manualReloadSignal.collect {
            Log.d("PlayerScreen", "收到重载信号，执行 manualReload")
            engine.manualReload()
        }
    }

    // 收藏变更（添加 / 取消）→ 通知 VM 刷新侧边栏「收藏」分类列表，做到即时生效
    LaunchedEffect(Unit) {
        engine.favoritesChanged.collect { vm.onFavoritesChanged() }
    }

    // 播放参数设置变化（或初始加载）→ 同步给 engine（MENU 设置抽屉调整即时生效）
    LaunchedEffect(uiState.playbackSettings) {
        Log.d("PlayerScreen", "applyPlaybackSettings: ${uiState.playbackSettings}")
        engine.applyPlaybackSettings(uiState.playbackSettings)
    }

    // 系统内存告警 → 优先放弃字幕链路，保住解码/缓冲内存（低内存盒 2.6GB 实测会被 lmkd 直杀）
    DisposableEffect(Unit) {
        val app = context.applicationContext
        val cb = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) {}
            override fun onLowMemory() {
                engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            }
            override fun onTrimMemory(level: Int) {
                engine.onTrimMemory(level)
            }
        }
        app.registerComponentCallbacks(cb)
        onDispose { app.unregisterComponentCallbacks(cb) }
    }
    val currentPlayer by engine.playerFlow.collectAsState()
    // 实时英文字幕状态（下载进度 / 出字 / 错误提示）
    val liveSubtitleUi by engine.liveSubtitleState.collectAsState()
    // 字幕时间轴对齐用：按 100ms 采样播放位置，供悬浮层挑「窗口覆盖当前位置」的那条字幕。
    // 只有开启实时字幕时才跑这个 ticker，避免白耗帧。
    var subtitleClockMs by remember { mutableStateOf(0L) }
    LaunchedEffect(liveSubtitleUi.enabled) {
        if (!liveSubtitleUi.enabled) return@LaunchedEffect
        while (true) {
            subtitleClockMs = engine.getCurrentPosition()
            kotlinx.coroutines.delay(100)
        }
    }
    // 应用层在线字幕（备播注入未赶上时的安全通道）：200ms tick 喂位置，控制器内部外推对齐
    val onlineSubtitleText by engine.onlineSubtitleText.collectAsState()
    val overlaySubtitleAllowed by engine.overlaySubtitleAllowed.collectAsState()
    val embeddedSubtitleText by engine.embeddedSubtitleText.collectAsState()
    val embeddedTranslateActive by engine.embeddedTranslateActive.collectAsState()
    LaunchedEffect(Unit) {
        while (true) {
            val p = currentPlayer
            engine.overlaySubtitle.tick(
                positionMs = p?.currentPosition ?: 0L,
                isPlaying = p?.isPlaying == true
            )
            kotlinx.coroutines.delay(200)
        }
    }
    var engineInitialized by remember { mutableStateOf(false) }

    // ===== 影片信息浮层（点播播放中按上方向键唤出）=====
    var movieInfoVisible by remember { mutableStateOf(false) }
    var movieInfo by remember { mutableStateOf<OnlineSubtitleClient.MovieInfo?>(null) }
    var movieInfoLoading by remember { mutableStateOf(false) }

    // ===== 字幕选择（外部本地文件播放时可用；CC 键唤出）=====
    var subtitleChooserVisible by remember { mutableStateOf(false) }
    var subtitleOptions by remember { mutableStateOf<List<PlayerEngine.SubtitleOption>>(emptyList()) }
    var subtitleSelectedIndex by remember { mutableStateOf(0) }

    // ===== VOD（点播）控制：由 engine 的 isLive（PlayerState）驱动，随播放源变化实时切换。
    // 另：通过其他 App 以 ACTION_VIEW 打开的本地/网络文件（externalUri != null）必然可 seek，
    // 故直接判定为点播，避免首帧误判为直播（如 .ts 录制文件）导致控制条/进度/字幕不可用。
    val isVod = externalUri != null || !playerState.isLive
    var vodControlsVisible by remember { mutableStateOf(true) }
    var vodControlsAutoHideKey by remember { mutableStateOf(0) }
    /** 控制条按钮焦点索引：null=无按钮聚焦，0..6 对应 «15s / ⏸ / 15s» / 列表 / 收藏 / 字幕 / 重载 */
    var vodButtonFocusIndex by remember { mutableStateOf<Int?>(null) }
    var vodPosition by remember { mutableStateOf(0L) }
    var vodDuration by remember { mutableStateOf(0L) }
    // 把 VOD 模式同步给 ViewModel，供 MainActivity 在 dispatchKeyEvent 中决定是否拦截左右/确定键
    LaunchedEffect(isVod) { vm.setIsVod(isVod) }

    // 打开浮层时异步查询 IMDb 信息（与字幕流程共用缓存，通常不再走网络）
    LaunchedEffect(movieInfoVisible) {
        if (!movieInfoVisible) return@LaunchedEffect
        val name = playerState.currentName
        movieInfoLoading = true
        movieInfo = withContext(Dispatchers.IO) {
            OnlineSubtitleClient.lookupMovieInfo(name)
        }
        movieInfoLoading = false
    }

    val openSubtitleChooser: () -> Unit = {
        subtitleOptions = engine.getSubtitleTracks()
        // UI 索引：0=关闭字幕, 1..N 对应 options[0..N-1]
        val selIdx = subtitleOptions.indexOfFirst { it.selected }
        subtitleSelectedIndex = if (selIdx >= 0) selIdx + 1 else 0
        subtitleChooserVisible = true
    }
    // CC 菜单追加项「搜索在线中文字幕」的 UI 索引（选项列表之后）
    val onlineSubUiIndex = subtitleOptions.size + 1
    val confirmSubtitleSelection: () -> Unit = {
        // UI 索引 0=关闭, 1..N=内嵌轨, N+1=在线中文字幕
        if (subtitleSelectedIndex == onlineSubUiIndex) {
            engine.requestManualOnlineSubtitle()
            vm.updateSubtitleSource(SubtitleSource.EMBEDDED)
            subtitleChooserVisible = false
        } else {
            // UI 索引 0=关闭, >=1 对应 options[idx-1]
            val opt = if (subtitleSelectedIndex <= 0) null
                      else subtitleOptions.getOrNull(subtitleSelectedIndex - 1)
            engine.selectSubtitle(opt)
            // 手动选字幕等同于把「字幕来源」切到对应模式，避免和实时识别字幕叠在一起
            vm.updateSubtitleSource(if (opt == null) SubtitleSource.OFF else SubtitleSource.EMBEDDED)
            subtitleChooserVisible = false
            Toast.makeText(context, "字幕：${opt?.label ?: "关闭"}", Toast.LENGTH_SHORT).show()
        }
    }
    fun handleSubtitleChooserKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val uiCount = subtitleOptions.size + 2 // +1 "关闭字幕" +1 "搜索在线中文字幕"
        when (event.key) {
            Key.DirectionUp -> {
                subtitleSelectedIndex = (subtitleSelectedIndex - 1).coerceAtLeast(0)
                return true
            }
            Key.DirectionDown -> {
                subtitleSelectedIndex = (subtitleSelectedIndex + 1).coerceAtMost(uiCount - 1)
                return true
            }
            Key.DirectionCenter, Key.Enter -> {
                confirmSubtitleSelection()
                return true
            }
            Key.Back, Key.Menu -> {
                subtitleChooserVisible = false
                return true
            }
            else -> return false
        }
    }

    fun handleMovieInfoKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        return when (event.key) {
            Key.Back, Key.DirectionDown, Key.DirectionUp, Key.DirectionCenter, Key.Enter, Key.Menu -> {
                movieInfoVisible = false
                true
            }
            else -> true // 模态浮层吞掉其余按键，避免作用到底层播放器
        }
    }

    /**
     * 点播（VOD）遥控器按键映射，与直播切台逻辑完全隔离：
     * - 上键：不切台（仅重置控制条自动隐藏计时）
     * - 下键：弹出控制条并聚焦快退按钮
     * - 返回键：节目栏打开时关闭并恢复播放；控制条显示时只隐藏控制条；
     *   播放中（无面板无控制条）一次返回即停止播放回退首页（与直播退出一致）
     * - OK 键：播放中暂停并弹出节目栏（不弹控制条）；控制条已聚焦时激活当前按钮
     * - 左右键：快退/快进 15 秒并弹出控制条；控制条已聚焦时移动焦点
     * - 控制条聚焦期间：所有方向键与确认键都只在控制条内部作用
     * 返回 true 表示已消费该按键。
     */
    fun handleVodRemoteKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val key = event.key.nativeKeyCode
        // 节目栏已打开：一次返回即关闭面板并恢复播放，不依赖 BackHandler
        //（避免被面板内焦点项的 onKeyEvent 吞掉导致需要按两次）
        if (uiState.sidePanelVisible) {
            if (key == KeyEvent.KEYCODE_BACK) {
                vm.hideSidePanel()
                return true
            }
            return false
        }
        // 设置抽屉打开时交由抽屉内焦点项处理
        if (uiState.settingsVisible) return false
        val inControlFocus = vodControlsVisible && vodButtonFocusIndex != null

        when (key) {
            KeyEvent.KEYCODE_BACK -> {
                if (vodControlsVisible) {
                    // 控制条显示时：只隐藏控制条，不暂停、不退出
                    vodControlsVisible = false
                    vodButtonFocusIndex = null
                } else {
                    // 播放中（无节目单、无控制条）：一次返回即停止播放并回退首页，与直播退出逻辑一致
                    engine.stopPlayback()
                    onExit()
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                if (inControlFocus) {
                    vodButtonFocusIndex = ((vodButtonFocusIndex!! - 1) + VOD_BUTTON_COUNT) % VOD_BUTTON_COUNT
                } else {
                    // 播放中（控制条未聚焦）：上键唤出 IMDb 影片信息浮层
                    movieInfoVisible = true
                }
                vodControlsAutoHideKey++
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (inControlFocus) {
                    vodButtonFocusIndex = (vodButtonFocusIndex!! + 1) % VOD_BUTTON_COUNT
                } else {
                    // 下键：弹出控制条并聚焦首个按钮
                    vodControlsVisible = true
                    vodButtonFocusIndex = 0
                }
                vodControlsAutoHideKey++
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (inControlFocus && key == KeyEvent.KEYCODE_DPAD_LEFT) {
                    vodButtonFocusIndex = ((vodButtonFocusIndex!! - 1) + VOD_BUTTON_COUNT) % VOD_BUTTON_COUNT
                } else {
                    engine.seekBy(-VOD_SEEK_MS)
                    vodControlsVisible = true
                }
                vodControlsAutoHideKey++
                return true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (inControlFocus && key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    vodButtonFocusIndex = (vodButtonFocusIndex!! + 1) % VOD_BUTTON_COUNT
                } else {
                    engine.seekBy(VOD_SEEK_MS)
                    vodControlsVisible = true
                }
                vodControlsAutoHideKey++
                return true
            }

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (inControlFocus) {
                    when (vodButtonFocusIndex) {
                        0 -> engine.seekBy(-VOD_SEEK_MS)
                        1 -> engine.togglePause()
                        2 -> engine.seekBy(VOD_SEEK_MS)
                        3 -> {
                            vodControlsVisible = false
                            vodButtonFocusIndex = null
                            val cur = engine.run { getCurrentPlaylist().getOrNull(getCurrentIndex()) }
                            vm.toggleSidePanel(cur)
                            return true
                        }
                        4 -> engine.toggleFavorite()
                        5 -> openSubtitleChooser()
                        6 -> engine.manualReload()
                    }
                } else {
                    // 播放中未聚焦控制条：OK 暂停播放并弹出节目单，不弹控制条
                    engine.pauseForPanel()
                    vodControlsVisible = false
                    vodButtonFocusIndex = null
                    val cur = engine.run { getCurrentPlaylist().getOrNull(getCurrentIndex()) }
                    vm.toggleSidePanel(cur)
                }
                vodControlsAutoHideKey++
                return true
            }

            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                engine.togglePause()
                vodControlsVisible = true
                vodControlsAutoHideKey++
                return true
            }
        }
        return false
    }

    // 焦点管理：确保播放器容器持有焦点，遥控器按键才能被正确接收
    val focusRequester = remember { FocusRequester() }

    // 确认键弹出节目单时暂停播放（直播与点播一致），退出节目单自动继续播放
    LaunchedEffect(uiState.sidePanelVisible) {
        if (uiState.initialChannelLoaded) {
            if (uiState.sidePanelVisible) {
                engine.pauseForPanel()
            } else {
                engine.resumeFromPanel()
            }
        }
    }

    // 初始化 VM（外部视频文件播放时跳过：无需登录/频道列表，直接单文件起播）
    LaunchedEffect(isGuest) {
        if (externalUri == null && !engineInitialized) {
            vm.initialize(isGuest)
            engineInitialized = true
        }
    }

    // 外部视频文件播放（来自其他 App 的 ACTION_VIEW）：先弹「保存到收藏」面板，
    // 用户确认（OK 收藏 / 取消不收藏）后才开始播放；字幕默认中文→英文。
    var showExternalPanel by remember { mutableStateOf(externalUri != null) }
    var externalStarted by remember { mutableStateOf(false) }
    var externalChosenName by remember { mutableStateOf<String?>(null) }
    val externalScope = rememberCoroutineScope()
    LaunchedEffect(externalStarted) {
        if (externalUri != null && externalStarted) {
            val name = externalChosenName ?: resolveDisplayName(context, externalUri)
            engine.setPreferredTextLanguages(listOf("zh", "en"))
            // 外部单文件播放：断开直播频道滑窗回调，避免上下键误切到直播列表
            engine.playlistWindowProvider = null
            engine.setPlaylist(
                listOf(PlaylistItem(name = name, url = externalUri.toString(), country = "", forceDirect = true)),
                0
            )
        }
    }

    // VOD：轮询进度供控制条显示（断点续播 / 周期保存 / 播完清除已移至 PlayerEngine，
    // 以 currentPlayingUrl 为稳定 id，覆盖外部文件与应用内点播）
    LaunchedEffect(isVod) {
        if (!isVod) return@LaunchedEffect
        while (true) {
            vodPosition = engine.getCurrentPosition()
            vodDuration = engine.getDuration()
            delay(500)
        }
    }

    // VOD：播放中控制条自动隐藏（任意交互会重新显示）
    // 注意：isVod 必须在 key 中。开播时 isLive 默认为 true → isVod=false，
    // 控制条不渲染；等引擎识别为点播后 isVod 变 true，LaunchedEffect 必须重启才能启动 timer。
    LaunchedEffect(
        isVod, vodControlsVisible, playerState.isPlaying, vodControlsAutoHideKey, vodButtonFocusIndex
    ) {
        // 遥控器已进入控制条焦点导航时不自动隐藏，否则 TV 用户来不及在多个按钮间移动焦点。
        if (isVod && vodControlsVisible && playerState.isPlaying && vodButtonFocusIndex == null) {
            delay(2500)
            vodControlsVisible = false
        }
    }

    // 初始频道加载完成后，启动播放
    LaunchedEffect(uiState.initialChannelLoaded) {
        if (uiState.initialChannelLoaded && !engineInitialized) {
            // 防止重复
        }
        if (uiState.initialChannelLoaded) {
            val playlist = vm.getInitialPlaylist()
            if (playlist.isNotEmpty()) {
                // 起始索引：续播上次退出频道时不为 0
                val startIdx = uiState.initialPlayIndex.coerceIn(0, playlist.lastIndex)
                engine.setPlaylist(playlist, startIdx)
            }
        }
    }

    // 请求焦点：确保进入播放器界面后，容器持有焦点以接收遥控器按键
    // （外部唤起面板显示期间不抢焦点，避免输入框/按钮丢失焦点）
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(200)
        if (!showExternalPanel) runCatching { focusRequester.requestFocus() }
    }

    // 侧边栏 / 设置抽屉关闭时重新请求焦点（内部列表项会抢焦点，关闭后需归还播放器容器）
    // （外部唤起面板显示期间跳过，面板关闭后由下方 LaunchedEffect 归还焦点）
    LaunchedEffect(uiState.sidePanelVisible, uiState.settingsVisible) {
        if (!uiState.sidePanelVisible && !uiState.settingsVisible && !showExternalPanel) {
            kotlinx.coroutines.delay(150)
            runCatching { focusRequester.requestFocus() }
        }
    }

    // 外部面板关闭后（开始播放），将焦点归还播放器容器，恢复遥控器导航；
    // 同时把面板显隐同步到 ViewModel，供 MainActivity 停止拦截遥控器按键（否则焦点/输入法失效）
    LaunchedEffect(showExternalPanel) {
        vm.setExternalAddPanelVisible(showExternalPanel)
        if (!showExternalPanel && externalUri != null) {
            kotlinx.coroutines.delay(100)
            runCatching { focusRequester.requestFocus() }
        }
    }

    // 同步当前播放索引到 ViewModel（用于 Activity 层兜底的确定键弹出侧边栏）
    LaunchedEffect(playerState.currentIndex, playerState.playlistSize) {
        if (playerState.playlistSize > 0) {
            vm.syncCurrentPlayIndex(playerState.currentIndex)
        }
    }

    // 生命周期：onResume / onPause / onDestroy
    // 接入 onPause 后，进入后台/按 Home 会立即持久化点播进度（原先 onPause 是死代码，
    // 只靠 5s 周期保存，进程被回收时会丢进度，表现为下次进入从头开始）。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(engine, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> engine.onResume()
                Lifecycle.Event.ON_PAUSE -> engine.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            // 进度统一由 engine.release() 内的 saveVodProgressNow() 持久化：
            // 它会跳过直播与已播完的内容，避免把片尾位置重新写回导致下次直接跳到结尾。
            engine.release()
        }
    }

    // 软键盘可见性（轮询 WindowInsets），用于区分「返回键收起键盘」与「返回键退出面板/搜索」
    val imeVisible by rememberImeState()
    val rootView = LocalView.current
    // 侧边栏可见时拦截返回键：
    // - 软键盘打开时 → 先收起键盘，不直接退出（避免输入后按返回导致面板消失）
    // - 搜索模式下 → 退出搜索模式（回到首个真实分类）
    // - 否则 → 隐藏侧边面板
    androidx.activity.compose.BackHandler(enabled = uiState.sidePanelVisible) {
        if (imeVisible) {
            val imm = rootView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(rootView.windowToken, 0)
            return@BackHandler
        }
        if (uiState.sidePanel.isSearchMode) {
            vm.exitSearchMode()
        } else {
            vm.hideSidePanel()
        }
    }

    // 键盘事件处理 + 触摸手势（tap 切换侧边栏 / 上下划切频道）
    Box(
        modifier = Modifier
            .fillMaxSize()
            .ambientGradientBackdrop()
            // 焦点管理：容器持有焦点；但面板/抽屉打开时禁止自己作为焦点目标(canFocus=false)，
            // 让焦点留在面板/抽屉内部列表项上。注意不能用 focusable()，它会拦截 D-pad 做焦点导航，
            // 导致 onPreviewKeyEvent 收不到上下键、切台失效。focusProperties 只控制焦点归属，不影响按键派发。
            .focusRequester(focusRequester)
            .focusTarget()
            .focusProperties {
                // 外部面板显示期间，根容器也不可作为焦点目标，确保焦点只能落在面板内的输入框/按钮上
                canFocus = !uiState.settingsVisible && !uiState.sidePanelVisible && !showExternalPanel && !movieInfoVisible
            }
            // 双重按键监听：onPreviewKeyEvent（事件下沉阶段）+ onKeyEvent（事件上浮阶段）
            // 某些 Android TV 设备/PlayerView 可能在下沉阶段消费掉事件，此时上浮阶段仍能捕获
            .onPreviewKeyEvent { event ->
                Log.d("PlayerScreen", "root onPreviewKeyEvent: key=${event.key} showExternalPanel=$showExternalPanel sidePanel=${uiState.sidePanelVisible} settings=${uiState.settingsVisible}")
                when {
                    // 外部「保存到收藏」面板显示时：所有按键都交给面板内的输入框 / 系统输入法 / 按钮，
                    // 根布局不得拦截（否则确认键会弹节目单、方向键无法移动光标与焦点）
                    showExternalPanel -> false
                    movieInfoVisible -> handleMovieInfoKey(event)
                    subtitleChooserVisible -> handleSubtitleChooserKey(event)
                    event.key.nativeKeyCode == KeyEvent.KEYCODE_CAPTIONS && event.type == KeyEventType.KeyDown -> {
                        openSubtitleChooser()
                        true
                    }
                    // 点播（VOD）：独立按键映射，与直播切台完全隔离。
                    // 未被消费的键（数字键 0 / MENU 等）继续落到下方 handlePlayerKeyEvent。
                    isVod && handleVodRemoteKey(event) -> true
                    else -> handlePlayerKeyEvent(
                        event = event,
                        _playerState = playerState,
                        sidePanelVisible = uiState.sidePanelVisible,
                        settingsVisible = uiState.settingsVisible,
                        isSearchMode = uiState.sidePanel.isSearchMode,
                        engine = engine,
                        vm = vm,
                        _onExit = onExit,
                        onExitApp = onExitApp,
                        onToggleDiag = toggleDiag,
                        currentPlaylistProvider = {
                            val playlist = engine.getCurrentPlaylist()
                            val idx = engine.getCurrentIndex()
                            if (idx in playlist.indices) playlist[idx] else null
                        },
                        isVod = isVod
                    )
                }
            }
            .onKeyEvent { event ->
                // 外部面板显示时根布局不消费任何按键，交由面板内的输入框 / 按钮处理
                if (showExternalPanel) false
                else handlePlayerKeyEvent(
                    event = event,
                    _playerState = playerState,
                    sidePanelVisible = uiState.sidePanelVisible,
                    settingsVisible = uiState.settingsVisible,
                    isSearchMode = uiState.sidePanel.isSearchMode,
                    engine = engine,
                    vm = vm,
                    _onExit = onExit,
                    onExitApp = onExitApp,
                    onToggleDiag = toggleDiag,
                    currentPlaylistProvider = {
                        val playlist = engine.getCurrentPlaylist()
                        val idx = engine.getCurrentIndex()
                        if (idx in playlist.indices) playlist[idx] else null
                    },
                    isVod = isVod
                )
            }
            // 手势仅在侧边栏与设置抽屉「都关闭」时启用，避免与列表项点击 / 滚动冲突。
            // 关键：设置抽屉也必须禁用。抽屉固定在右半屏，而本手势把「右半屏 tap」
            // 解释为「弹出设置抽屉」——抽屉打开时若手势仍生效，点击抽屉内任意位置
            // （分类/选项）都会被 onTap 判定为右半屏 tap，再 toggle 一次就把抽屉关掉，
            // 表现为「点了分类、还没选右排选项就退出」。
            // 注意：本手势用 awaitFirstDown(requireUnconsumed = false)，指针事件即使
            // 已被抽屉内部消费，这里仍会收到，因此必须在抽屉打开时主动 return。
            .pointerInput(uiState.sidePanelVisible, uiState.settingsVisible, isVod, showExternalPanel) {
                if (uiState.sidePanelVisible || uiState.settingsVisible || showExternalPanel) return@pointerInput
                detectTapAndVerticalDragGestures(
                    onTap = { isRightSide ->
                        if (isVod) {
                            // 点播：点击画面切换控制条显隐
                            vodControlsVisible = !vodControlsVisible
                            if (vodControlsVisible) vodControlsAutoHideKey++
                            else vodButtonFocusIndex = null
                        } else if (isRightSide) {
                            // 右半屏 tap：弹出设置抽屉
                            vm.toggleSettingsDrawer()
                        } else {
                            // 左半屏 tap：弹出侧边栏（节目单），定位到当前播放的频道
                            val cur = engine.run { getCurrentPlaylist().getOrNull(getCurrentIndex()) }
                            vm.toggleSidePanel(cur)
                        }
                    },
                    onSwipeUp = {
                        if (isVod) {
                            // 点播：上划快进 15 秒（手机端无左右键时的快捷操作）
                            engine.seekBy(VOD_SEEK_MS)
                            vodControlsVisible = true
                            vodControlsAutoHideKey++
                        } else {
                            engine.playNext()
                        }
                    },
                    onSwipeDown = {
                        if (isVod) {
                            // 点播：下划快退 15 秒
                            engine.seekBy(-VOD_SEEK_MS)
                            vodControlsVisible = true
                            vodControlsAutoHideKey++
                        } else {
                            engine.playPrev()
                        }
                    },
                    onLongPress = {
                        if (isVod) {
                            // 手机端没有 MENU 键：点播时长按画面唤出设置抽屉
                            vm.toggleSettingsDrawer()
                        } else {
                            engine.toggleFavorite()
                        }
                    },
                    onHorizontalDrag = { dx ->
                        // 点播：水平滑动快进/快退（手机手势）；整屏宽度对应整段时长
                        if (isVod && vodDuration > 0) {
                            val screenW = context.resources.displayMetrics.widthPixels
                                .toFloat().coerceAtLeast(1f)
                            engine.seekBy((dx * (vodDuration / screenW)).toLong())
                            vodControlsVisible = true
                            vodControlsAutoHideKey++
                        }
                    }
                )
            }
    ) {
        // ExoPlayer PlayerView（全屏）
        AndroidView(
            factory = { ctx ->
                // 渲染方式：Auto（老设备 Android6 自动用 TextureView 规避 SurfaceView 黑屏）。
                // TextureView 通过 Canvas 绘制到视图层，与 Compose 叠加层（字幕/角标）Z 序一致，
                // 修复海信老电视上 SurfaceView 独立 Window 导致的"有声音没画面"
                val useTexture = uiState.playbackSettings.rendererMode.useTextureView()
                val view = if (useTexture) {
                    LayoutInflater.from(ctx).inflate(
                        com.example.composedtv.R.layout.player_view_texture, null
                    ) as PlayerView
                } else {
                    LayoutInflater.from(ctx).inflate(
                        com.example.composedtv.R.layout.player_view_surface, null
                    ) as PlayerView
                }
                view.apply {
                    useController = false
                    // 透明快门：首帧前不铺黑底，露出底层渐变蒙版（避免起播黑屏）
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                    // 画面比例非 16:9 时（如 2.35:1 电影）上下会留黑边，
                    // 这里把 PlayerView 自身底色设为纯黑，避免 App 渐变背景从黑边里透出来
                    setBackgroundColor(android.graphics.Color.BLACK)
                    layoutParams = android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    // 关键：禁用 PlayerView 的焦点和按键消费，避免它拦截遥控器确定键
                    // 使其只负责渲染视频画面，所有按键交还给外层 Compose 容器处理
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                    isLongClickable = false
                    // 兜底：如果有按键事件传递到 PlayerView，直接返回 false 不消费
                    setOnKeyListener { _, _, _ -> false }
                }
                // 监听内部视频渲染视图的 Surface 就绪，注入 engine 供竞速副路共享
                val videoView = view.getVideoSurfaceView()
                when (videoView) {
                    is SurfaceView -> videoView.holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            engine.setSharedSurface(holder.surface)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder, format: Int, width: Int, height: Int
                        ) {
                            engine.setSharedSurface(holder.surface)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            engine.setSharedSurface(null)
                        }
                    })
                    is TextureView -> {
                        // 关键修复（API<23 + TextureView）：
                        // Surface(surfaceTexture) 每次都会 new 新对象，而 API<23 没有
                        // setOutputSurface，每次 setVideoSurface 都会重建解码器。
                        // 因此 TextureView 场景下：缓存同一个 Surface 对象，只注入一次，
                        // 后续 update 重组不再重复 set（避免"图片轮播"式反复重建）。
                        val cachedSurface = kotlin.lazy { Surface(videoView.surfaceTexture) }
                        val injectSurface = {
                            val st = videoView.surfaceTexture
                            if (st != null) engine.setSharedSurface(cachedSurface.value)
                        }
                        videoView.addOnAttachStateChangeListener(object :
                            android.view.View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: android.view.View) {
                                v.post { injectSurface() }
                            }

                            override fun onViewDetachedFromWindow(v: android.view.View) {
                                engine.setSharedSurface(null)
                            }
                        })
                        // 兜底：view 已 attach 时直接尝试一次
                        videoView.post { injectSurface() }
                    }
                    else -> {}
                }
                view
            },
            update = { view ->
                // currentPlayer 由 StateFlow 驱动，变化时触发 recomposition → update 重新执行
                if (view.player !== currentPlayer) {
                    view.player = currentPlayer
                }
                // 内置字幕翻译开启时：隐藏原生 exo_subtitles（仅不绘制，仍解码并回调 onCues），
                // 中文译文改由下方 LiveSubtitleOverlay 旁的 SubtitleBar 叠加显示，避免中英双轨叠压。
                view.subtitleView?.visibility = if (embeddedTranslateActive) {
                    android.view.View.INVISIBLE
                } else {
                    android.view.View.VISIBLE
                }
                // 每次 update 时再次确保焦点属性（防止内部状态变化恢复默认值）
                view.isFocusable = false
                view.isFocusableInTouchMode = false
                view.isClickable = false
                // 将 PlayerView 的视频 Surface 注入 engine，让竞速所有候选（含代理副路）共用同一 Surface：
                // 副路可真正出画参与竞速、胜出切换不重建 Surface（修复老电视黑屏/丢帧）
                // 注意：TextureView 场景已在 factory 注入并缓存 Surface 对象，此处不再重复 set，
                // 否则每次重组 new 新 Surface + API<23 无 setOutputSurface → 解码器反复重建。
                val videoView = view.getVideoSurfaceView()
                val surface = when (videoView) {
                    is SurfaceView -> videoView.holder.surface.takeIf { it.isValid }
                    else -> null
                }
                if (surface != null) {
                    engine.setSharedSurface(surface)
                }
            },
            // 设置抽屉打开时，连 Compose 焦点层也阻断播放器，确保焦点不会留在播放器上
            modifier = Modifier
                .fillMaxSize()
                .focusable(enabled = !uiState.settingsVisible)
        )

        // 首帧渲染前：纯黑底 + 白色花瓣 spinner，替代原渐变背景与水杯动画。
        // 首帧一到立即撤掉（不加淡出动画），尽快切到真实画面。
        if (!firstFrameRendered) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                PetalSpinner(color = Color.White, size = 46.dp)
            }
        }

        // 播放期重新缓冲：画面已在，只保留极简 spinner，不遮挡视频主体
        if (playerState.isLoading && firstFrameRendered) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 3.dp
                )
            }
        }

        // 缓冲期间显示真实下载速率：用于区分「在慢慢下数据」还是「有数据却出不了帧」。
        // 原先还并排显示「可播 Xs」，实测 bufferAheadMs 基本恒为 0（该值没参考价值），已去掉。
        if (!firstFrameRendered || playerState.isLoading) {
            val mbs = playerState.loadSpeedRealKbps / 8000f
            val speedText = when {
                playerState.loadSpeedRealKbps <= 0 -> "0 KB/s"
                mbs >= 1f -> String.format("%.2f MB/s", mbs)
                else -> String.format("%.0f KB/s", mbs * 1000f)
            }
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 16.dp, end = 20.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text("↓ $speedText", color = Color(0xFF7CD4FF), fontSize = 13.sp)
            }
        }

        // 错误信息
        if (playerState.error != null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = playerState.error!!,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 18.sp,
                    modifier = Modifier.background(
                        Color(0xAA000000), RoundedCornerShape(8.dp)
                    ).padding(16.dp)
                )
            }
        }

        // 信息条（频道名、序号、收藏标记）
        if (playerState.showInfo && playerState.playlistSize > 0) {
            InfoBar(
                state = playerState,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(16.dp)
            )
        }

        // 代理标识：当前频道经由 HLS 代理播放时显示
        if (playerState.usingProxy) {
            ProxyBadge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp)
            )
        }

        // 底部遥控器操作说明：点播控制条出现时不再叠这排帮助（画面已经很挤），
        // 仅直播侧保留（信息条出现时短暂提示按键含义）。
        if (!isVod && playerState.showInfo && playerState.playlistSize > 0) {
            RemoteHint(
                items = listOf(
                    "←" to "收藏",
                    "→" to "重载",
                    "↑↓" to "切台",
                    "确定" to "节目栏",
                    "MENU" to "设置",
                    "返回" to "首页"
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(16.dp)
            )
        }

        // 面板打开时的透明层：只负责「点面板外空白区域关闭面板」，不再压暗画面
        // （用户要求节目单/设置面板弹出时视频不能有蒙版）
        if (uiState.sidePanelVisible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { vm.hideSidePanel() }
                    )
            )
        }

        // 侧边栏面板（退出搜索由返回键 BackHandler 统一处理 → vm.exitSearchMode）
        SidePanel(
            data = uiState.sidePanel,
            isVisible = uiState.sidePanelVisible,
            onSourceSelected = { index -> vm.loadCategoriesForSource(index, force = true) },
            onCategorySelected = { index ->
                val state = uiState
                vm.loadChannelsForCategory(state.sidePanel.selectedSourceIndex, index)
            },
            onChannelSelected = { channel ->
                // 选择频道：只取当前频道附近的窗口，避免把整个分类复制成播放列表
                val (playlist, startIndex) = vm.selectChannel(channel)
                if (playlist.isNotEmpty()) {
                    engine.setPlaylist(playlist, startIndex)
                }
                vm.hideSidePanel()
            },
            onAutoHide = { vm.hideSidePanel() },
            onSearchQueryChange = { q -> vm.updateSearchQuery(q) },
            onExitSearch = { vm.exitSearchMode() }
        )

        // 字幕选择弹层（CC 键唤出）：列出当前视频的字幕轨，可手动选择或关闭
        if (subtitleChooserVisible) {
            SubtitleChooser(
                options = subtitleOptions,
                selectedIndex = subtitleSelectedIndex,
                showOnlineSearch = isVod,
                onSelect = { idx ->
                    subtitleSelectedIndex = idx
                    confirmSubtitleSelection()
                },
                onDismiss = { subtitleChooserVisible = false }
            )
        }

        // IMDb 影片信息浮层：上方向键唤出，海报做背景，显示简介与主要信息
        if (movieInfoVisible) {
            MovieInfoOverlay(
                info = movieInfo,
                loading = movieInfoLoading,
                onDismiss = { movieInfoVisible = false }
            )
        }

        // VOD 控制条（外部本地文件播放时显示：进度/快退快进/字幕/暂停）
        // 外部「保存到收藏」面板显示期间不渲染控制条：否则其按钮仍可被聚焦，
        // 导致遥控器方向键"逃"出面板、作用在底层控制条上。面板是模态的，期间只接受面板内输入。
        if (isVod && vodControlsVisible && !showExternalPanel && !movieInfoVisible) {
            VodControlBar(
                positionMs = vodPosition,
                durationMs = vodDuration,
                isPlaying = playerState.isPlaying,
                isFavorite = playerState.isFavorite,
                focusedIndex = vodButtonFocusIndex,
                onSeekDelta = { engine.seekBy(it); vodControlsVisible = true; vodControlsAutoHideKey++ },
                onSeekTo = { engine.seekTo(it); vodControlsVisible = true; vodControlsAutoHideKey++ },
                onPlayPause = { engine.togglePause(); vodControlsVisible = true; vodControlsAutoHideKey++ },
                onOpenPlaylist = {
                    vodControlsVisible = false
                    vodButtonFocusIndex = null
                    val cur = engine.run { getCurrentPlaylist().getOrNull(getCurrentIndex()) }
                    vm.toggleSidePanel(cur)
                },
                onFavorite = { engine.toggleFavorite(); vodControlsAutoHideKey++ },
                onSubtitle = { openSubtitleChooser() },
                onReload = { engine.manualReload(); vodControlsAutoHideKey++ },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        // 实时识别字幕 / 应用层在线字幕复用 ExoPlayer 原生 SubtitleView 渲染，
        // 与流内嵌字幕轨同字体、同字号、同白字黑边、同位置；仅点播控制条展开时抬升
        val subtitleBottomPadding = if (isVod && vodControlsVisible) 118.dp else 0.dp
        // positionMs 用于时间轴对齐（按播放位置挑字幕，而不是追着识别结果滚动）
        LiveSubtitleOverlay(
            ui = liveSubtitleUi,
            positionMs = subtitleClockMs,
            bottomPadding = subtitleBottomPadding
        )

        // 内置字幕轨翻译结果：与实时字幕同一套原生 SubtitleView 样式与位置
        if (embeddedSubtitleText.isNotBlank() && !liveSubtitleUi.enabled) {
            SubtitleBar(embeddedSubtitleText, subtitleBottomPadding)
        }

        // 应用层在线中文字幕（低内存盒安全链路：不碰解码器，纯 UI 渲染）
        if (onlineSubtitleText.isNotBlank() && overlaySubtitleAllowed &&
            !liveSubtitleUi.enabled && embeddedSubtitleText.isBlank()
        ) {
            SubtitleBar(onlineSubtitleText, subtitleBottomPadding)
        }

        // 右侧配置抽屉（MENU 键唤出）：调整播放参数
        SettingsDrawer(
            visible = uiState.settingsVisible,
            settings = uiState.playbackSettings,
            onDirectTimeoutChange = { vm.updateDirectTimeout(it) },
            onProxyTimeoutChange = { vm.updateProxyTimeout(it) },
            onRendererChange = { vm.updateRendererMode(it) },
            onSmoothPriorityChange = { vm.updateSmoothPriority(it) },
            onAutoAvSyncChange = { vm.updateAutoAvSync(it) },
            isGuest = isGuest,
            onStartChannelModeChange = { vm.updateStartChannelMode(it) },
            onSubtitleSourceChange = { vm.updateSubtitleSource(it) },
            onTranslateToChineseChange = { vm.updateTranslateToChinese(it) },
            onOnlineSubtitleModeChange = { vm.updateOnlineSubtitleMode(it) },
            onAsrEngineChange = { vm.updateAsrEngineMode(it) },
            onAsrModelDownload = { engine.downloadAsrModelNow() },
            onAsrModelDelete = { engine.deleteAsrModels() },
            asrStatusText = liveSubtitleUi.statusText,
            asrModelReady = liveSubtitleUi.modelReady,
            asrDownloading = liveSubtitleUi.downloading,
            asrDownloadPercent = liveSubtitleUi.downloadPercent,
            asrModelApproxMb = if (uiState.playbackSettings.asrEngineMode == AsrEngineMode.VOSK) 39 else 69,
            onRefreshProgramGuide = {
                val cur = engine.getCurrentPlaylist().getOrNull(engine.getCurrentIndex())
                vm.refreshProgramGuide(cur)
            },
            guideStatusText = guideStatus,
            diagEnabled = diagVisible,
            onToggleDiag = toggleDiag,
            onResetDiag = { DebugDiagnostics.resetCounters() },
            // 手机触屏：点画面区域直接收起面板（遥控器仍用返回/MENU）
            onDismiss = { vm.hideSettingsDrawer() }
        )

        // 诊断 HUD（绘制在最上层；遥控器数字键 0 开关）
        // 设置抽屉 / 节目栏打开时自动隐藏：HUD 固定在右上角，会与抽屉右上角重叠。
        val hudVisible = diagVisible && !uiState.settingsVisible && !uiState.sidePanelVisible
        if (hudVisible) {
            DebugHudHost(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .width(380.dp)
            )
        }

        // 初始加载中（频道/节目单还在拉取）：只留一个安静的小 spinner，
        // 不再压一行「正在加载频道…」的大字，减少开局的提示噪音。
        if (uiState.isLoading && !uiState.initialChannelLoaded) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                if (uiState.errorMessage != null) {
                    Text(
                        text = uiState.errorMessage!!,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 16.sp
                    )
                } else {
                    PetalSpinner(color = Color(0xCCFFFFFF), size = 34.dp)
                }
            }
        }
        // 外部唤起播放前的「保存到收藏」面板（覆盖层），置于根 Box 内最后，绘制在最上层
        if (showExternalPanel && externalUri != null) {
            val defName = resolveDisplayName(context, externalUri)
            ExternalAddPanel(
                url = externalUri.toString(),
                defaultName = defName,
                onOk = { chosen ->
                    externalScope.launch {
                        val desired = chosen.ifBlank { defName }
                        // 冲突检测：与「已收藏频道名」（后端 + 本地）比较，重名自动加数字后缀
                        val existing = runCatching { ApiClient.getFavorites() }
                            .getOrDefault(emptyList()).map { it.name } +
                            LocalFavoritesStore.getAll(context).map { it.name }
                        val finalName = uniqueName(desired, existing)
                        LocalFavoritesStore.add(
                            context,
                            LocalFavorite(name = finalName, url = externalUri.toString())
                        )
                        externalChosenName = finalName
                        showExternalPanel = false
                        externalStarted = true
                    }
                },
                onCancel = {
                    showExternalPanel = false
                    externalStarted = true
                }
            )
        }
    }
}

@Composable
private fun InfoBar(state: PlayerState, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(Color(0xAA000000), RoundedCornerShape(8.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "${state.currentIndex + 1}/${state.playlistSize}",
                color = MaterialTheme.colorScheme.primary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = state.currentName,
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )
            if (state.isFavorite) {
                Icon(
                    imageVector = Icons.Default.Star,
                    contentDescription = "已收藏",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.width(16.dp).height(16.dp)
                )
            }
        }
        // 操作结果提示（如"已收藏"/"请先登录"等），3 秒后自动隐藏
        if (!state.transientHint.isNullOrEmpty()) {
            Text(
                text = state.transientHint,
                color = Color(0xFFB3E5FC),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

/**
 * 代理播放标识：当频道经由 HLS 代理播放时显示在右上角
 */
@Composable
private fun ProxyBadge(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(Color(0xCC1E88E5), RoundedCornerShape(6.dp))
            .padding(6.dp)
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_proxy),
            contentDescription = "代理播放",
            tint = Color.White,
            modifier = Modifier.width(16.dp).height(16.dp)
        )
    }
}

/**
 * 处理播放器遥控器按键
 */
@Suppress("UNUSED_PARAMETER")
private fun handlePlayerKeyEvent(
    event: androidx.compose.ui.input.key.KeyEvent,
    _playerState: PlayerState,
    sidePanelVisible: Boolean,
    settingsVisible: Boolean,
    isSearchMode: Boolean,
    engine: PlayerEngine,
    vm: PlayerViewModel,
    _onExit: () -> Unit,
    onExitApp: () -> Unit,
    onToggleDiag: () -> Unit = {},
    currentPlaylistProvider: () -> PlaylistItem? = { null },
    isVod: Boolean = false
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false

    val keyCode = event.key.nativeKeyCode

    // 点播模式：切台 / 收藏 / 重载 / 侧边栏 / 返回首页等直播按键一律不在此处理，
    // 全部由 onPreviewKeyEvent 的 handleVodRemoteKey 接管，防止方向键或返回键穿透。
    // 仅保留数字键 0（诊断 HUD）与 MENU（设置抽屉）两个通用键。
    if (isVod) {
        return when (keyCode) {
            KeyEvent.KEYCODE_0 -> {
                if (isSearchMode) false else {
                    onToggleDiag()
                    true
                }
            }
            KeyEvent.KEYCODE_MENU -> {
                vm.toggleSettingsDrawer()
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                // 设置抽屉打开时返回键关闭抽屉；VOD 主界面的返回键已由 handleVodRemoteKey 消费
                if (settingsVisible) {
                    vm.hideSettingsDrawer()
                    true
                } else false
            }
            else -> false
        }
    }

    return when (keyCode) {
        // OK / 确定键
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
            if (settingsVisible) {
                // 配置抽屉打开时：不拦截，让焦点项处理选择
                false
            } else if (sidePanelVisible) {
                // 侧边栏打开时：不拦截，让事件传递给有焦点的列表项
                false
            } else {
                // 侧边栏关闭时：确定键弹出侧边栏
                val cur = currentPlaylistProvider()
                vm.toggleSidePanel(cur)
                true
            }
        }

        // 上键：上一频道（面板关闭时）
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_CHANNEL_UP,
        KeyEvent.KEYCODE_MEDIA_NEXT -> {
            if (settingsVisible) false
            else if (!sidePanelVisible) {
                engine.playPrev()
                true
            } else false
        }

        // 下键：下一频道（面板关闭时）
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_CHANNEL_DOWN,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
            if (settingsVisible) false
            else if (!sidePanelVisible) {
                engine.playNext()
                true
            } else false
        }

        // 左键：收藏/取消收藏（面板关闭时）
        KeyEvent.KEYCODE_DPAD_LEFT -> {
            if (settingsVisible) false
            else if (!sidePanelVisible) {
                engine.toggleFavorite()
                true
            } else false
        }

        // 右键：手动重载当前频道（面板关闭时）
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
            if (settingsVisible) false
            else if (!sidePanelVisible) {
                engine.manualReload()
                true
            } else false
        }

        // 数字键 0：开关诊断 HUD（无 ADB 时在画面上直接看解码器/丢帧/Surface 指标）
        // 搜索模式下不拦截，让搜索框接收数字输入
        KeyEvent.KEYCODE_0 -> {
            if (isSearchMode) false
            else {
                onToggleDiag()
                true
            }
        }

        // 菜单键：唤出/收起右侧配置抽屉（与侧边栏互斥）
        KeyEvent.KEYCODE_MENU -> {
            vm.toggleSettingsDrawer()
            true
        }

        // 返回键：先关面板；主播放界面（无面板）返回一次→退到首页，首页再返回一次→退出 APP
        KeyEvent.KEYCODE_BACK -> {
            if (settingsVisible) {
                vm.hideSettingsDrawer()
                true
            } else if (sidePanelVisible) {
                vm.hideSidePanel()
                true
            } else {
                // 不再停播：直接回到用户选择页，退出交由首页的返回键完成
                _onExit()
                true
            }
        }

        else -> false
    }
}

/**
 * 自定义手势检测：区分 tap、长按与垂直滑动。
 *
 * 仅在侧边栏关闭时启用（由调用方控制 pointerInput 的 key），此时无子组件竞争事件。
 * - tap：按下后无明显位移即抬起 → [onTap]
 * - 长按：按下后保持不动超过 viewConfiguration.longPressTimeout → [onLongPress]
 * - 上划：向上滑动超过 touchSlop → [onSwipeUp]
 * - 下划：向下滑动超过 touchSlop → [onSwipeDown]
 */
private suspend fun PointerInputScope.detectTapAndVerticalDragGestures(
    onTap: (isRightSide: Boolean) -> Unit,
    onSwipeUp: () -> Unit,
    onSwipeDown: () -> Unit,
    onLongPress: () -> Unit = {},
    onHorizontalDrag: (Float) -> Unit = {}
) {
    val slop = viewConfiguration.touchSlop
    // 长按阈值固定为 250ms（系统默认约 400ms+，用户反馈太长）
    val longPressTimeout = 250L
    val halfWidth = size.width / 2f
    awaitEachGesture {
        // requireUnconsumed = true：子组件（控制条按钮、抽屉）已消费的点击不再下发到本手势，
        // 避免「点节目栏按钮」时被手势同时把控制条重新置为可见，盖住节目栏。
        val down = awaitFirstDown(requireUnconsumed = true)
        val downTime = System.currentTimeMillis()
        val startX = down.position.x
        var totalDy = 0f
        var totalDx = 0f
        var longPressFired = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: break
            totalDy += change.positionChange().y
            totalDx += change.positionChange().x
            // 水平滑动（点播 seek）：横向位移超过阈值且明显大于纵向时，逐帧上报横向位移
            if (abs(totalDx) > slop && abs(totalDx) > abs(totalDy)) {
                onHorizontalDrag(change.positionChange().x)
            }
            // 长按判定：未移动超过 slop 且按下时间超过阈值
            if (!longPressFired && change.pressed) {
                val held = System.currentTimeMillis() - downTime
                val moved = abs(totalDy) > slop || abs(totalDx) > slop
                if (!moved && held >= longPressTimeout) {
                    longPressFired = true
                    onLongPress()
                }
            }
            if (!change.pressed) {
                // 指针抬起：根据累积位移判定手势类型
                val absDy = abs(totalDy)
                val absDx = abs(totalDx)
                when {
                    longPressFired -> { /* 长按已处理，不再触发 tap */ }
                    absDy > slop && absDy >= absDx -> {
                        if (totalDy < 0) onSwipeUp() else onSwipeDown()
                    }
                    absDx > slop -> { /* 水平滑动，忽略 */ }
                    // tap：按起始点判定左/右半屏
                    else -> onTap(startX >= halfWidth)
                }
                break
            }
        }
    }
}

@Composable
private fun VodControlBar(
    positionMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    isFavorite: Boolean,
    focusedIndex: Int?,
    onSeekDelta: (Long) -> Unit,
    onSeekTo: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onOpenPlaylist: () -> Unit,
    onFavorite: () -> Unit,
    onSubtitle: () -> Unit,
    onReload: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color(0x99000000), Color(0xCC000000))
                )
            )
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .focusProperties { canFocus = false }
    ) {
        val ratio = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
        Slider(
            value = ratio,
            onValueChange = { newRatio ->
                if (durationMs > 0) onSeekTo((newRatio * durationMs).toLong())
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp),
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color(0xFF4FC3F7),
                inactiveTrackColor = Color(0x33FFFFFF),
                disabledThumbColor = Color.Transparent,
                disabledActiveTrackColor = Color.Transparent,
                disabledInactiveTrackColor = Color.Transparent
            )
        )
        Spacer(Modifier.height(2.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CtlFocusButton("«15s", isFocused = focusedIndex == 0) { onSeekDelta(-VOD_SEEK_MS) }
            CtlFocusButton(if (isPlaying) "⏸" else "▶", isFocused = focusedIndex == 1) { onPlayPause() }
            CtlFocusButton("15s»", isFocused = focusedIndex == 2) { onSeekDelta(VOD_SEEK_MS) }
            CtlFocusButton("列表", isFocused = focusedIndex == 3) { onOpenPlaylist() }
            CtlFocusButton(if (isFavorite) "★" else "☆", isFocused = focusedIndex == 4) { onFavorite() }
            Spacer(Modifier.width(8.dp))
            Text(formatTime(positionMs), color = Color(0xCCFFFFFF), fontSize = 12.sp)
            Text("/", color = Color(0x66FFFFFF), fontSize = 12.sp)
            Text(formatTime(durationMs), color = Color(0xCCFFFFFF), fontSize = 12.sp)
            CtlFocusButton("字幕", isFocused = focusedIndex == 5) { onSubtitle() }
            CtlFocusButton("重载", isFocused = focusedIndex == 6) { onReload() }
            Spacer(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun CtlFocusButton(text: String, isFocused: Boolean = false, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    isPressed -> Color(0x55FFFFFF)
                    isFocused -> Color(0x33FFFFFF)
                    else -> Color.Transparent
                }
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .focusable()
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    (event.key == Key.DirectionCenter || event.key == Key.Enter)) {
                    onClick()
                    true
                } else false
            }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text = text,
            color = Color(0xEEFFFFFF),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

private fun formatTime(ms: Long): String {
    if (ms <= 0) return "00:00"
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format("%02d:%02d:%02d", h, m, s)
    else String.format("%02d:%02d", m, s)
}

@Composable
private fun MovieInfoOverlay(
    info: OnlineSubtitleClient.MovieInfo?,
    loading: Boolean,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xF2080A10))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        // 低内存电视盒：海报图片解码会占用大量 native 内存并常驻，
        // 此处不再加载海报，仅保留影片文字信息。
        Box(
            modifier = Modifier.fillMaxSize().background(
                Brush.horizontalGradient(
                    listOf(Color(0xF2080A10), Color(0xD0080A10), Color(0x33080A10))
                )
            )
        )

        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 64.dp, vertical = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "影片信息 · IMDb + Wikipedia",
                    color = Color(0xFF4C9AFF),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(10.dp))

                when {
                    loading -> {
                        CircularProgressIndicator(color = Color(0xFF4C9AFF))
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("正在查询影片资料…", color = Color(0xFFB9C2D0), fontSize = 18.sp)
                    }
                    info == null -> {
                        Text(
                            text = "未找到匹配的 IMDb 影片信息",
                            color = Color.White,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    else -> {
                        Text(
                            text = info.title,
                            color = Color.White,
                            fontSize = 40.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2
                        )
                        if (info.titleZh.isNotBlank() &&
                            !info.titleZh.equals(info.title, ignoreCase = true)
                        ) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = info.titleZh,
                                color = Color(0xFFCFE4FF),
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))

                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            info.year?.let { InfoChip(text = "${it}年") }
                            if (info.country.isNotBlank()) InfoChip(text = info.country)
                            if (info.genres.isNotBlank()) InfoChip(text = info.genres)
                            InfoChip(text = info.descriptionZh.ifBlank { info.description })
                            if (info.rank > 0) InfoChip(text = "IMDb 热度 #${info.rank}")
                            info.imdbId?.let { InfoChip(text = it) }
                        }
                        Spacer(modifier = Modifier.height(18.dp))

                        if (info.director.isNotBlank()) {
                            Text("导演", color = Color(0xFFFF6B35), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(info.director, color = Color(0xFFE6EAF2), fontSize = 20.sp, maxLines = 1)
                            Spacer(modifier = Modifier.height(14.dp))
                        }

                        if (info.cast.isNotBlank()) {
                            Text("主演", color = Color(0xFFFF6B35), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(info.cast, color = Color(0xFFE6EAF2), fontSize = 20.sp, maxLines = 2)
                            Spacer(modifier = Modifier.height(18.dp))
                        }

                        Text(
                            text = if (info.plotIsChinese) "简介" else "简介（英文）",
                            color = Color(0xFFFF6B35),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = info.plot,
                            color = Color(0xFFC8D0DC),
                            fontSize = 18.sp,
                            lineHeight = 26.sp,
                            maxLines = 6
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (info.wikiUrl != null) "资料来源：IMDb Suggest + Wikipedia（按上键收起）"
                                   else "资料来源：IMDb Suggest（按上键收起）",
                            color = Color(0x88FFFFFF),
                            fontSize = 13.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(28.dp))
                Text(
                    text = "按 上键 / 下键 / 返回 关闭",
                    color = Color(0x99FFFFFF),
                    fontSize = 14.sp
                )
            }
        }
    }
}

@Composable
private fun InfoChip(text: String) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0x33FFFFFF)
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 14.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun SubtitleChooser(
    options: List<PlayerEngine.SubtitleOption>,
    selectedIndex: Int,
    showOnlineSearch: Boolean = false,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val uiItems = buildList {
        add(null as String?) // 0 = 关闭字幕
        options.forEach { add(it.label) }
        if (showOnlineSearch) add("搜索在线中文字幕…")
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = selectedIndex.coerceIn(0, uiItems.lastIndex.coerceAtLeast(0))
    )
    LaunchedEffect(selectedIndex) {
        listState.animateScrollToItem(selectedIndex)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xAA000000))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        Surface(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 340.dp)
                .heightIn(max = 500.dp),
            shape = RoundedCornerShape(10.dp),
            color = Color(0xEE222222)
        ) {
            Column {
                Text(
                    "选择字幕",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 8.dp)
                )
                LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                    itemsIndexed(uiItems, key = { idx, _ -> idx }) { idx, label ->
                        val isSel = idx == selectedIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (isSel) Modifier.background(Color(0x44FFEB3B))
                                    else Modifier
                                )
                                .clickable { onSelect(idx) }
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = when {
                                    label != null -> label
                                    idx == 0 -> "关闭字幕"
                                    else -> "搜索在线中文字幕…"
                                },
                                color = if (isSel) Color.Yellow else Color(0xCCFFFFFF),
                                fontSize = 16.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal
                            )
                            if (isSel) {
                                Spacer(Modifier.weight(1f))
                                Text("✓", color = Color.Yellow, fontSize = 16.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 从 Uri 读取视频文件名（content:// 取 DISPLAY_NAME，否则取最后路径段） */
private fun resolveDisplayName(context: Context, uri: Uri): String {
    if (uri.scheme == "content") {
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx) ?: ""
                }
            }
        }
    }
    return uri.lastPathSegment ?: uri.toString()
}

@Composable
private fun RemoteHint(
    items: List<Pair<String, String>>,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .background(
                Color.Black.copy(alpha = 0.45f),
                RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(22.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items.forEach { (key, desc) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Text(
                        text = key,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = desc,
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.85f)
                )
            }
        }
    }
}

/** 面板内的动作按钮：可聚焦（遥控器 D-pad 导航）+ 点击/确定键触发 */
@Composable
private fun PanelActionButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Box(
        modifier = modifier
            .scale(if (isFocused) 1.06f else 1.0f)
            .background(
                if (isFocused) Color(0xFF29B6F6) else Color(0xFF4FC3F7),
                RoundedCornerShape(6.dp)
            )
            .focusable(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(text, color = Color.Black, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

/**
 * 外部 App 唤起播放前的「保存到收藏」面板：
 * - 展示流媒体 URL（带复制按钮）
 * - 频道名称可编辑输入（默认取文件名/路径段）
 * - OK：保存到收藏（重名自动加数字后缀）；Cancel：不保存
 * - 两者都会关闭面板并开始播放
 */
@Composable
private fun ExternalAddPanel(
    url: String,
    defaultName: String,
    onOk: (String) -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    var fieldValue by remember { mutableStateOf(defaultName) }
    var fieldFocused by remember { mutableStateOf(false) }
    val fieldFocusedRef by rememberUpdatedState(fieldFocused)
    var imeVisible by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    var copied by remember { mutableStateOf(false) }

    // 进入即聚焦输入框：requestFocus() 返回 Success 不代表焦点真的到达 BasicTextField
    // 内部 focusable 节点，必须用 onFocusChanged 确认；未确认则重试（参考 SidePanel 搜索框）。
    LaunchedEffect(Unit) {
        for (i in 0 until 15) {
            kotlinx.coroutines.delay(if (i == 0) 150 else 100)
            if (fieldFocusedRef) break
            runCatching { focusRequester.requestFocus() }
        }
        if (fieldFocusedRef) keyboard?.show()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.6f))
            // 用 onKeyEvent（上浮阶段）而非 onPreviewKeyEvent 处理返回键：
            // 让输入框先有机会消费返回键来收起输入法，输入法已收起时才关闭面板。
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    (event.key == Key.Back || event.key == Key.Escape)
                ) {
                    keyboard?.hide()
                    onCancel()
                    true
                } else false
            },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = Color(0xFF1E1E1E),
            shape = RoundedCornerShape(12.dp),
            tonalElevation = 4.dp
        ) {
            Column(
                modifier = Modifier
                    .widthIn(min = 320.dp, max = 560.dp)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("外部媒体源", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)

                // URL + 复制
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        url,
                        color = Color(0xFFB0B0B0),
                        fontSize = 12.sp,
                        maxLines = 2,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    PanelActionButton(if (copied) "已复制" else "复制") {
                        clipboard.setPrimaryClip(ClipData.newPlainText("url", url))
                        copied = true
                    }
                }

                // 频道名称输入：用 String + 不拦截按键，完全交给系统 IME 处理输入。
                // 参考 SidePanel 搜索框：focusRequester + focusable 必须放在 BasicTextField 自身上，
                // 否则 requestFocus() 返回 Success 但焦点无法到达 BasicTextField 内部 focusable 节点。
                Text("频道名称", color = Color(0xFFB0B0B0), fontSize = 13.sp)
                BasicTextField(
                    value = fieldValue,
                    onValueChange = { fieldValue = it },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .focusRequester(focusRequester)
                        .focusable()
                        .background(Color(0xFF2A2A2A), RoundedCornerShape(6.dp))
                        .border(
                            width = if (fieldFocused) 2.dp else 1.dp,
                            color = if (fieldFocused) Color(0xFF4C9AFF) else Color(0xFF3A3A3A),
                            shape = RoundedCornerShape(6.dp)
                        )
                        .padding(10.dp)
                        .onFocusChanged {
                            fieldFocused = it.isFocused
                            if (it.isFocused) {
                                keyboard?.show()
                                imeVisible = true
                            } else {
                                keyboard?.hide()
                                imeVisible = false
                            }
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            // 返回键：输入法可见时先收起输入法（不关闭面板），否则交给面板处理取消
                            if (event.key == Key.Back || event.key == Key.Escape) {
                                if (imeVisible) {
                                    keyboard?.hide()
                                    imeVisible = false
                                    return@onPreviewKeyEvent true
                                }
                                return@onPreviewKeyEvent false
                            }
                            // 方向键：上下移动焦点到按钮（用 onPreviewKeyEvent 在 BasicTextField 内部
                            // 消费方向键之前拦截，显式调用 focusManager.moveFocus 确保焦点导航生效）
                            when (event.key) {
                                Key.DirectionUp -> {
                                    focusManager.moveFocus(FocusDirection.Up)
                                    return@onPreviewKeyEvent true
                                }
                                Key.DirectionDown -> {
                                    focusManager.moveFocus(FocusDirection.Down)
                                    return@onPreviewKeyEvent true
                                }
                                else -> return@onPreviewKeyEvent false
                            }
                        },
                    textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                    cursorBrush = SolidColor(Color(0xFF4C9AFF)),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { onOk(fieldValue) }
                    )
                )

                Row(
                    horizontalArrangement = Arrangement.End,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    PanelActionButton("取消") { onCancel() }
                    Spacer(Modifier.width(12.dp))
                    PanelActionButton("OK 收藏") { onOk(fieldValue) }
                }
            }
        }
    }
}

/** 在已存在名称集合中生成唯一名称：重名时追加 " 2" / " 3" … */
private fun uniqueName(desired: String, existing: List<String>): String {
    if (desired !in existing) return desired
    var i = 2
    while ("$desired $i" in existing) i++
    return "$desired $i"
}