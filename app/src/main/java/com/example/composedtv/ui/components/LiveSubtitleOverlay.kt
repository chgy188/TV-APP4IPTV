package com.example.composedtv.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.composedtv.asr.LiveSubtitleUi

/**
 * 实时英文字幕悬浮层：单行，按「播放器媒体时间」取字幕。
 *
 * 时间轴对齐策略：
 * - 已确认句子带 [startMs, endMs] 的媒体时间窗（endMs = 确认时刻 + 停留时间）；
 * - 每帧传入当前播放位置 [positionMs]，只取窗口覆盖当前位置的那一条 → 字幕不会滞留、
 *   暂停时停住不消失、seek/切台后旧字幕不再串到新画面上；
 * - 识别中间结果（partial）优先显示，让「正在说的话」立刻上屏；
 * - 拿不到播放位置（positionMs <= 0，尚未起播）时退化成「最近一句」模式。
 *
 * 视觉：白字加粗 24sp + 86% 黑底，最多两行，底部居中。
 */
@Composable
fun LiveSubtitleOverlay(
    ui: LiveSubtitleUi,
    positionMs: Long,
    modifier: Modifier = Modifier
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

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (liveText.isNotBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(0.94f),
                color = Color.Black.copy(alpha = 0.86f),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    text = liveText,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
        }

        if (showStatus) {
            Surface(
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
}
