package com.beichen.polaris.ui

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.agent.HoldStop
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 停止按钮（§11.17.4 (2)）：触控 48dp / 视觉 40dp，error 底 + 停止图标；
 * **按住满 [HoldStop.HOLD_MS] 才触发停止，按住时画一圈，中途松手取消**。
 *
 * 为什么不是点一下：它就在输入栏边上，误触一下会把跑了一半的任务直接取消，
 * 而且停止没有「恢复」——下一条「继续」是重新开始。判定在零 Android 的 [HoldStop]，
 * 这里只搬手势与画圈：
 *  - 按住时每 16ms 更新进度，绕按钮画弧（[HoldStop.sweepDegrees]）；
 *  - 满一秒才调 [onClick]，随后松手不再提示；
 *  - 没按满就松手，进度归零并 Toast 一句 [HoldStop.hint]（只提示，不做任何动作）。
 */
@Composable
internal fun ChatStopButton(onClick: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentOnClick by rememberUpdatedState(onClick)
    var heldMs by remember { mutableLongStateOf(0L) }
    val scale by animateFloatAsState(
        targetValue = if (heldMs > 0L) 0.97f else 1f,
        animationSpec = AkMotionPress
    )
    val ringColor = MaterialTheme.colorScheme.error
    Box(
        modifier = Modifier
            .size(AgentDimens.touchTarget)
            .scale(scale)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        var fired = false
                        val job = scope.launch {
                            val start = System.nanoTime()
                            while (isActive) {
                                val elapsed = (System.nanoTime() - start) / 1_000_000L
                                if (HoldStop.completed(elapsed)) {
                                    fired = true
                                    heldMs = 0L
                                    currentOnClick()
                                    break
                                }
                                heldMs = elapsed
                                delay(16)
                            }
                        }
                        tryAwaitRelease()
                        job.cancel()
                        heldMs = 0L
                        if (!fired) {
                            scope.launch {
                                Toast.makeText(context, HoldStop.hint(), Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (heldMs > 0L) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 2.dp.toPx()
                val inset = stroke / 2f
                val arcSize = Size(size.width - stroke, size.height - stroke)
                val topLeft = Offset(inset, inset)
                drawArc(
                    color = ringColor.copy(alpha = 0.22f),
                    startAngle = -90f,
                    sweepAngle = HoldStop.RING_DEGREES,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(stroke)
                )
                drawArc(
                    color = ringColor,
                    startAngle = -90f,
                    sweepAngle = HoldStop.sweepDegrees(heldMs),
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(stroke, cap = StrokeCap.Round)
                )
            }
        }
        Box(
            modifier = Modifier
                .size(AgentDimens.topBarButtonVisual)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.error),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.Stop,
                contentDescription = "停止（按住 1 秒）",
                tint = MaterialTheme.colorScheme.onError,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
