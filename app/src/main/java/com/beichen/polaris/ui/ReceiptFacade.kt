package com.beichen.polaris.ui

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.TokenUsage
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.agent.RunReceipt
import com.beichen.polaris.core.llm.ModelPricing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * §11.21.5 的接线层：把「这一回合花了什么」接到界面上，顺带管会话总账。
 *
 * 单独成文件有两个实打实的原因：
 *  1. `ChatViewModel` 有行数冻结上限（只减不增），把它塞进去就得为几行新代码
 *     从别处删掉同样多的行——那是拿结构换行数，不划算；
 *  2. 这一层的两个入口（回合小票、会话总账）都只读消息列表，不碰运行态，
 *     放在 ViewModel 里会让「哪部分是账、哪部分是调度」更难分清。
 */
class ReceiptFacade {

    private val _notice = MutableStateFlow<String?>(null)

    /** 本回合小票；null = 不值得说（或还没有回合）。不落盘。 */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private var startedAt = 0L

    /** 新回合开始：清掉上一张小票并重新计时。 */
    fun begin() {
        startedAt = System.currentTimeMillis()
        _notice.value = null
    }

    fun dismiss() {
        _notice.value = null
    }

    /**
     * 回合收尾：算这一回合的小票。
     *
     * @param history 本回合的完整消息流（用于步数与 tokens 合计）
     * @param tail    本回合显示的界面项（用于流量：截图以 data URL 存在工具卡上）
     */
    fun finish(history: List<ChatMessage>, tail: List<UiItem>, modelId: String) {
        val usage = TokenUsage.sum(history.filterIsInstance<AssistantMessage>().map { it.usage })
        val steps = history.count { it is ToolMessage }
        val traffic = tail.filterIsInstance<UiItem.Tool>()
            .sumOf { card -> card.images.sumOf { url -> (url.length.toLong() * 3) / 4 } }
        _notice.value = RunReceipt.of(
            steps = steps,
            elapsedMs = if (startedAt > 0) System.currentTimeMillis() - startedAt else 0,
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            modelId = modelId,
            trafficBytes = traffic
        )
    }

    /**
     * 当前会话的费用下钻（W-RT7，按模型聚合，参考价）。
     *
     * 纯展示用即时计算：消息就在内存里，遍历一次的开销可以忽略，不落盘也不缓存——
     * 缓存反而会在「切会话 / 删消息」后给出过期数字。
     */
    fun costDrillDown(items: List<UiItem>): List<ModelPricing.ModelCost> =
        ModelPricing.drillDown(
            items.mapNotNull { item ->
                (item as? UiItem.Assistant)?.usage?.let { usage ->
                    ModelPricing.UsageEntry(
                        modelId = item.modelId,
                        promptTokens = usage.promptTokens,
                        completionTokens = usage.completionTokens
                    )
                }
            }
        )
}
