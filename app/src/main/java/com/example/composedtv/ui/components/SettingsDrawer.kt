package com.example.composedtv.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.ripple.rememberRipple
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.composedtv.asr.AsrEngineMode
import com.example.composedtv.viewmodel.OnlineSubtitleSettingMode
import com.example.composedtv.viewmodel.PlaybackSettings
import com.example.composedtv.viewmodel.PlaybackSettingOptions
import com.example.composedtv.viewmodel.RendererMode
import com.example.composedtv.viewmodel.StartChannelMode
import com.example.composedtv.viewmodel.SubtitleSource

/** 一个设置分组：右侧菜单一项 → 左侧一组选项 */
private data class SettingGroupDef(
    val title: String,
    /** 选项：显示文案 → 点击动作 */
    val options: List<Pair<String, () -> Unit>>,
    /** 当前选中项索引（单选组）；动作组传 null */
    val selectedIndex: Int?,
    /** 选项上方的补充说明（如字幕模型状态），无则不显示 */
    val note: String? = null
)

/**
 * 右侧配置抽屉：遥控器 MENU 唤出，调整播放参数。
 *
 * 布局：右侧窄菜单（分组）+ 左侧选项，符合 TV/移动端通用的「导航在右」习惯。
 * 面板宽度压到 420dp，只占屏幕右缘一条，不遮挡画面主体。
 *
 * @param isGuest 游客模式：不显示「首播频道」分组（游客固定续播上次退出的频道）
 * @param onDismiss 点击面板外（画面区域）收起：手机触屏用它，遥控器仍可用返回/MENU
 */
