package com.beichen.polaris.ui

import android.content.Context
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
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.core.agent.NotDone
import com.beichen.polaris.core.agent.NotDoneNote
import com.beichen.polaris.core.agent.Road
import com.beichen.polaris.core.agent.RoadBook
import com.beichen.polaris.core.agent.RoadNote
import com.beichen.polaris.core.agent.StepMark
import com.beichen.polaris.core.agent.StepMarkNote
import com.beichen.polaris.core.pit.PitDigest
import com.beichen.polaris.notdone.NotDoneStore
import com.beichen.polaris.road.RoadStore
import com.beichen.polaris.stepmark.StepMarkStore

/**
 * 「没做的事」（§11.19.6）+「你标过不该这么点的步骤」（§11.19.2 ③）。
 *
 * ## 为什么要有这一页
 *
 * 记下来的否定性决策（你拒绝过的审批、没人回应的确认卡、反复失败被拦下的位置）
 * 如果用户看不到，就成了「偷偷记了一本账」——而这一页要回答的是「它凭什么
 * 下次又提这件事」。数据来自本机 `files/notdone/notdone.json`，只留 30 天。
 *
 * 标注（过程流里点的「这步不该这么点」）也收在这里：它能看见、能清掉，
 * 与它同时写进记忆库的那条负知识在记忆页里另可管理。
 *
 * ## 为什么是只读 + 清空
 *
 * 与坑图同一条：这是行为记录，不是配置项。能编辑的话用户会把「上次拒绝了」
 * 改成「上次允许了」，而那条记录的意义正是提醒「上次没做」。
 * 只读一行提醒，**绝不自动拒掉动作**——下次允许不允许仍由用户自己定。
 */
