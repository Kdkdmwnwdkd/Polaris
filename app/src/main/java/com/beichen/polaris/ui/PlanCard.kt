package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.agent.PlanBroker

/**
 * 待批计划卡片（W-25），连同「做完的标准」（§11.21.8 ①）。
 *
 * 为什么单独成文件：`ChatScreen` 有行数冻结上限（只减不增），而这张卡片是**一次性的、
 * 与聊天流无关**的组件——把它留在 2700 行的界面文件里，只会让「聊天页」这个词越来越不准。
 * `PlanExpectBlock` 也放这里：标准的渲染与卡片是一件事，拆开就没地方放。
 */

@Composable
internal fun PlanCard(
    plan: PlanBroker.Plan,
    onApprove: () -> Unit,
    onReject: (String) -> Unit
) {
    var rejecting by remember(plan.id) { mutableStateOf(false) }
    var reason by remember(plan.id) { mutableStateOf("") }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgentSpacing.space4, vertical = AgentSpacing.space2)
    ) {
        Column(Modifier.padding(AgentSpacing.space4)) {
            Text(
                text = "计划待确认（${plan.steps.size} 步）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(AgentSpacing.space2))
            Text(
                text = plan.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            PlanExpectBlock(plan.expect) // §11.21.8 ①：批准前就摊开「做完的标准」
            PlanHistoryBlock(plan.hint) // §11.21.8 ①：上次做这类事的样子（只供参考）
            Spacer(Modifier.height(AgentSpacing.space2))
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberPersistentScrollState())
            ) {
                plan.steps.forEachIndexed { i, step ->
                    Text(
                        text = "${i + 1}. $step",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.height(AgentSpacing.space3))
            if (rejecting) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                    placeholder = { Text("哪里不对？可留空") }
                )
                Spacer(Modifier.height(AgentSpacing.space2))
                Row(horizontalArrangement = Arrangement.spacedBy(AgentSpacing.space2)) {
                    AkPrimaryButton(text = "提交意见", onClick = { onReject(reason.trim()) })
                    AkTextButton(text = "返回", onClick = { rejecting = false })
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(AgentSpacing.space2)) {
                    AkPrimaryButton(text = "批准执行", onClick = onApprove, modifier = Modifier.weight(1f))
                    AkTextButton(text = "不要执行", onClick = { rejecting = true }, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * 「上次做这类事，做完时是这样的」——一行灰字（§11.21.8 ① 的跨设备那一半）。
 *
 * 为什么不和「做完的标准」并成一块：两者**性质相反**。上面那块是**本次**的判据，
 * 回合结束时会拿它逐条核；这一块是**上一次**的记录，只供参考。并在一起，用户会把
 * 库里那句也当成「这次要核的标准」，而系统根本不会核它——那种落差比不显示更坏。
 *
 * 所以：位置在下面、字号更小、颜色更淡，文案里自带「不是本次判据」（文案在
 * `DoneLibrary.hint` 里拼好，这里不再加工——两处各写一遍，改文案时必有一处漏）。
 */
@Composable
internal fun PlanHistoryBlock(hint: String?) {
    val text = hint?.trim().orEmpty()
    if (text.isEmpty()) return
    Spacer(Modifier.height(AgentSpacing.space2))
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
    )
}

/**
 * 「做完的标准」那几行。
 *
 * 批准之前就摊开，是因为用户点头时唯一能判断的凭据就是这句：计划写得再细，也只说明
 * 「打算怎么做」，不说明「怎么算做完了」。逐行显示而不是拼成一段——写歪的一行
 * （例如 `订单状态看着对`）在逐行时一眼能看出「这句没法核」，挤成一段就混过去了。
 */
@Composable
internal fun PlanExpectBlock(expect: String?) {
    val lines = expect?.lines()?.filter { it.isNotBlank() } ?: return
    Spacer(Modifier.height(AgentSpacing.space2))
    Text(
        text = "做完的标准",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    lines.forEach { line ->
        Text(
            text = "· ${line.trim()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 1.dp)
        )
    }
}
