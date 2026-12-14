package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.compensate.CompensationStore
import com.beichen.polaris.core.compensate.Compensation
import com.beichen.polaris.core.compensate.Note

/**
 * 「出了设备边界的事」（§11.20.5 的第二样：事后清单）。
 *
 * ## 这一页回答什么问题
 *
 * 不是「它做了什么」（运行日志已经有了），而是「**现在还能怎么办**」。
 * 付款、转账、发消息一旦出了这台手机，技术上撤不回来——设备内靠副本，
 * 设备外只能靠这张路线图。所以每条记录都带三样：怎么撤、找谁、还剩多久。
 *
 * ## 三条排版决定
 *
 * 1. **过期的留在原位，只把状态改口**。过期条目直接从列表消失，用户会以为记录
 *    丢了（判据库页同一条）；而且「我到底做没做过这件事」本身也是它会回答的问题。
 * 2. **对象原文照抄，不抹数字**。坑图页把数字抹成 `*` 是为了同一屏归一，
 *    这里反过来：两笔转账是两笔钱，抹掉就把它们合成一条。
 * 3. **「没有确定期限」不写成「永久有效」**。只有转账（24 小时）与聊天消息
 *    （多数 App 2 分钟）有写死的窗口；其余说「越早越好」，不编一个用户会照着做的数字。
 *
 * 这一页**只读 + 清空**：清单是发生过的事实，改一条就等于伪造账目。
 */
@Composable
fun CompensationScreen() {
    val ctx = LocalContext.current
    // 必须走单例：自己 new 一个账本，会让「清空」被下一次记一条时整表覆盖写回，
    // 那种坏法不报错，只是清了没用。
    val ledger = remember { CompensationStore.of(ctx.filesDir) }
    // 打开这一页的时刻固定下来：每帧取一次 now，倒计时会在屏幕上跳。
    val now = remember { System.currentTimeMillis() }
    var notes by remember { mutableStateOf(ledger.snapshot()) }
    var confirmClear by remember { mutableStateOf(false) }

    if (notes.isEmpty()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            AkEmptyState(
                icon = Icons.Outlined.ReceiptLong,
                title = "还没出过设备边界的事",
                description = "付款、转账、发消息、注销这类一旦发生就撤不回来的动作，" +
                    "会记在这里，并写上怎么撤、多久内、找谁。没有记录说明还没做过这样的事。"
            )
        }
        return
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = "这些动作出了这台手机，技术上撤不回来，能给的只有下一步。" +
                "记录只留在这台手机上（含单号与金额），不进备份、不上传。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        notes.forEach { note ->
            EntryCard(note, now)
            AkDivider(Modifier.padding(top = 4.dp))
        }

        Spacer(Modifier.height(22.dp))
        Text(
            text = "只保留最近 48 小时、最多 ${com.beichen.polaris.core.compensate.CompensationLedger.MAX_NOTES} 条。" +
                "清空只删这份记录，不影响那笔交易本身。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
            AkOutlinedButton(text = "清空这份记录", onClick = { confirmClear = true })
        }
        Spacer(Modifier.height(32.dp))
    }

    AkConfirmDialog(
        title = "清空这份记录？",
        message = "会删掉全部 ${notes.size} 条。清掉之后这些动作的「怎么撤、找谁」就查不到了，" +
            "已经发生的交易不会因此改变。",
        confirmText = "清空",
        danger = true,
        visible = confirmClear,
        onConfirm = {
            ledger.clear()
            notes = ledger.snapshot()
            confirmClear = false
        },
        onDismiss = { confirmClear = false }
    )
}

/** 一条记录。四行：什么动作、你点的原文、怎么撤、找谁。 */
@Composable
private fun EntryCard(note: Note, now: Long) {
    val entry = Compensation.entryOf(note)
    val state = Compensation.state(entry, now)
    // 过期用 error 色，还在窗口内用 primary：颜色是这一页唯一的「紧迫度」信号，
    // 所以只在两态之间变，不做第三档渐变（渐变读不出差别）。
    val statusColor = when (state) {
        Compensation.State.EXPIRED -> MaterialTheme.colorScheme.error
        Compensation.State.OPEN -> MaterialTheme.colorScheme.primary
        Compensation.State.OPEN_ENDED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(Modifier.fillMaxWidth().padding(top = 18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = Compensation.title(entry, now) + if (note.hits > 1) " ×${note.hits}" else "",
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = Compensation.statusText(entry, now),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                ),
                color = statusColor
            )
        }
        if (note.subject.isNotBlank() && note.subject != note.label) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "你点的：「${note.subject}」",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 20.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "怎么撤：${note.how}",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = "找谁：${note.who}",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
