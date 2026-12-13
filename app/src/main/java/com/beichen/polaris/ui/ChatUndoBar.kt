package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.beichen.polaris.core.undo.UndoOffer
import android.widget.Toast
import kotlinx.coroutines.delay

/**
 * 对话页的撤销气泡（§11.21.3 未做项 ①）。
 *
 * 与编辑器的气泡是同一件事、同一套窗口规则（[com.beichen.polaris.core.undo.UndoWindow]），
 * 所以样式也保持一致：用户在两处看到的都是「动作 + 剩余秒数 + 撤销 / 不用」。
 *
 * 差别在多文件那一行：一回合改三个文件时气泡只有一个，必须明说「只撤这一份」——
 * 不说的话用户会以为三个都回去了，而那两份仍停在改过之后的状态里，且没有任何提示。
 */
@Composable
fun ChatUndoBar(
    offer: UndoOffer,
    extra: String?,
    onPeek: () -> Unit,
    onUndo: () -> Unit,
    onDismiss: () -> Unit
) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    // 倒计时：key 用备份 id，新写入会让旧 effect 结束、新 effect 从头计时。
    LaunchedEffect(offer.backupId) {
        while (true) {
            now = System.currentTimeMillis()
            onPeek()
            if (now >= offer.expiresAtMs) break
            delay(200)
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgentSpacing.space5, vertical = AgentSpacing.space2)
    ) {
        Column(
            Modifier.padding(
                start = AgentSpacing.space3,
                end = AgentSpacing.space2,
                top = 2.dp,
                bottom = 2.dp
            )
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val seconds = ((offer.remainingMs(now) + 999) / 1000).toInt()
                Text(
                    "${offer.label} · ${seconds} 秒内可撤",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.weight(1f)
                )
                AkTextButton(text = "撤销", onClick = onUndo)
                AkTextButton(text = "不用", onClick = onDismiss)
            }
            extra?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                )
            }
        }
    }
}

/**
 * 对话页上的挂载点：[ChatScreen] 只加一行调用，收集三个流 + 弹结果提示都在这里。
 *
 * 单独成 Composable 是为了行数冻结：`ChatScreen` 一行都加不了，而这里要
 * 三个 `collectAsStateWithLifecycle`（气泡、补充说明、结果提示）。
 */
@Composable
fun ChatUndoHost(facade: ChatUndoFacade) {
    val offer by facade.offer.collectAsStateWithLifecycle()
    val extra by facade.extra.collectAsStateWithLifecycle()
    val notice by facade.notice.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // §11.21.3 ③：常驻对齐。切会话、从别的页面回来、进程重启后第一次进对话页，
    // 都靠这一次次 sync 把「磁盘上的记录」变成「屏幕上的按钮」。
    // 250ms 是延迟与空转的折中；sync 在没有窗口时只读内存（磁盘只在启动后读一次），
    // 所以这里的循环不会带来持续 IO。
    LaunchedEffect(Unit) {
        while (true) {
            facade.sync()
            delay(250)
        }
    }

    // 结果只弹一次：弹完立刻清，避免重组时重复弹（撤销成功本身已经让气泡消失）。
    LaunchedEffect(notice) {
        notice?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            facade.clearNotice()
        }
    }

    offer?.let {
        ChatUndoBar(
            offer = it,
            extra = extra,
            onPeek = { facade.peek() },
            onUndo = { facade.take() },
            onDismiss = { facade.dismiss() }
        )
    }
}
