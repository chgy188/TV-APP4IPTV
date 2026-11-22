package com.example.composedtv

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.example.composedtv.data.remote.ApiClient
import kotlinx.coroutines.launch
import com.example.composedtv.ui.screens.LoginScreen
import com.example.composedtv.ui.screens.PlayerScreen
import com.example.composedtv.ui.screens.UserSelectionScreen
import com.example.composedtv.ui.theme.ComposedTVTheme
import com.example.composedtv.viewmodel.PlayerViewModel

/**
 * 屏幕导航状态
 */
sealed class Screen {
    object UserSelection : Screen()
    object Login : Screen()
    data class Player(val isGuest: Boolean) : Screen()
}

class MainActivity : ComponentActivity() {

    // 通过 Activity viewModels() 获取 ViewModel 实例，供 dispatchKeyEvent 兜底使用
    private val vm: PlayerViewModel by viewModels()

    // 当前屏幕引用（在 Composable 中同步更新），用于 dispatchKeyEvent 判断是否处于 Player 界面
    private var currentScreenRef: Screen = Screen.UserSelection
    private var lastBackPressTime = 0L
    // 是否由播放器返回到首页：为 true 时首页第一次返回即退出 APP
    private var cameFromPlayer = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 其他 App（文件管理器/浏览器）以 ACTION_VIEW 调起本 App 播放本地视频文件
        val externalUri: Uri? = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data
        if (externalUri != null) {
            Log.d("MainActivity", "外部视频打开: $externalUri")
        }

        // 保持屏幕常亮：阻止设备因闲置超时进入锁屏/屏保（TV IPTV 应用常驻前台场景）。
        // FLAG_KEEP_SCREEN_ON 由窗口系统自动管理，无需 WAKE_LOCK 权限，离开应用即失效。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // 沉浸式：内容延伸到状态栏/手势区下方，并隐藏系统栏，避免 Pad/Android 10+ 手势导航在底部露出浅色细边。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        // 捕获 Activity 引用，供下方 Compose 树（经 AppContent 间接渲染）回调退出 APP
        val self = this

