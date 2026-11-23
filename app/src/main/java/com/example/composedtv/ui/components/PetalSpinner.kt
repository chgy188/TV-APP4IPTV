package com.example.composedtv.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 花瓣状 Spinner（纯 Compose 绘制，无图片资源）。
 *
 * 8 片细长花瓣绕中心旋转，亮度沿圆周递减，转起来就像「一朵花在自转」，
 * 适合放在纯黑背景的起播/缓冲画面上，比默认 CircularProgressIndicator 更克制。
 *
 * @param size 整体直径
 * @param color 花瓣颜色（默认白色）
 * @param petalCount 花瓣数量，越多越细密
 */
@Composable
fun PetalSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 46.dp,
    color: Color = Color.White,
    petalCount: Int = 8
) {
    val transition = rememberInfiniteTransition(label = "petal_spinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "petal_angle"
    )

    Canvas(modifier = modifier.size(size)) {
        val center = Offset(this.size.width / 2f, this.size.height / 2f)
        val radius = this.size.minDimension / 2f
        val petalLength = radius * 0.42f
        val petalWidth = radius * 0.115f
        val innerRadius = radius * 0.26f

        // 整体缓慢自转：让「尾巴」绕圈跑，形成转动感
        rotate(degrees = angle, pivot = center) {
            repeat(petalCount) { i ->
                val step = 360f / petalCount
                // 第 i 片在最暗，最后一片最亮 → 旋转时亮度沿圆周流动
                val t = (i + 1).toFloat() / petalCount
                val alpha = 0.10f + 0.90f * t * t
                rotate(degrees = step * i, pivot = center) {
                    drawRoundRect(
                        color = color.copy(alpha = alpha),
                        topLeft = Offset(
                            x = center.x - petalWidth / 2f,
                            y = center.y - innerRadius - petalLength
                        ),
                        size = Size(petalWidth, petalLength),
                        cornerRadius = CornerRadius(petalWidth / 2f, petalWidth / 2f)
                    )
                }
            }
        }
    }
}