@Composable
fun NotDoneScreen() {
    val ctx = LocalContext.current
    // 必须走单例：自己 new 一个账本，「清空」会被下一次记账整表覆盖写回。
    val book = remember { NotDoneStore.of(ctx.filesDir) }
    val marksBook = remember { StepMarkStore.of(ctx.filesDir) }
    val roadsBook = remember { RoadStore.of(ctx.filesDir) }
    var notes by remember { mutableStateOf(loadNotes(book)) }
    var marks by remember { mutableStateOf(loadMarks(marksBook)) }
    var roads by remember { mutableStateOf(loadRoads(roadsBook)) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmClearMarks by remember { mutableStateOf(false) }
    var confirmClearRoads by remember { mutableStateOf(false) }

    if (notes.isEmpty() && marks.isEmpty() && roads.isEmpty()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            AkEmptyState(
                icon = Icons.Outlined.History,
                title = "还没有记下「没做」的事",
                description = "你在确认卡上点了拒绝、确认卡没人回应、或同一处反复失败被拦下时，" +
                    "会记在这里。下次走到同一处只在确认卡上补一行提醒，不替你做决定。"
            )
        }
        return
    }

    val now = System.currentTimeMillis()
    // 按应用分组（与坑图页同一种读法）：用户想的是「在微信里」，不是「第 7 条记录」。
    val groups = notes.groupBy { PitDigest.site(it.key).pkg }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        if (notes.isNotEmpty()) {
            Text(
                text = "这些是它决定不做的事和原因。下次走到同一处时，只在确认卡上补一行提醒——" +
                    "不会自动拒绝，也不会改变你的审批档位。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "「同一处」按同一个位置键算：带了前台应用、页面与界面特征——换了应用不会串。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
            )

            groups.forEach { (pkg, list) ->
                AkSectionCard(
                    title = appLabel(ctx, pkg),
                    description = "${list.size} 处 · 共 ${list.sumOf { it.hits }} 次"
                ) {
                    list.forEach { note ->
                        AkListItem(
                            icon = Icons.Outlined.History,
                            title = NotDone.actionOf(note),
                            description = NotDone.describe(note, now)
                        )
                    }
                }
            }

            Spacer(Modifier.height(22.dp))
            Text(
                text = "只保留最近 ${NotDone.KEEP_MS / (24L * 60 * 60 * 1000)} 天、最多 ${NotDone.MAX_NOTES} 条。" +
                    "清空只删这份记录，不影响记忆库、坑图与你的对话。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                AkOutlinedButton(text = "清空这些记录", onClick = { confirmClear = true })
            }
        }

        if (marks.isNotEmpty()) {
            Spacer(Modifier.height(26.dp))
            Text(
                text = "你标过不该这么点的步骤（在过程流里点开某一步标的）。" +
                    "下次同一步的确认卡上会补一行提醒；标注只按「工具 + 按钮」记，不带应用——" +
                    "别的应用里的同名按钮也可能看到这一行。只提醒，不拦。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            AkSectionCard(
                title = "标注",
                description = "${marks.size} 步 · 共 ${marks.sumOf { it.hits }} 次"
            ) {
                marks.forEach { note ->
                    AkListItem(
                        icon = Icons.Outlined.History,
                        title = StepMark.actionOf(note),
                        description = StepMark.describe(note, now)
                    )
                }
            }
            Spacer(Modifier.height(22.dp))
            Text(
                text = "只保留最近 ${StepMark.KEEP_MS / (24L * 60 * 60 * 1000)} 天、最多 ${StepMark.MAX_MARKS} 条。" +
                    "清掉只删这份标注，不删记忆库里那条「不该这么点」的记忆——那条在记忆页里删。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                AkOutlinedButton(text = "清掉这些标注", onClick = { confirmClearMarks = true })
            }
        }
        if (roads.isNotEmpty()) {
            Spacer(Modifier.height(26.dp))
            Text(
                text = "走不通的路（同类任务在同一个 App 的同一个步号上，有 3 个以上回合失败过）。" +
                    "下次走到这一步时，该步的工具结果第一行会补一句提醒，模型也会读到——" +
                    "历史上没走通，不代表这次一定不行，只提醒，不拦。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            roads.groupBy { it.pkg }.forEach { (pkg, list) ->
                AkSectionCard(
                    title = appLabel(ctx, pkg),
                    description = "${list.size} 条 · 共 ${list.sumOf { it.turns }} 个回合"
                ) {
                    list.forEach { note ->
                        AkListItem(
                            icon = Icons.Outlined.History,
                            title = Road.actionOf(note),
                            description = Road.describe(note, now)
                        )
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
            Text(
                text = "只保留最近 ${Road.KEEP_MS / (24L * 60 * 60 * 1000)} 天、最多 ${Road.MAX_ROADS} 条。" +
                    "清掉只删这份路线记录，不影响坑图、标注与对话。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                AkOutlinedButton(text = "清掉这些路线", onClick = { confirmClearRoads = true })
            }
        }
        Spacer(Modifier.height(32.dp))
    }

    AkConfirmDialog(
        title = "清空这些记录？",
        message = "会删掉全部 ${notes.sumOf { it.hits }} 次「没做」记录。之后的确认卡不再补「上次如何」的提醒。",
        confirmText = "清空",
        danger = true,
        visible = confirmClear,
        onConfirm = {
            book.clear()
            notes = loadNotes(book)
            confirmClear = false
        },
        onDismiss = { confirmClear = false }
    )

    AkConfirmDialog(
        title = "清掉这些路线？",
        message = "会删掉全部 ${roads.size} 条路线记录。之后同样的任务要重新在每个回合里失败满 ${Road.WARN_TURNS} 次才会再提醒。",
        confirmText = "清掉",
        danger = true,
        visible = confirmClearRoads,
        onConfirm = {
            roadsBook.clear()
            roads = loadRoads(roadsBook)
            confirmClearRoads = false
        },
        onDismiss = { confirmClearRoads = false }
    )

    AkConfirmDialog(
        title = "清掉这些标注？",
        message = "会删掉全部 ${marks.sumOf { it.hits }} 次标注。之后同一步的确认卡不再补「你标过」的一行；" +
            "记忆库里那条负知识不会跟着删。",
        confirmText = "清掉",
        danger = true,
        visible = confirmClearMarks,
        onConfirm = {
            marksBook.clear()
            marks = loadMarks(marksBook)
            confirmClearMarks = false
        },
        onDismiss = { confirmClearMarks = false }
    )
}

private fun loadNotes(book: com.beichen.polaris.core.agent.NotDoneBook): List<NotDoneNote> =
    book.snapshot(System.currentTimeMillis())

private fun loadMarks(book: com.beichen.polaris.core.agent.StepMarkBook): List<StepMarkNote> =
    book.snapshot(System.currentTimeMillis())

private fun loadRoads(book: RoadBook): List<RoadNote> =
    book.snapshot(System.currentTimeMillis())

/** 包名 → 应用名；查不到就显示包名本身（与坑图页同一条：不编「未知应用」）。 */
private fun appLabel(ctx: Context, pkg: String): String {
    if (pkg.isEmpty()) return PitDigest.GENERIC_LABEL
    return runCatching {
        val pm = ctx.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    }.getOrNull() ?: pkg
}
