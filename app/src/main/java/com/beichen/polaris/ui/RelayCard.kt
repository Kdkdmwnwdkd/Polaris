package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.agent.RelayBroker

/**
 * 人机接力卡片（总表 §11.19.2 ②），挂在输入栏上方——与 [AskUserCard] / [PlanCard] 同一位置。
 *
 * 三行字，一段一问一答：
 *  - **做到哪**：模型自述（还没做时可以没有）；
 *  - **请你**：要做的事（必填，卡片的主句子）；
 *  - **交回后**：模型接着做什么（可空）。
 *
 * 为什么单独成文件：`ChatScreen` 有行数冻结上限，这张卡片与聊天流无关，是一次性组件。
 *
 * 唯一的按钮是「我处理好了，交回」——没有「取消」：不交回就是用户还没做完；
 * 要中止整个任务，按运行中的停止键（`stop()` 会一并 `RelayBroker.cancel()`）。
 */
@Composable
internal fun RelayCard(
    card: RelayBroker.Card,
    onHandBack: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgentSpacing.space4, vertical = AgentSpacing.space2)
    ) {
        Column(Modifier.padding(AgentSpacing.space4)) {
            Text(
                text = "这一步要你接手",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            if (card.doing.isNotBlank()) {
                Spacer(Modifier.height(AgentSpacing.space1))
                Text(
                    text = "做到哪：${card.doing}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(AgentSpacing.space2))
            Text(
                text = card.need,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (card.then.isNotBlank()) {
                Spacer(Modifier.height(AgentSpacing.space1))
                Text(
                    text = "交回后我接着做：${card.then}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(AgentSpacing.space3))
            AkPrimaryButton(text = "我处理好了，交回", onClick = onHandBack)
        }
    }
}
