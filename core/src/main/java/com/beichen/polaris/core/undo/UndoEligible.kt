package com.beichen.polaris.core.undo

/**
 * 「这件事能不能事后撤」的判定（总表 §11.21.3）。
 *
 * 总表的判据是一行：
 *
 * ```
 * 可以事后撤 = 边界内 && 本地可逆 && 有副本（或能还原）
 * ```
 *
 * 这里把它做成一个纯函数，并且把最容易被漏掉的一条顶到最前面：**外发动作永远不可事后撤**。
 *
 * 为什么它必须压过「有副本」：
 *
 * 付款失败后重试会写日志、下单失败会留回滚副本——`hasBackup` 在这些路径上完全可能为真。
 * 只按「有副本」判，界面就会给「确认支付」开一个 15 秒的撤销气泡，而钱已经出去了。
 * 用户按下去，得到的是「没撤回来」——比一开始就不给按钮糟得多：
 * 前者是骗，后者只是没提供。
 *
 * 所以顺序是：**黑名单 → 出界 → 本地可逆 → 有副本**，前一档命中就不再往后看。
 * 顺序本身是判据的一部分（`why()` 的理由文案会被断言钉住），不是随手排的。
 */
object UndoEligible {

    /**
     * 无论如何都不能事后撤的动作词。
     *
     * 这份名单比 [com.beichen.polaris.core.agent.Playbook] 的出界词更严：
     * 那边管「要不要再问一次」，这里管「能不能先做了再说」。后者门槛更高——
     * 问错了只是多一次点击，撤错了是钱、是消息、是别人收到的东西。
     */
    private val NEVER = listOf(
        "付款", "支付", "转账", "下单", "提交订单", "购买",
        "发送", "发出", "拨号", "拨打"
    )

    /** 文案里命中的不可撤词；没有则 null。用于日志与理由文案。 */
    fun blockingWord(text: String): String? = NEVER.firstOrNull { it in text }

    /**
     * 能不能给这个动作开撤销窗口。
     *
     * @param text 动作文案（点击目标 / 步骤描述）
     * @param outbound 执行层是否已判定「出界」（对外发生 / 花钱）
     * @param localReversible 本地是否可逆（改文件、改设置 = 可；发消息、付款 = 不可）
     * @param hasBackup 是否真的留到了副本
     */
    fun canOffer(
        text: String,
        outbound: Boolean,
        localReversible: Boolean,
        hasBackup: Boolean
    ): Boolean = why(text, outbound, localReversible, hasBackup) == null

    /**
     * 不能撤的原因（给用户看的一句话 / 给日志查的依据）；能撤返回 null。
     *
     * 与 [canOffer] 是同一份判定：`canOffer == (why == null)`。分开写两套判断，
     * 迟早出现「按钮不给，但日志说可以」这种对不上的状态。
     */
    fun why(
        text: String,
        outbound: Boolean,
        localReversible: Boolean,
        hasBackup: Boolean
    ): String? {
        blockingWord(text)?.let { return "「$it」这类动作撤不回来（对方已经收到了）" }
        if (outbound) return "这一步会出界，撤不回来"
        if (!localReversible) return "这一步在本地还原不了"
        if (!hasBackup) return "没留到副本，撤不回来"
        return null
    }
}
