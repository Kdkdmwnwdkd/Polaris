package com.beichen.polaris.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChevronRight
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.core.agent.SkillChatCard

/**
 * §11.17.5 人工关卡的对话内卡片：有「待收下」的技能草稿时，贴在输入栏上方
 * （与 `AskUserCard` / `RelayCard` / `PlanCard` 同一条槽）。
 *
 * 为什么单独成文件：`ChatScreen` 有行数冻结上限；这张卡只画数据，不碰状态机——
 * 「挑哪张 / 截几步 / 回执说什么」都在纯逻辑 [SkillChatCard] 里，状态机调用由宿主
 * `ChatScreen` 负责（这样这页不持视图模型，也不藏第二份取数口径）。
 *
 * 2026-12-25 水墨 · 宣纸版：
 * - 宣白卡 + 1dp 墨线 + 1dp 淡投影（三层明度：#F2EEE1 纸 / #FCFAF4 卡 / #ECE6D8 内嵌），
 *   圆角 18；步骤收进淡墨内嵌块（圆角 12），编号用淡墨青圆点；
 * - 「新做法 / 做法有更新」改成**朱砂小印**（实底朱砂 + 宣白字，圆角 6）——一屏只出现一次，
 *   是这一版唯一的彩色，其余全部交给墨色浓淡；
 * - 标题 18sp 衬线（宋体），步骤 14、元信息 11、小字 12，五档字阶内；
 * - 按钮三权重：**改一改**淡墨青底次按钮、**不要**淡墨字（平时不标红）、**收下**浓墨实心主按钮；
 *   **查看全部**缩成标题行右上角的小字 + 箭头。
 * 底部按钮顺序与文案不变（「改一改 / 不要 / 收下」），测试与回执口径零改动。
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
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = AgentSpacing.space4, vertical = AgentSpacing.space2)
    ) {
        AgentCardSurface(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 朱砂印：实底 + 宣白字，全卡唯一一处彩色。
                    Row(
                        modifier = Modifier
                            .clip(AgentTagShape)
                            .background(MaterialTheme.colorScheme.error)
                            .padding(start = 6.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onError,
                            modifier = Modifier.size(11.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (card.revision) "做法有更新（修订版）" else "新做法",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onError
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Row(
                        modifier = Modifier
                            .clip(AgentTagShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onOpenAll
                            )
                            .padding(start = 8.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "查看全部",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Icon(
                            imageVector = Icons.Outlined.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = card.draft.title,
                    style = cardTitleStyle,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (card.draft.goal.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = "当时说：${card.draft.goal}",
                        fontSize = 12.sp,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(AgentInnerShape)
                        .background(LocalAkColors.surface1)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    card.steps.forEachIndexed { i, step ->
                        Row(verticalAlignment = Alignment.Top) {
                            Box(
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${i + 1}",
                                    fontSize = 10.sp,
                                    lineHeight = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Spacer(Modifier.width(9.dp))
                            Text(
                                text = step,
                                fontSize = 14.sp,
                                lineHeight = 24.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
                if (card.hiddenSteps > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "…还有 ${card.hiddenSteps} 步，在「技能草稿」里看全部",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val meta = buildList {
                    if (card.draft.appPkg.isNotBlank()) add("在 ${card.draft.appPkg}")
                    if (card.others > 0) add("另有 ${card.others} 张待收下")
                }
                if (meta.isNotEmpty()) {
                    Spacer(Modifier.height(9.dp))
                    Text(
                        text = meta.joinToString(" · "),
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AgentTonalAction(text = "改一改", onClick = { polishing = true })
                    Spacer(Modifier.width(2.dp))
                    AgentGhostAction(text = "不要", onClick = onDismiss)
                    Spacer(Modifier.weight(1f))
                    AgentPrimaryAction(text = "收下", onClick = onAccept)
                }
            }
        }
    }
}
