package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.time.Monotonic
import kotlinx.coroutines.delay

/**
 * 流尾心跳那一行（总表 §5.3）。
 *
 * 判据全在 [HeartbeatPolicy]（零 Android），这里只做三件事：计时、每秒 tick、把「中断」送出去。
 *
 * ## 为什么用 [draft] / [reasoning] 当活动信号
 *
 * UI 层没有统一的「有新内容」信号——正文、思考、工具轨迹各走各的 StateFlow。
 * 与其在这里认三种变化，不如让调用方把长度传进来：**变了就是有新内容**，变了就重新计时。
 * 信号算粗了只会让心跳早一点晚一点出现，不会错报成「卡死」。
 *
 * ## 为什么不需要 running 入参
 *
 * 调用点在 `if (running)` 里面：这一轮一结束，整个 Composable 就从树上摘掉，
 * 计时协程随之取消，不会残留一行「已 21 秒无新内容」。
 */
@Composable
internal fun StreamHeartbeat(
    messageCount: Int,
    draft: String?,
    reasoning: String?,
    onInterrupt: () -> Unit,
    modifier: Modifier = Modifier
) {
    var lastActivityAt by remember { mutableLongStateOf(Monotonic.nowMs()) }
    var nowMs by remember { mutableLongStateOf(Monotonic.nowMs()) }

    LaunchedEffect(messageCount, draft?.length, reasoning?.length) {
        lastActivityAt = Monotonic.nowMs()
        nowMs = lastActivityAt
    }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = Monotonic.nowMs()
            delay(HeartbeatPolicy.TICK_MS)
        }
    }

    if (!HeartbeatPolicy.shouldShow(running = true, lastActivityAt, nowMs)) return

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = HeartbeatPolicy.text(nowMs - lastActivityAt),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(onClick = onInterrupt) {
            Text("中断", style = MaterialTheme.typography.bodySmall)
        }
    }
}
