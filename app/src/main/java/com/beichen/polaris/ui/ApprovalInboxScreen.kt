package com.beichen.polaris.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.beichen.polaris.core.agent.ApprovalInbox
import kotlinx.coroutines.delay

/**
 * 审批待办（§11.17.8 (2)）：把「错过的确认」从一条只读记录变成一列能处理的待办。
 *
 * ## 为什么要有这一页
 *
 * 确认卡只等 30 秒；用户没在看屏幕时，那一次操作此前只留下日志和「没做的事」里
 * 一行灰字——回来既不知道刚才问了什么，也没法让它再做，只能自己重新说一遍。
 * 现在每次无人回应会落成一张待办：**10 分钟内**可以逐条选「让它重试」或「不用了」。
 *
 * ## 三条刻意写死的边界
 *
 * 1. **不在待办里学「以后别问」**：只能允许这一次或拒绝；审批记忆必须当场作
 *    （从过期待办追认长期豁免，等于替用户同意他当时没看到的东西）。
 * 2. **重试仍会再弹确认卡**：待办只是补一次同意并把那句话发回对话，不是替用户执行；
 *    见 [ApprovalInbox.retryMessage]。
 * 3. **不覆盖没发的草稿**：输入框里还有字时拦下并说明，用户不会因为点了待办丢掉打了一半的话。
 *
 * 只在内存里：关掉 App 就没了（待办绑着当时的对话与界面，重启后补做只会对着另一屏点）。
 */
@Composable
fun ApprovalInboxScreen(
    isRunning: () -> Boolean,
    hasDraft: () -> Boolean,
    hasConversation: (String) -> Boolean,
    onSwitchConversation: (String) -> Unit,
    onSetInput: (String) -> Unit,
    onSend: () -> Unit,
    onOpenChat: () -> Unit
) {
    val ctx = LocalContext.current
    val tickets by ApprovalInbox.open.collectAsStateWithLifecycle()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }

    // 每半秒推一次：倒计时走动 + 到点的待办自己过期（不依赖用户操作）。
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            ApprovalInbox.refresh(now)
            delay(500L)
        }
    }

    if (tickets.isEmpty()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            AkEmptyState(
                icon = Icons.Outlined.Inbox,
                title = "没有错过的确认",
                description = "确认卡 30 秒没人回应时，那一次操作会记在这里：10 分钟内可以选" +
                    "「让它重试」或「不用了」。只在这次打开 App 期间保留。"
            )
        }
        return
    }

    fun toast(text: String) = Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()

    fun retry(t: ApprovalInbox.Ticket) {
        // R14：屏幕只拿窄回调——运行态、草稿、会话目标都在点击那一刻向宿主现问。
        if (isRunning()) {
            toast("当前有任务在跑，等它结束再处理")
            return
        }
        if (hasDraft()) {
            toast("输入框里还有没发的内容，先发完或清空再处理待办")
            return
        }
        when (val r = ApprovalInbox.take(t.id, ApprovalInbox.Action.ALLOW, System.currentTimeMillis())) {
            is ApprovalInbox.Take.Allowed -> {
                val conv = t.conversationId
                if (conv.isNotBlank() && hasConversation(conv)) {
                    onSwitchConversation(conv)
                }
                onSetInput(ApprovalInbox.retryMessage(r.ticket))
                onSend()
                Toast.makeText(
                    ctx,
                    "已交回对话重试：${t.toolName}（还会再弹一次确认卡）",
                    Toast.LENGTH_LONG
                ).show()
                onOpenChat()
            }
            is ApprovalInbox.Take.Expired -> toast("已超过 10 分钟，这条待办过期了")
            is ApprovalInbox.Take.AlreadyDecided -> toast("这条已经处理过了")
            else -> toast("这条待办已经不在了")
        }
    }

    fun deny(t: ApprovalInbox.Ticket) {
        when (ApprovalInbox.take(t.id, ApprovalInbox.Action.DENY, System.currentTimeMillis())) {
            is ApprovalInbox.Take.Denied -> toast("已收口：这次不做了")
            is ApprovalInbox.Take.Expired -> toast("已超过 10 分钟，这条待办过期了")
            is ApprovalInbox.Take.AlreadyDecided -> toast("这条已经处理过了")
            else -> toast("这条待办已经不在了")
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = "确认卡 30 秒没人回应时，那一次操作会记在这里。10 分钟内可以逐条处理：" +
                "「让它重试」会回到对话重新发起这一步（仍会再弹一次确认卡）；" +
                "「不用了」只收口这一条，不会记成「以后别问」。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        tickets.forEach { t ->
            val left = ApprovalInbox.remainingSeconds(t, now)
            val repeatNote = if (t.repeats > 1) " · 累计 ${t.repeats} 次没人回应" else ""
            AkSectionCard(
                title = t.toolName,
                description = "还有 ${left} 秒过期$repeatNote"
            ) {
                Text(
                    text = t.summary.ifBlank { "（这次没有摘要）" },
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
                )
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    AkTextButton(
                        text = "不用了",
                        tint = MaterialTheme.colorScheme.error,
                        onClick = { deny(t) }
                    )
                    Spacer(Modifier.width(8.dp))
                    AkTextButton(
                        text = "让它重试",
                        onClick = { retry(t) }
                    )
                }
            }
        }

        Spacer(Modifier.height(26.dp))
        Text(
            text = "待办只留 10 分钟、只在这次打开 App 期间存在；过期后不能补批——一小时后" +
                "再点的「允许」，页面和金额都可能已经变了。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(32.dp))
    }
}
