package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.beichen.polaris.core.agent.ExecutionTier
import com.beichen.polaris.core.llm.ModelPricing

/**
 * §11.21.5 ① 执行取向两档（快 / 稳）——放在对话输入栏上方，每次任务开始前都能看到与切换。
 *
 * ## 为什么不另存一份档位
 *
 * 档位的唯一真源是设置里的「先计划后执行」（`ConfigStore.isPlanModeEnabled`）。
 * 这里读 `planMode`、点切换写回 `setPlanMode`，与设置页是同一个开关——两处各自记一份
 * 的状态迟早会出现「设置里开着、这里显示关」，而这种错不报错、只是选完不生效。
 *
 * ## 为什么只报这一句
 *
 * 快档没有额外调用，就说它做什么；稳档多一轮计划调用，报的是那一轮的输入侧估算
 * （见 [ExecutionTier.extraRoundQuote]）。**时间不报**——模型速度、网络、审批等待
 * 都不可知，真实耗时看回合后小票。没牌价 / 没有上一轮用量时明说「费用未知」。
 *
 * @param promptTokens 上一次请求实测的输入 tokens（取不到传 0）
 * @param price 当前模型牌价（`null` = 没牌价）
 * @param onToggle 点击「快」/「稳」时回调；true = 稳档（开计划模式）
 */
@Composable
internal fun ExecutionTierBar(
    planMode: Boolean,
    promptTokens: Long,
    price: ModelPricing.Price?,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = AgentSpacing.space4, end = AgentSpacing.space4, bottom = AgentSpacing.space1),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(AgentSpacing.space3)) {
            AkChip(
                text = ExecutionTier.labelOf(false),
                selected = !planMode,
                onClick = { onToggle(false) }
            )
            AkChip(
                text = ExecutionTier.labelOf(true),
                selected = planMode,
                onClick = { onToggle(true) }
            )
        }
        Spacer(Modifier.width(AgentSpacing.space3))
        Text(
            text = if (planMode) {
                ExecutionTier.summaryOf(true) + " · " + ExecutionTier.extraRoundQuote(promptTokens, price)
            } else {
                ExecutionTier.summaryOf(false)
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            modifier = Modifier.weight(1f)
        )
    }
}
