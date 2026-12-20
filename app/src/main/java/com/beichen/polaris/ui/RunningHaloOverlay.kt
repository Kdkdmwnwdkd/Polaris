package com.beichen.polaris.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.agent.RunningHalo
import kotlinx.coroutines.isActive

/**
 * §11.17.4 (1)：屏幕四周一圈光带的绘制层。
 *
 * 只接 [RunningHalo.Mode]（不持 ViewModel、不读业务状态）：什么时候该亮由组装根算，
 * 数值口径由零 Android 的 [RunningHalo] 定，这里只负责把数值落到 Canvas：
 *  - [RunningHalo.Mode.OFF]：**不组合任何节点**（不是画一圈全透明——那是白开一层全屏画布）；
 *  - [RunningHalo.Mode.RUNNING]：逐帧推进，呼吸不透明度走 `RunningHalo.alphaAt`（三角波）；
 *  - [RunningHalo.Mode.WAITING]：常亮谷值，**不跑帧回调**（省电，也不会看着像还在操作）。
 *
 * 四条边各画两层（12dp 外晕 + 3dp 实带），由屏幕边缘向内渐隐；Canvas 不挂任何手势，
 * 光带只是「余光可见」的提示——不拦触摸、不抢焦点、不进读屏语义。
 */
@Composable
internal fun RunningHaloOverlay(mode: RunningHalo.Mode) {
    if (mode == RunningHalo.Mode.OFF) return
    val running = mode == RunningHalo.Mode.RUNNING

    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        elapsedMs = 0L
        val start = System.nanoTime()
        while (isActive) {
            withFrameNanos { }
            elapsedMs = (System.nanoTime() - start) / 1_000_000L
        }
    }

    val alpha = RunningHalo.alphaAt(mode, if (running) elapsedMs else 0L)
    val base = MaterialTheme.colorScheme.primary
    val density = LocalDensity.current
    val edgePx = with(density) { RunningHalo.EDGE_DP.dp.toPx() }
    val glowPx = with(density) { RunningHalo.GLOW_DP.dp.toPx() }

    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val solid = base.copy(alpha = alpha)
        val soft = base.copy(alpha = alpha * RunningHalo.GLOW_ALPHA_RATIO)
        val clear = base.copy(alpha = 0f)

        // 顶部：外晕 + 实带，从上缘（最亮）向屏幕内渐隐
        drawRect(Brush.verticalGradient(listOf(soft, clear), 0f, glowPx), Offset.Zero, Size(w, glowPx))
        drawRect(Brush.verticalGradient(listOf(solid, clear), 0f, edgePx), Offset.Zero, Size(w, edgePx))
        // 底部
        drawRect(Brush.verticalGradient(listOf(clear, soft), h - glowPx, h), Offset(0f, h - glowPx), Size(w, glowPx))
        drawRect(Brush.verticalGradient(listOf(clear, solid), h - edgePx, h), Offset(0f, h - edgePx), Size(w, edgePx))
        // 左侧
        drawRect(Brush.horizontalGradient(listOf(soft, clear), 0f, glowPx), Offset.Zero, Size(glowPx, h))
        drawRect(Brush.horizontalGradient(listOf(solid, clear), 0f, edgePx), Offset.Zero, Size(edgePx, h))
        // 右侧
        drawRect(Brush.horizontalGradient(listOf(clear, soft), w - glowPx, w), Offset(w - glowPx, 0f), Size(glowPx, h))
        drawRect(Brush.horizontalGradient(listOf(clear, solid), w - edgePx, w), Offset(w - edgePx, 0f), Size(edgePx, h))
    }
}