@Composable
fun SettingsDrawer(
    visible: Boolean,
    settings: PlaybackSettings,
    onDirectTimeoutChange: (Long) -> Unit,
    onProxyTimeoutChange: (Long) -> Unit,
    onRendererChange: (RendererMode) -> Unit,
    onSmoothPriorityChange: (Boolean) -> Unit = {},
    onAutoAvSyncChange: (Boolean) -> Unit = {},
    // ===== 首播频道（仅登录用户） =====
    isGuest: Boolean = false,
    onStartChannelModeChange: (StartChannelMode) -> Unit = {},
    // ===== 字幕来源（自动 / 内置 / 实时识别 / 关闭，四选一互斥） =====
    onSubtitleSourceChange: (SubtitleSource) -> Unit = {},
    // ===== 实时识别英文字幕翻译为中文 =====
    onTranslateToChineseChange: (Boolean) -> Unit = {},
    // ===== 在线中文字幕（自动备播注入 / 手动 CC 触发 / 关闭） =====
    onOnlineSubtitleModeChange: (OnlineSubtitleSettingMode) -> Unit = {},
    onAsrEngineChange: (AsrEngineMode) -> Unit = {},
    onAsrModelDownload: () -> Unit = {},
    onAsrModelDelete: () -> Unit = {},
    asrStatusText: String = "",
    asrModelReady: Boolean = false,
    asrDownloading: Boolean = false,
    asrDownloadPercent: Int = -1,
    asrModelApproxMb: Int = 69,
    // ===== 节目单（频道表） =====
    onRefreshProgramGuide: () -> Unit = {},
    guideStatusText: String = "",
    // ===== 诊断（无 ADB 环境调试用） =====
    diagEnabled: Boolean = false,
    onToggleDiag: () -> Unit = {},
    onResetDiag: () -> Unit = {},
    /** 点击面板外收起（手机触屏） */
    onDismiss: () -> Unit = {}
) {
    // 分组定义：随设置值与诊断状态变化重建（回调本身稳定，不列入 key 避免无谓重建）
    val groups = remember(
        settings.directTimeoutMs, settings.proxyTimeoutMs,
        settings.rendererMode, settings.startChannelMode, settings.smoothPriority,
        settings.autoAvSync, settings.subtitleSource, settings.translateToChinese,
        settings.onlineSubtitleMode, settings.asrEngineMode,
        isGuest, diagEnabled, guideStatusText,
        asrStatusText, asrModelReady, asrDownloading, asrDownloadPercent, asrModelApproxMb
    ) {
        listOfNotNull(
            // 字幕来源置于首项：打开设置抽屉默认聚焦，方便快速切换自动/内置/实时/关闭
            SettingGroupDef(
                title = "字幕来源",
                options = PlaybackSettingOptions.subtitleSourceOptions.map { (source, label) ->
                    label to { onSubtitleSourceChange(source) }
                },
                selectedIndex = PlaybackSettingOptions.subtitleSourceOptions
                    .indexOfFirst { it.first == settings.subtitleSource }.coerceAtLeast(0)
            ),
            // 仅在可能启用实时识别时显示翻译开关；失败静默回退英文，不影响识别与内置字幕
            if (settings.subtitleSource == SubtitleSource.LIVE ||
                settings.subtitleSource == SubtitleSource.AUTO
            ) SettingGroupDef(
                title = "实时字幕翻译",
                note = "仅翻译已确认的英文句子；服务不可用时自动显示英文",
                options = listOf(
                    "翻译为中文" to { onTranslateToChineseChange(true) },
                    "保持英文" to { onTranslateToChineseChange(false) }
                ),
                selectedIndex = if (settings.translateToChinese) 0 else 1
            ) else null,
            // 游客没有收藏，首播固定为「上次退出频道」，无需该分组
            if (isGuest) null else SettingGroupDef(
                title = "首播频道",
                options = PlaybackSettingOptions.startChannelOptions.map { (mode, label) ->
                    label to { onStartChannelModeChange(mode) }
                },
                selectedIndex = PlaybackSettingOptions.startChannelOptions
                    .indexOfFirst { it.first == settings.startChannelMode }.coerceAtLeast(0)
            ),
            SettingGroupDef(
                title = "直连超时",
                options = PlaybackSettingOptions.directTimeoutOptions.map { (v, label) ->
                    label to { onDirectTimeoutChange(v) }
                },
                selectedIndex = PlaybackSettingOptions.directTimeoutOptions
                    .indexOfFirst { it.first == settings.directTimeoutMs }.coerceAtLeast(0)
            ),
            SettingGroupDef(
                title = "代理超时",
                options = PlaybackSettingOptions.proxyTimeoutOptions.map { (v, label) ->
                    label to { onProxyTimeoutChange(v) }
                },
                selectedIndex = PlaybackSettingOptions.proxyTimeoutOptions
                    .indexOfFirst { it.first == settings.proxyTimeoutMs }.coerceAtLeast(0)
            ),
            SettingGroupDef(
                title = "渲染方式",
                options = PlaybackSettingOptions.rendererOptions.map { (mode, label) ->
                    label to { onRendererChange(mode) }
                },
                selectedIndex = PlaybackSettingOptions.rendererOptions
                    .indexOfFirst { it.first == settings.rendererMode }.coerceAtLeast(0)
            ),
            SettingGroupDef(
                title = "流畅优先",
                options = PlaybackSettingOptions.smoothPriorityOptions.map { (v, label) ->
                    label to { onSmoothPriorityChange(v) }
                },
                selectedIndex = PlaybackSettingOptions.smoothPriorityOptions
                    .indexOfFirst { it.first == settings.smoothPriority }.coerceAtLeast(0)
            ),
            SettingGroupDef(
                title = "音画同步",
                options = PlaybackSettingOptions.autoAvSyncOptions.map { (v, label) ->
                    label to { onAutoAvSyncChange(v) }
                },
                selectedIndex = PlaybackSettingOptions.autoAvSyncOptions
                    .indexOfFirst { it.first == settings.autoAvSync }.coerceAtLeast(0)
            ),
            SettingGroupDef(
                title = "在线中文字幕",
                note = "点播自动加载中文字幕；低内存盒子走安全链路（备播注入/界面叠加，不重建解码器）",
                options = PlaybackSettingOptions.onlineSubtitleOptions.map { (mode, label) ->
                    label to { onOnlineSubtitleModeChange(mode) }
                },
                selectedIndex = PlaybackSettingOptions.onlineSubtitleOptions
                    .indexOfFirst { it.first == OnlineSubtitleSettingMode.fromValue(settings.onlineSubtitleMode) }
                    .coerceAtLeast(0)
            ),
            // 选「实时识别」或「自动」（无内置字幕时会自动回退实时识别）时才展示模型与引擎
            if (settings.subtitleSource == SubtitleSource.LIVE ||
                settings.subtitleSource == SubtitleSource.AUTO
            ) SettingGroupDef(
                title = "字幕模型",
                options = listOf(
                    (when {
                        asrDownloading && asrDownloadPercent >= 0 -> "下载中 $asrDownloadPercent%"
                        asrDownloading -> "下载中…"
                        asrModelReady -> "重新下载"
                        else -> "下载模型"
                    }) to onAsrModelDownload,
                    "删除缓存" to onAsrModelDelete
                ),
                selectedIndex = -1,
                note = if (asrStatusText.isNotBlank()) asrStatusText
                else "约 $asrModelApproxMb MB · 需联网下载"
            ) else null,
            if (settings.subtitleSource == SubtitleSource.LIVE ||
                settings.subtitleSource == SubtitleSource.AUTO
            ) SettingGroupDef(
                title = "字幕引擎",
                options = PlaybackSettingOptions.asrEngineOptions.map { (mode, label) ->
                    label to { onAsrEngineChange(mode) }
                },
                selectedIndex = PlaybackSettingOptions.asrEngineOptions
                    .indexOfFirst { it.first == settings.asrEngineMode }.coerceAtLeast(0)
            ) else null,
            SettingGroupDef(
                title = "节目单",
                options = listOf("刷新节目单" to onRefreshProgramGuide),
                // 动作组：无选中态，仅作可执行项
                selectedIndex = -1,
                note = guideStatusText.ifBlank {
                    "后台节目单有变动时点此拉取最新列表，不影响正在播放"
                }
            ),
            SettingGroupDef(
                title = "诊断选项",
                options = listOf(
                    (if (diagEnabled) "HUD：开" else "HUD：关") to onToggleDiag,
                    "复位计数" to onResetDiag
                ),
                // 动作组：用「是否开启」作为选中态，仅作视觉提示
                selectedIndex = if (diagEnabled) 0 else -1
            )
        )
    }

    /** 当前选中的分组索引（右侧菜单高亮项） */
    var selectedGroup by remember { mutableIntStateOf(0) }
    // 每次打开都回到第一个分组，避免上次停在字幕/诊断分组时一进来就是别的选项
    LaunchedEffect(visible) {
        if (visible) selectedGroup = 0
    }

    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally(initialOffsetX = { it }),
        exit = slideOutHorizontally(targetOffsetX = { it })
    ) {
        // 打开后把焦点交给左侧选项列表（内容已在 AnimatedVisibility 内 attach，请求更可靠）
        val leftFocusRequester = remember { FocusRequester() }
        // ← → 在两列之间切换用：菜单列 / 选项列各一个
        val menuFocusRequester = remember { FocusRequester() }
        val optionsFocusRequester = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(150)
            runCatching { leftFocusRequester.requestFocus() }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                // 不铺压暗蒙版：面板弹出时画面保持原亮度，只留一个透明层接点击
                // 点击画面区域直接收起（手机触屏的常规交互）。
                // 面板内部有自己的 pointerInput 消费事件，点选项不会穿透到这里。
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { onDismiss() })
                },
            contentAlignment = Alignment.CenterEnd
        ) {
            // 面板宽度随内容自适应：选项列按「最长文案」量宽，菜单列按分组名量宽
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val current = groups.getOrNull(selectedGroup)
            fun measureWidthPx(text: String, sizeSp: Float): Int =
                measurer.measure(text, TextStyle(fontSize = sizeSp.sp, fontWeight = FontWeight.Normal)).size.width

            val optionTextMaxPx = buildList {
                current?.options?.forEach { add(measureWidthPx(it.first, 13f)) }
                add(measureWidthPx(current?.title.orEmpty(), 11f))
                current?.note?.let { add(measureWidthPx(it, 10f)) }
            }.maxOrNull() ?: 0
            val optionsWidth = with(density) { optionTextMaxPx.toDp() }
                .plus(26.dp) // 选项行左右内边距 10+10，再留 6 呼吸位
                .coerceAtLeast(96.dp)

            val menuTextMaxPx = groups.maxOfOrNull { measureWidthPx(it.title, 12f) } ?: 0
            val menuWidth = with(density) { menuTextMaxPx.toDp() }
                .plus(22.dp) // 菜单行左右内边距 8+8，再留 6
                .coerceAtLeast(56.dp)

            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .wrapContentWidth(Alignment.End)
                    .clip(RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp))
                    .background(Color(0xFF1A1A1A))
                    .border(
                        width = 1.dp,
                        color = Color(0xFF444444),
                        shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp)
                    )
                    // 吃掉内容卡片区内的所有指针事件（含列表项间隙、右侧菜单留白、内边距），
                    // 否则这些区域不消费点击会冒泡到外层遮罩，被当成「点画面」而收起。
                    // 用 pointerInput 而非 clickable，避免内容容器变成可聚焦节点、
                    // 干扰 D-pad 在两组列表间的焦点导航。
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { /* 内容区内点击：不关闭 */ })
                    }
                    .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 标题（不再挂操作提示文案，发现不了就当按 MENU/返回试一次）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        Icons.Filled.Settings,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Text("播放设置", color = Color.White, fontSize = 17.sp)
                }

                // ===== 主体：左侧选项 / 右侧分组菜单 =====
                // 注意不能 fillMaxWidth：两列都是固定宽度，这里必须 wrapContent，
                // 否则外层 wrapContentWidth 会被「填满可用宽度」的子项撑成整屏。
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .wrapContentWidth(Alignment.Start),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    // 左侧：当前分组的选项（主操作区），宽度按最长文案自适应
                    Column(
                        modifier = Modifier
                            .width(optionsWidth)
                            .fillMaxHeight()
                            // 右键：显式跳到右侧菜单列（部分设备的 2D 焦点搜索不稳，这里兜底）
                            .onPreviewKeyEvent { e ->
                                if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionRight) {
                                    runCatching { menuFocusRequester.requestFocus() }.isSuccess
                                } else false
                            }
                    ) {
                        // 一行灰色小标题，说明这列选项属于哪个分组
                        Text(
                            text = current?.title.orEmpty(),
                            color = Color(0xFF8A8A8A),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 2.dp, end = 2.dp, bottom = 4.dp)
                        )
                        if (current?.note != null) {
                            Text(
                                text = current.note,
                                color = Color(0xFF6E6E6E),
                                fontSize = 10.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 2.dp, end = 2.dp, bottom = 4.dp)
                            )
                        }
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .focusRequester(optionsFocusRequester),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            if (current != null) {
                                itemsIndexed(current.options) { idx, (label, action) ->
                                    val selected = current.selectedIndex?.takeIf { it >= 0 } ?: 0
                                    SettingOptionItem(
                                        label = label,
                                        isSelected = idx == current.selectedIndex,
                                        onClick = action,
                                        // 焦点落在「当前生效值」上，而不是第一项
                                        focusRequester = if (idx == selected) leftFocusRequester else null
                                    )
                                }
                            }
                        }
                    }

                    // 细竖线，把「选项」和「分组菜单」视觉上分开
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(Color(0xFF303030))
                    )

                    // 右侧：分组菜单（窄列，短词）
                    LazyColumn(
                        modifier = Modifier
                            .width(menuWidth)
                            .fillMaxHeight()
                            .focusRequester(menuFocusRequester)
                            // 左键：回到左侧选项列
                            .onPreviewKeyEvent { e ->
                                if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionLeft) {
                                    runCatching { optionsFocusRequester.requestFocus() }.isSuccess
                                } else false
                            },
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        itemsIndexed(groups) { idx, group ->
                            SettingOptionItem(
                                label = group.title,
                                isSelected = idx == selectedGroup,
                                onClick = { selectedGroup = idx },
                                compact = true
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 单个可聚焦列表项（左侧选项 / 右侧菜单共用），风格对齐 SidePanel 的 PanelItem。
 *
 * @param compact 窄列（右侧分组菜单）用：更小的内边距与字号
 */
@Composable
private fun SettingOptionItem(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    compact: Boolean = false
) {
    var focused by remember { mutableStateOf(false) }
    val scale = if (focused) 1.03f else 1.0f
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .onFocusChanged { focused = it.isFocused }
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = rememberRipple(),
                onClick = onClick
            ),
        shape = RoundedCornerShape(6.dp),
        color = when {
            focused -> MaterialTheme.colorScheme.primaryContainer
            isSelected -> MaterialTheme.colorScheme.surfaceVariant
            else -> Color.Transparent
        },
        contentColor = if (focused) MaterialTheme.colorScheme.onPrimaryContainer
        else MaterialTheme.colorScheme.onSurface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = if (compact) 8.dp else 10.dp,
                    vertical = if (compact) 6.dp else 7.dp
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = label,
                fontSize = if (compact) 12.sp else 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (isSelected && !focused) MaterialTheme.colorScheme.primary
                else Color.Unspecified,
                modifier = Modifier.weight(1f)
            )
        }
    }
}
