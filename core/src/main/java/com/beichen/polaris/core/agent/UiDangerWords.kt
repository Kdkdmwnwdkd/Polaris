package com.beichen.polaris.core.agent

/**
 * 界面动作的「高危词」判定（第 2 档「危险必问」的判据）。
 *
 * ## 为什么需要它
 *
 * 真机场景：全自动档下模型在微信里点转账，用户只能按停止。而 `ui_tap` 的参数
 * **只有 x/y 两个坐标**——「这一步是转账」这件事，从调用本身完全看不出来。
 * 能看出来的只有一件事：点之前那一屏写着什么。
 *
 * 所以判据是「屏幕上的字」，不是「工具名」。这与 [EgressGuard] 同源：
 * 拦的是内容，不是通道。
 *
 * ## 为什么词表宁可宽
 *
 * 判错的两种代价不对称：
 *  - 误报 → 多弹一次窗，用户点一下「允许」；
 *  - 漏报 → 钱出去了，找不回来。
 *
 * 因此这里**不做上下文消歧**：聊天记录里出现「转账」两个字也照样命中。
 * 代价是多问一次，收益是不会漏。
 *
 * 纯函数、零 Android 依赖，JVM harness 可直接断言。
 */
object UiDangerWords {

    /**
     * 命中即视为「这一次点击可能花钱」。
     *
     * 只收**动作/入口**类词，不收泛化的「确认」「确定」——那两个每个页面都有，
     * 命中率接近 100%，等于每点一下都弹窗，用户会学会闭眼点允许，防护反而归零。
     */
    private val WORDS: List<String> = listOf(
        // 转账/支付
        "转账", "转帐", "汇款", "付款", "支付", "确认支付", "立即支付", "去支付",
        "支付密码", "免密支付", "付款码", "扫码付",
        // 收付入口（收款码页面同样能扫出去）
        "收款", "收款码", "收钱码",
        // 资金操作
        "提现", "充值", "借款", "贷款", "分期", "还款", "余额宝", "零钱通",
        // 交易
        "购买", "立即购买", "确认订单", "提交订单", "去结算", "立即下单"
    )

    /** 界面写操作：只有这些工具的调用会被判高危。 */
    private val UI_WRITE_TOOLS: Set<String> = setOf(
        // §11.19.1 Action IR：ui_act 的 target 就是这次要作用的文案（「确认退款」），
        // 与 ui_click 的 text 同源——高危判定不能因为换了工具名就绕过去。
        "ui_tap", "ui_long_press", "ui_click", "ui_act", "ui_batch"
    )

    /**
     * 这次调用是否需要按「界面高危」处理。
     *
     * @param toolName 工具名
     * @param textArg 调用参数里的可见文本（`ui_click` / `ui_batch` 有，`ui_tap` 没有）
     * @param screenText 点击前屏幕上的可见文本（可为空：无障碍不可用时拿不到）
     * @return 命中的词（用于弹窗文案）；null = 不是高危
     */
    fun hit(toolName: String, textArg: String?, screenText: String?): String? {
        if (toolName !in UI_WRITE_TOOLS) return null
        // 先看参数：`ui_click(text="转账")` 本身就是答案，不必读屏。
        textArg?.let { t -> WORDS.firstOrNull { t.contains(it) }?.let { return it } }
        val screen = screenText.orEmpty()
        if (screen.isEmpty()) return null
        return WORDS.firstOrNull { screen.contains(it) }
    }

    /** 仅供 harness / 诊断：当前词表。 */
    fun words(): List<String> = WORDS

    /**
     * 这个工具是不是界面写操作。
     *
     * 供「读屏失败回落」用（`ApprovalDangerStep`）：判据必须与 [hit] 用的是同一张表，
     * 否则会出现「按高危处理」和「判高危」两套口径，第 2 档的回退迟早对不上。
     */
    fun isUiWrite(toolName: String): Boolean = toolName in UI_WRITE_TOOLS
}
