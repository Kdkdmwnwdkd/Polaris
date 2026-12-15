package com.beichen.polaris.core.agent

import com.beichen.polaris.core.llm.ModelPricing

/**
 * §11.21.5 ①：执行取向两档——「快」与「稳」。
 *
 * ## 这两档是什么，不是什么
 *
 * 总表原文举的例子是「40 秒 0.05 元 vs 3 分钟 0.3 元，你要哪个」。那需要系统里真有
 * 两条走法明显不同的执行路径（不同模型、不同校验次数）。现在系统里没有：主循环只有
 * 一条，改审批档位只改变**谁点确认**，不改变模型调用与钱；硬编两个总额就是编。
 *
 * 这里落地的是系统里**真实存在**的两档：计划模式关（快）/ 开（稳）。稳档下模型
 * 必须先只读演练、提交计划、等用户批准后才动手——比快档**多一轮计划调用**，换来
 * 的是在动手之前先看到路线与风险。两档共用一个真源（`ConfigStore.isPlanModeEnabled`），
 * 不另立开关，避免「设置里开了、输入区显示关」的两张表。
 *
 * ## 报价只报能算的那一项
 *
 * - **不报时间**：模型速度、网络、用户审批要等多久都不可知——同电量归因（§11.21.5 ③），
 *   猜不出来就不猜；真实耗时在回合后小票里实测。
 * - **不报整单金额**：步数与输出 tokens 在开跑前都不知道。
 * - 只报稳档多出来的那一轮计划调用的**输入侧估算**：以上一次请求实测的
 *   `promptTokens` × 当前模型输入牌价折算。没有上一轮用量、模型没有牌价、本地模型
 *   不按 token 计费，都如实说清楚——**绝不把未知写成 0 或「不到 1 分钱」**。
 *
 * 纯函数、零 Android，可在 JVM 单测与 harness 里直接跑。
 */
object ExecutionTier {

    /** 快档：计划模式关，直接开始。 */
    const val FAST = "FAST"

    /** 稳档：计划模式开，先只读演练、出计划、批准后执行。 */
    const val STEADY = "STEADY"

    /** 计划模式开 → 稳档；关 → 快档。 */
    fun fromPlanMode(planMode: Boolean): String = if (planMode) STEADY else FAST

    /** 档位 → 是否开计划模式（UI 写回设置时用同一把尺子）。 */
    fun planModeOf(tier: String): Boolean = tier == STEADY

    /** 输入区两枚小标签上的字。 */
    fun labelOf(planMode: Boolean): String = if (planMode) "稳" else "快"

    /** 没有额外调用可报价时（快档）的一句话。 */
    fun summaryOf(planMode: Boolean): String =
        if (planMode) "先只读演练、出计划，你批准后再动手"
        else "直接开始，按当前审批档执行"

    /**
     * 稳档比快档多出来的那一轮计划调用的费用估算（只有输入，没有输出）。
     *
     * @param promptTokens 上一次请求实测的输入 tokens（从会话里最后一条带用量的回答取）；
     *   取不到传 0——此时说「未知」，不拿 0 当「免费」。
     * @param price 当前模型牌价；`null` = 没有牌价（自建/中转），同样说「未知」。
     */
    fun extraRoundQuote(promptTokens: Long, price: ModelPricing.Price?): String {
        if (promptTokens <= 0) return "多一轮计划：费用未知（还没有上一轮用量可参考）"
        if (price == null) return "多一轮计划：费用未知（当前模型没有牌价）"
        if (price.per1MIn <= 0.0) return "多一轮计划：本地模型不按 token 计费"
        val cny = promptTokens / 1_000_000.0 * price.per1MIn * RunReceipt.USD_TO_CNY
        val amount = if (cny < 0.01) "不到 1 分钱" else "约 " + fmt(cny) + " 元"
        return "多一轮计划：输入$amount（按上次输入 $promptTokens tokens 估算，不含输出）"
    }

    /** 小数点固定用 `.`：locale 会输出 `0,02`（与 RunReceipt 同一口径）。 */
    private fun fmt(v: Double): String =
        String.format(java.util.Locale.US, if (v < 1.0) "%.2f" else "%.1f", v)
}
