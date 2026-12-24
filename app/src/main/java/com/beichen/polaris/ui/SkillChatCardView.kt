package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.agent.SkillChatCard

/**
 * §11.17.5 人工关卡的对话内卡片：有「待收下」的技能草稿时，贴在输入栏上方
 * （与 `AskUserCard` / `RelayCard` / `PlanCard` 同一条槽）。
 *
 * 为什么单独成文件：`ChatScreen` 有行数冻结上限；这张卡只画数据，不碰状态机——
 * 「挑哪张 / 截几步 / 回执说什么」都在纯逻辑 [SkillChatCard] 里，状态机调用由宿主
 * `ChatScreen` 负责（这样这页不持视图模型，也不藏第二份取数口径）。
 *
 * 底部三个按钮：**改一改**（§11.17.5 第七格：弹模型润色窗，出一版提案）、**不要**、**收下**；
 * **查看全部**（去技能草稿页管合并 / 删除 / 恢复）挪到标题行右侧——四个按钮挤一行时，
 * 360dp 宽下「收下」主按钮会被压成两行竖排。
 * 「收下」是主按钮、实心；「不要」是次按钮、描边色——与计划卡片同一条：别让人误触。
 */
@Composable
internal fun SkillChatCardView(
    card: SkillChatCard.Card,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
    onOpenAll: () -> Unit
) {
    var polishing by remember(card.draft.id) { mutableStateOf(false) }
    if (polishing) {
        SkillPolishDialog(draft = card.draft, onDismiss = { polishing = false })
    }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgentSpacing.space4, vertical = AgentSpacing.space2)
    ) {
        Column(Modifier.padding(AgentSpacing.space4)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (card.revision) "做法有更新（修订版）" else "学会一个新做法",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(AgentSpacing.space1))
                    Text(
                        text = card.draft.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (card.draft.goal.isNotBlank()) {
                        Text(
                            text = "当时说：${card.draft.goal}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                AkTextButton(text = "查看全部", onClick = onOpenAll)
            }
            Spacer(Modifier.height(AgentSpacing.space2))
            card.steps.forEachIndexed { i, step ->
                Text(
                    text = "${i + 1}. $step",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
                )
            }
            if (card.hiddenSteps > 0) {
                Text(
                    text = "…还有 ${card.hiddenSteps} 步，在「技能草稿」里看全部",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val meta = buildList {
                if (card.draft.appPkg.isNotBlank()) add("在 ${card.draft.appPkg}")
                if (card.others > 0) add("另有 ${card.others} 张待收下")
            }
            if (meta.isNotEmpty()) {
                Spacer(Modifier.height(AgentSpacing.space1))
                Text(
                    text = meta.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(AgentSpacing.space3))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                AkTextButton(text = "改一改", onClick = { polishing = true })
                Spacer(Modifier.width(4.dp))
                AkTextButton(
                    text = "不要",
                    tint = MaterialTheme.colorScheme.error,
                    onClick = onDismiss
                )
                Spacer(Modifier.width(4.dp))
                AkPrimaryButton(text = "收下", onClick = onAccept)
            }
        }
    }
}
