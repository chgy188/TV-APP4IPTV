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
 * 实时英文字幕悬浮层：只显示「当前这一句」，不做已确认句子的上屏滞留。
 *
 * - 有中间结果（partial）就显示它，随识别不断刷新，像真正的实时字幕；
 * - 中间结果为空时，保留最近一条已确认句子（避免句子之间出现空档闪烁）；
 * - 白字加粗 + 深色底（85% 黑），两行以内，底部居中。
 * 未出字时只在下载/初始化/错误状态下显示一枚状态提示，避免常驻遮挡画面。
 */
@Composable
fun LiveSubtitleOverlay(
    ui: LiveSubtitleUi,
    modifier: Modifier = Modifier
) {
    if (!ui.enabled) return

    // 当前要显示的「活的」那一句：优先中间结果，否则用最近一条确认句兜底
    val liveText = when {
        ui.partial.isNotBlank() -> ui.partial
        ui.lines.isNotEmpty() -> ui.lines.last()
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
