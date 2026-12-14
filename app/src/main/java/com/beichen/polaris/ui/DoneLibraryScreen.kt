package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.Icon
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.core.agent.DoneDigest
import com.beichen.polaris.pit.DoneLibraryStore

/**
 * 判据库（§11.21.8 未做项 ③ 的界面）。
 *
 * ## 为什么现在才有
 *
 * 判据库从 12-14 起就在攒，但用户一次也没看到过：记录只落在 `files/done/done.json`，
 * 唯一露脸的地方是提计划时卡片上的一行灰字——而且只在**同类任务再次出现**时才露。
 * 攒了却看不见，与坑图页之前的处境一样：用户不知道它记住了什么，也就无从判断该不该信。
 *
 * ## 三条排版决定
 *
 * 1. **按任务类分组，一类一张卡**。用户想的是「退款这类事」，不是「第 3 条判据」。
 * 2. **不列成一张按时间排的大表**。那是日志的形态；用户来这一页要的是「它现在还记着
 *    哪几类事、每类是什么标准」，时间只作为「还新不新」的脚注。
 * 3. **过期的不删掉，标出来**。库里留着过期记录是有意的（App 改版后旧句子会失真，
 *    见 `DoneLibrary.KEEP_DAYS`）。如果界面上看不见，用户下次遇到同类任务会问
 *    「我明明记过，怎么不提醒」——那时他只会认为功能坏了。
 *
 * 这一页**只读 + 忘掉**，不做编辑：判据是「上一次真的做成时看到的样子」，
 * 不是让用户在这里手写的东西。手写一条就有可能与判定用的解析器理解不一致，
 * 那比没有更坏。想让它学新的，去做成一次就行。
 *
 * ## 为什么数量这么少却值得单独一页
 *
 * 它回答的是「它到底记住了关于我做的什么事」——与坑图页、记忆库同一类问题。
 * 这类页面不进抽屉（不是日常工作页），而是从设置里的「数据」组进去。
 */
@Composable
fun DoneLibraryScreen() {
    val ctx = LocalContext.current
    // 必须走单例：自己 new 一个 DoneBook，会让「忘掉」被下一次记判据整表覆盖写回
    // （见 DoneLibraryStore 类注释），而那种坏法不报错，只是删了没用。
    val book = remember { DoneLibraryStore.of(ctx.filesDir) }
    var notes by remember { mutableStateOf(book.snapshot()) }
    // 打开这一页的时刻固定下来：每帧取一次 now 会让「3 天前」在屏幕上跳，
    // 也会让 Compose 每帧都判成「数据变了」。
    val now = remember { System.currentTimeMillis() }
    var confirmClear by remember { mutableStateOf(false) }
    var forgetTarget by remember { mutableStateOf<DoneDigest.Task?>(null) }

    val tasks = DoneDigest.digest(notes, now)

    if (tasks.isEmpty()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            AkEmptyState(
                icon = Icons.Outlined.TaskAlt,
                title = "还没学到什么",
                description = "它只在你真正做成一件事、并且回合结束时计划里写的标准" +
                    "全部核过之后，才记下「这类事做完长什么样」。现在这里是空的，" +
                    "说明还没跑完过这样一次任务。"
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
            text = "这些是它从你做成的任务里学到的「做完长什么样」。提计划时会把同类的" +
                "显示成一行提示——只是参考，判断这次做没做完，仍然看这一次计划里写的标准。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = DoneDigest.summary(tasks, now),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 16.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
        )

        tasks.forEach { task ->
            AkSectionCard(
                title = task.label,
                // 过期的换一句话说：不写「核对过 3 次 · 6 个月前」让人以为还会提醒，
                // 而是直接说清「太旧了不再提示」——用户需要知道这条为什么没生效。
                description = if (task.fresh) {
                    "${DoneDigest.hitsText(task.hits)} · ${task.age}"
                } else {
                    DoneDigest.staleText(task.age)
                }
            ) {
                task.lines.forEach { line ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 5.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.TaskAlt,
                            contentDescription = null,
                            // 过期的那几张，图标也一起淡下去：颜色是整张卡的第一眼，
                            // 只有描述文字变淡、图标还亮着，用户仍会以为它有效。
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                .copy(alpha = if (task.fresh) 0.7f else 0.35f),
                            modifier = Modifier.size(15.dp).padding(top = 2.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = line,
                            // 不设 maxLines：判据最多 60 字，截断会变成半句话，
                            // 而半句话比完整的一句更容易被误读成别的要求。
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 14.sp,
                                lineHeight = 21.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurface.copy(
                                alpha = if (task.fresh) 0.92f else 0.5f
                            )
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    AkTextButton(
                        text = "忘掉这一类",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = { forgetTarget = task }
                    )
                }
            }
        }

        Spacer(Modifier.height(26.dp))
        Text(
            text = "忘掉只删这些判据，不影响踩过的坑、记忆和会话。忘掉之后，再做成一回同类任务" +
                "才会重新记下一条。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(10.dp))
        AkOutlinedButton(
            text = "全部忘掉",
            onClick = { confirmClear = true }
        )
        Spacer(Modifier.height(32.dp))
    }

    // 单类：说清删的是哪一类、几条、之后会怎样。用户点「忘掉」时心里想的是
    // 「这类提示不准了」，而不是「清空数据库」——文案要跟上这个意图。
    val target = forgetTarget
    AkConfirmDialog(
        title = "忘掉「${target?.label.orEmpty()}」这一类？",
        message = "会删掉这一类的 ${target?.lines?.size ?: 0} 条判据。下次遇到同类任务不会再提示，" +
            "除非再做成一回。",
        confirmText = "忘掉",
        danger = true,
        visible = target != null,
        onConfirm = {
            target?.let { t ->
                book.forget(t.id)
                notes = book.snapshot()
            }
            forgetTarget = null
        },
        onDismiss = { forgetTarget = null }
    )

    AkConfirmDialog(
        title = "全部忘掉？",
        message = "会删掉全部 ${tasks.size} 类任务的判据。之后的提示要等新的任务做成之后才会再出现。",
        confirmText = "全部忘掉",
        danger = true,
        visible = confirmClear,
        onConfirm = {
            book.clear()
            notes = book.snapshot()
            confirmClear = false
        },
        onDismiss = { confirmClear = false }
    )
}
