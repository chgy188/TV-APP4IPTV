package com.example.composedtv.ui.components

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.text.Cue
import androidx.media3.ui.SubtitleView
import com.example.composedtv.asr.LiveSubtitleUi

/**
 * 字幕条：直接复用 ExoPlayer 原生 [SubtitleView] 渲染，与内嵌字幕轨同一套绘制器。
 *
 * PlayerView 的 exo_subtitles 也是 [SubtitleView]（match_parent，调用
 * setUserDefaultStyle() / setUserDefaultTextSize()）：
 * - 默认 CaptionStyleCompat.DEFAULT：白字 + 黑色描边、透明底；
 * - 字号 = DEFAULT_TEXT_SIZE_FRACTION(0.0533) * 视图高度；
 * - 底部留白 = DEFAULT_BOTTOM_PADDING_FRACTION(0.08) * 视图高度。
 * 因此实时识别字幕、应用层在线字幕与流内嵌字幕在字体、字号、描边、位置天然一致，
 * 无需再手工猜 Compose 的 sp/dp 值。
 *
 * [bottomPadding] 仅在需要抬升字幕（如点播控制条展开）时额外增加底部间距；
 * 直播传 0.dp 即为原生内嵌字幕的精确位置。
 */
@Composable
fun BoxScope.SubtitleBar(text: String, bottomPadding: Dp) {
    AndroidView(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = bottomPadding),
        factory = { ctx ->
            SubtitleView(ctx).apply {
                setUserDefaultStyle()
                setUserDefaultTextSize()
            }
        },
        update = { view ->
            if (view.tag == text) return@AndroidView
            view.tag = text
            view.setCues(
                if (text.isBlank()) emptyList()
                else listOf(Cue.Builder().setText(text).build())
            )
        }
    )
}

/**
 * 实时英文字幕悬浮层：单行/两行，按「播放器媒体时间」取字幕。
 *
 * 时间轴对齐策略：
 * - 已确认句子带 [startMs, endMs] 的媒体时间窗（endMs = 确认时刻 + 停留时间）；
 * - 每帧传入当前播放位置 [positionMs]，只取窗口覆盖当前位置的那一条 → 字幕不会滞留、
 *   暂停时停住不消失、seek/切台后旧字幕不再串到新画面上；
 * - 识别中间结果（partial）优先显示，让「正在说的话」立刻上屏；
 * - 拿不到播放位置（positionMs <= 0，尚未起播）时退化成「最近一句」模式。
 *
 * 视觉与位置复用 [SubtitleBar]，状态提示独立放在字幕上方，不挤占字幕位置。
 */
@Composable
fun BoxScope.LiveSubtitleOverlay(
    ui: LiveSubtitleUi,
    positionMs: Long,
    bottomPadding: Dp
) {
    if (!ui.enabled) return

    val activeCue = if (positionMs > 0L) {
        ui.cues.lastOrNull { positionMs >= it.startMs && positionMs <= it.endMs }
    } else {
        null
    }

    val liveText = when {
        // 正在说的话优先，保证「说出来就上屏」
        ui.partial.isNotBlank() -> ui.partial
        // 没有进行中的识别结果 → 用时间轴里覆盖当前位置的那一句
        activeCue != null -> activeCue.text
        // 没有时钟的降级模式：显示最近一句
        positionMs <= 0L && ui.lines.isNotEmpty() -> ui.lines.joinToString("\n")
        else -> ""
    }

    val showStatus = liveText.isBlank() && ui.statusText.isNotBlank() &&
            (!ui.active || ui.downloading || ui.error != null)

    if (liveText.isNotBlank()) {
        SubtitleBar(liveText, bottomPadding)
    }

    if (showStatus) {
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottomPadding + 72.dp),
            color = Color.Black.copy(alpha = 0.72f),
            shape = RoundedCornerShape(20.dp)
        ) {
            Text(
                text = ui.statusText,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                color = if (ui.error != null) Color(0xFFFF8A80) else Color(0xFFEEEEEE),
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}
