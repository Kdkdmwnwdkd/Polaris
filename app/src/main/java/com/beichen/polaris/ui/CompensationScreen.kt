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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.compensate.CompensationStore
import com.beichen.polaris.core.compensate.Compensation
import com.beichen.polaris.core.compensate.CompensationLedger
import com.beichen.polaris.core.compensate.CompensationPartial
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
 * ## 哪些能改、哪些不能改
 *
 * 动作本身（什么时候、点了什么、原文、路线图）是发生过的事实，**不能改**——
 * 改一条就等于伪造账目。这一页能改的只有用户自己填的那本「已经追回多少」：
 * 部分撤回/全部撤完的登记由用户记，北辰不去查账，进度行也写明「你自己记的」。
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
    var editing by remember { mutableStateOf<Note?>(null) }
    var amountInput by remember { mutableStateOf("") }
    var amountErr by remember { mutableStateOf("") }
    var settleTarget by remember { mutableStateOf<Note?>(null) }
    var resetTarget by remember { mutableStateOf<Note?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = "这些动作出了这台手机，技术上撤不回来，能给的只有下一步。" +
                "记录与自定义规则都只留在这台手机上（记录含单号与金额），不进备份、不上传。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "照着做完之后，可以自己记下「已经追回多少」——北辰不会去查账，只把你填的记下来。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // 空清单时也要能写自定义路径：用户点开这一页往往正是「刚订了一个想撤」。
        CompensationCustomSection(book = remember { CompensationStore.custom(ctx.filesDir) })

        if (notes.isEmpty()) {
            AkEmptyState(
                icon = Icons.Outlined.ReceiptLong,
                title = "还没出过设备边界的事",
                description = "付款、转账、发消息、注销这类一旦发生就撤不回来的动作，" +
                    "会记在这里，并写上怎么撤、多久内、找谁。没有记录说明还没做过这样的事。"
            )
        } else {
            Spacer(Modifier.height(18.dp))
            notes.forEach { note ->
                EntryCard(
                    note = note,
                    now = now,
                    onPartial = {
                        editing = it
                        amountInput = ""
                        amountErr = ""
                    },
                    onSettle = { settleTarget = it },
                    onReset = { resetTarget = it }
                )
                AkDivider(Modifier.padding(top = 4.dp))
            }

            Spacer(Modifier.height(22.dp))
            Text(
                text = "没有确定期限、或期限内不超过 48 小时的记录只保留最近 48 小时；" +
                    "写了自己期限的会留到过期后一天。最多 ${CompensationLedger.MAX_NOTES} 条。" +
                    "清空只删这份记录，不影响那笔交易本身。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                AkOutlinedButton(text = "清空这份记录", onClick = { confirmClear = true })
            }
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

    // 金额输入：不做即时校验，按「记下」时由纯函数判——这样拒绝的原因和规则只有一处。
    val editTarget = editing
    if (editTarget != null) {
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("记下追回多少") },
            text = {
                Column {
                    Text(
                        text = "「${editTarget.subject}」\n只记你实际追回来的那部分；北辰不会去核对，也不替你判断撤没撤成。",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 20.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = amountInput,
                        onValueChange = {
                            amountInput = it
                            amountErr = ""
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        label = { Text("追回金额（元）") },
                        placeholder = { Text("比如 150 或 150.5") },
                        isError = amountErr.isNotEmpty(),
                        supportingText = if (amountErr.isNotEmpty()) {
                            { Text(amountErr) }
                        } else {
                            null
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                AkTextButton(text = "记下", onClick = {
                    val out = ledger.partial(editTarget.at, editTarget.rule, amountInput)
                    if (out.ok) {
                        notes = ledger.snapshot()
                        editing = null
                        amountInput = ""
                        amountErr = ""
                        Toast.makeText(ctx, out.message, Toast.LENGTH_SHORT).show()
                    } else {
                        amountErr = out.message
                    }
                })
            },
            dismissButton = {
                AkTextButton(text = "取消", onClick = { editing = null })
            }
        )
    }

    val settle = settleTarget
    if (settle != null) {
        AkConfirmDialog(
            title = "标记这一笔全部撤完？",
            message = "「${settle.subject}」会标成「已撤完」，不再催你。这只是你自己记的，北辰不会去核对。",
            confirmText = "标记撤完",
            visible = true,
            onConfirm = {
                val out = ledger.settle(settle.at, settle.rule)
                notes = ledger.snapshot()
                settleTarget = null
                Toast.makeText(ctx, out.message, Toast.LENGTH_SHORT).show()
            },
            onDismiss = { settleTarget = null }
        )
    }

    val reset = resetTarget
    if (reset != null) {
        AkConfirmDialog(
            title = "清掉你记的追回进度？",
            message = "「${reset.subject}」的「已追回多少」会归零；原始动作记录（什么时候、点了什么）还在。",
            confirmText = "清掉登记",
            danger = true,
            visible = true,
            onConfirm = {
                ledger.resetPartial(reset.at, reset.rule)
                notes = ledger.snapshot()
                resetTarget = null
            },
            onDismiss = { resetTarget = null }
        )
    }
}

/**
 * 一条记录。四行事实 + 一行进度 + 一行操作：
 * 什么动作、你点的原文、怎么撤、找谁；自己记的追回进度；登记入口。
 */
@Composable
private fun EntryCard(
    note: Note,
    now: Long,
    onPartial: (Note) -> Unit,
    onSettle: (Note) -> Unit,
    onReset: (Note) -> Unit
) {
    val entry = Compensation.entryOf(note)
    val state = Compensation.state(entry, now)
    val settled = note.settledAt > 0L
    // 过期用 error 色，还在窗口内用 primary：颜色是这一页唯一的「紧迫度」信号，
    // 所以只在两态之间变，不做第三档渐变（渐变读不出差别）。已结清的不再紧迫。
    val statusColor = when {
        settled -> MaterialTheme.colorScheme.onSurfaceVariant
        state == Compensation.State.EXPIRED -> MaterialTheme.colorScheme.error
        state == Compensation.State.OPEN -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val stage = CompensationPartial.stage(note)
    Column(Modifier.fillMaxWidth().padding(top = 18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = Compensation.title(entry, now) + if (note.hits > 1) " ×${note.hits}" else "",
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = CompensationPartial.headerStatus(note, now),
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
        val progress = CompensationPartial.progressText(note)
        if (progress.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = progress,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium
                ),
                color = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (stage != CompensationPartial.Stage.DONE) {
                AkTextButton(text = "记下追回金额", onClick = { onPartial(note) })
                AkTextButton(text = "全部撤完", onClick = { onSettle(note) })
            }
            if (stage != CompensationPartial.Stage.NONE) {
                AkTextButton(text = "清掉登记", onClick = { onReset(note) })
            }
        }
    }
}
