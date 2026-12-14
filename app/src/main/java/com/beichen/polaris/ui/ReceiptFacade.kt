package com.beichen.polaris.ui

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.TokenUsage
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.agent.ActivePlaybook
import com.beichen.polaris.core.agent.DoneCriteria
import com.beichen.polaris.core.agent.RunReceipt
import com.beichen.polaris.core.compensate.Compensation
import com.beichen.polaris.core.compensate.Note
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
class ReceiptFacade(
    /**
     * 用户此刻是不是正看着**这个回合所属**的那段对话。
     *
     * 不看这一眼就会算错流量：回合在后台跑完（send 被叫走 / regenerate 落回原会话）时
     * `tail` 传进来的是**当前显示的那段**对话，它的工具卡与这一回合毫无关系。
     * 拿它求和的表现是「这轮 12 MB」——数字看着正常，只是别人的。
     * 宁可这次不提流量（流量本来就是可省的第四样），也不能把别人的算进来。
     */
    private val ownerActive: () -> Boolean = { true },
    /**
     * §11.21.8 ①：这一回合「全核过」时，把判据记进判据库。
     *
     * 参数是（本次计划的原文，判据原文）：第一步由库自己判任务类，第二步由库自己抹变量。
     * 为什么不在这一层判任务类：词表只有一张，放在 `DoneLibrary` 里；在这里再写一遍
     * 就是第二张表，迟早走偏。
     *
     * 为什么只记「全核过」：[finish] 里先算再判，只有 `met == total` 的回合才算
     * 「这类事做完的样子」。没过、没法核的回合记的是「这次没做成」。
     */
    private val rememberDone: (String, List<String>) -> Unit = { _, _ -> },
    /**
     * §11.20.5：本回合记下的「出了设备边界的事」。
     *
     * 参数是回合开始时刻，返回这段时间里落进账本的记录。为什么让小票顺手报这一句：
     * 出了边界的动作**跑完就再也看不见了**（界面已经翻页），用户不会主动去设置里
     * 找清单——不在这里说一句，那一页就等于没写。
     */
    private val boundaryNotes: (Long) -> List<Note> = { emptyList() },
) {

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
        // §11.21.5：只算本回合的截图。两条错法各有一道闸：
        // ① 重来时上一版的工具卡还在 tail 里 → 按本回合工具 id 过滤（RunReceipt.traffic）；
        // ② 人已切到别的对话 → tail 根本不属于这一回合，整段不算（ownerActive）。
        val turnIds = history.filterIsInstance<ToolMessage>().mapTo(HashSet()) { it.id }
        val traffic = RunReceipt.traffic(
            if (ownerActive()) {
                tail.filterIsInstance<UiItem.Tool>().map { card ->
                    card.call.id to card.images.sumOf { url -> (url.length.toLong() * 3) / 4 }
                }
            } else {
                emptyList()
            },
            turnIds
        )
        val receipt = RunReceipt.of(
            steps = steps,
            elapsedMs = if (startedAt > 0) System.currentTimeMillis() - startedAt else 0,
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            modelId = modelId,
            trafficBytes = traffic
        )
        // §11.21.8 ①：模型说「已完成」不算完成，判据才算了。
        // 判据来自本回合批准的计划（ActivePlaybook 与计划同生命周期，过期/清空即无）。
        // 没写判据时 line() 返回 null——普通问答不因为这个功能多出一句废话。
        val report = DoneCriteria.judge(
            ActivePlaybook.doneCriteria(),
            DoneCriteria.evidence(history)
        )
        // 计划原文在判完之后才读：判据与剧本同生命周期，这一步还在同一回合内，
        // 读到的就是这份计划的步骤（读早了也没有区别，只是没人看得懂为什么）。
        if (report.total > 0 && report.met == report.total) {
            runCatching {
                rememberDone(ActivePlaybook.steps().joinToString("\n"), report.items.map { it.criterion.line })
            }
        }
        _notice.value = listOfNotNull(
            receipt,
            report.line(),
            // §11.20.5：出了边界的动作在这里说一句，细节留在清单页。
            // 没记到时返回 null——普通回合不多这一行。
            Compensation.summaryOf(boundaryNotes(startedAt), System.currentTimeMillis())
        ).joinToString("　").ifBlank { null }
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