        // 从播放器退回的首页：第一次返回即退出 APP；其他界面保留双击防误触
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (cameFromPlayer) {
                    finishAffinity()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressTime < 2000L) {
                    finishAffinity()
                } else {
                    lastBackPressTime = now
                    Toast.makeText(this@MainActivity, "再按一次返回键退出", Toast.LENGTH_SHORT).show()
                }
            }
        })

        setContent {
            ComposedTVTheme {
                AppContent(
                    viewModel = vm,
                    onScreenChanged = { screen ->
                        val prev = currentScreenRef
                        currentScreenRef = screen
                        // 从播放器退回首页：标记来源，使首页的第一次返回即退出 APP
                        cameFromPlayer = prev is Screen.Player && screen is Screen.UserSelection
                    },
                    onExitApp = { self.finishAffinity() },
                    externalUri = externalUri
                )
            }
        }
    }

    /**
     * 兜底按键处理：Activity 层 dispatchKeyEvent 能保证接收所有按键事件，
     * 即使 Compose 层因为焦点或 PlayerView 拦截导致确定键丢失，这里仍能捕获。
     * 仅在 Player 界面且侧边栏未显示时处理确定键，避免与侧边栏内部的确定键（选择频道）冲突。
     */
    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event != null) {
            val current = currentScreenRef
            if (current is Screen.Player) {
                val uiState = vm.uiState.value
                // 侧边栏 / 外部「保存到收藏」面板关闭时，拦截左右键的 DOWN 和 UP（防止系统焦点导航抢键）。
                // 外部面板打开时必须放行：否则 Compose 焦点系统收不到 D-pad，
                // 既无法把焦点移到「复制/取消/OK」按钮，也会把遥控器确定键吃掉导致系统输入法失效。
                if (!uiState.sidePanelVisible && !uiState.externalAddPanelVisible) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            // 点播(VOD)模式：左右键交给 Compose 处理（快退/快进），不在此拦截
                            if (vm.isVod.value) return super.dispatchKeyEvent(event)
                            // 设置抽屉打开时：左右键需在「左排分类 ↔ 右排选项」间导航，
                            // 不能拦截，否则既无法移动焦点，右键还会被误判为重载。
                            if (uiState.settingsVisible) return super.dispatchKeyEvent(event)
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                Log.d("MainActivity", "左键 → 发送收藏信号")
                                vm.sendToggleFavorite()
                            }
                            return true // 拦截 DOWN + UP，防止系统焦点导航抢键
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            // 点播(VOD)模式：左右键交给 Compose 处理（快退/快进），不在此拦截
                            if (vm.isVod.value) return super.dispatchKeyEvent(event)
                            // 同上：设置抽屉打开时不拦截，交由 Compose 焦点导航处理
                            if (uiState.settingsVisible) return super.dispatchKeyEvent(event)
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                Log.d("MainActivity", "右键 → 发送重载信号")
                                vm.sendManualReload()
                            }
                            return true
                        }
                        KeyEvent.KEYCODE_MENU -> {
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                Log.d("MainActivity", "菜单键 → 切换设置抽屉")
                                vm.toggleSettingsDrawer()
                            }
                            return true
                        }
                    }
                    // 确定键兜底：仅在侧边栏和设置抽屉都未显示时，才弹出左侧节目单。
                    // 设置抽屉打开时必须把确认键交给 Compose 焦点项（确认配置选项），不能拦截。
                    if (event.action == KeyEvent.ACTION_DOWN && !uiState.settingsVisible) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                // 点播(VOD)模式：确定/OK 交给 Compose 处理（暂停/播放），不在此打开侧边栏
                                if (vm.isVod.value) return super.dispatchKeyEvent(event)
                                vm.toggleSidePanelFromActivity()
                                return true
                            }
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
private fun AppContent(
    viewModel: PlayerViewModel,
    onScreenChanged: (Screen) -> Unit,
    onExitApp: () -> Unit,
    externalUri: Uri? = null
) {
    var screen by remember {
        mutableStateOf<Screen>(
            if (externalUri != null) Screen.Player(isGuest = true) else Screen.UserSelection
        )
    }
    val vm = viewModel
    val state by vm.uiState.collectAsState()
    val scope = rememberCoroutineScope()

    // 屏幕切换时同步到 Activity，供 dispatchKeyEvent 兜底判断使用
    LaunchedEffect(screen) {
        onScreenChanged(screen)
    }

    when (val s = screen) {
        is Screen.UserSelection -> {
            UserSelectionScreen(
                storedUsers = state.storedUsers,
                onSelectUser = { username ->
                    val user = vm.getStoredUser(username)
                    // 记住密码且已存 token：尝试免密直登；否则（含 token 过期）跳登录页输密码
                    if (user != null && user.rememberPwd && user.token.isNotEmpty()) {
                        scope.launch {
                            val ok = vm.autoLogin(user)
                            if (ok) screen = Screen.Player(isGuest = false)
                            else {
                                // 预填用户名（会清空提示），随后重新写入“已过期”提示供登录页展示
                                vm.prepareLoginWithUsername(username)
                                vm.setPendingLoginMessage("登录已过期，请重新输入密码")
                                screen = Screen.Login
                            }
                        }
                    } else {
                        vm.prepareLoginWithUsername(username)
                        screen = Screen.Login
                    }
                },
                onToggleRemember = { username -> vm.toggleRememberPwd(username) },
                onSelectGuest = {
                    vm.enterAsGuest()
                    screen = Screen.Player(isGuest = true)
                },
                onSelectLogin = {
                    vm.prepareLoginWithUsername(null)
                    screen = Screen.Login
                },
                onServerChanged = { vm.onServerChanged() }
            )
        }

        is Screen.Login -> {
            LoginScreen(
                vm = vm,
                lastLoginUsername = state.lastLoginUsername,
                defaultRememberMe = state.lastLoginUsername
                    ?.let { vm.getStoredUser(it)?.rememberPwd } ?: true,
                loginMessage = state.pendingLoginMessage,
                onLoginSuccess = {
                    screen = Screen.Player(isGuest = false)
                },
                onBack = {
                    screen = Screen.UserSelection
                }
            )
        }

        is Screen.Player -> {
            PlayerScreen(
                vm = vm,
                isGuest = s.isGuest,
                onExit = {
                    // 返回用户选择界面
                    screen = Screen.UserSelection
                },
                onExitApp = onExitApp,
                externalUri = externalUri
            )
        }
    }
}
