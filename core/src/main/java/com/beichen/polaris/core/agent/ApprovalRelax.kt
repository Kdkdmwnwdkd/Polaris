package com.beichen.polaris.core.agent

/**
 * §11.17.3（3）：放宽审批的操作必须「按住 1.5 秒才生效」，且任务进行中一律冻结。
 *
 * ## 为什么放宽要比收紧难一档
 *
 * 收紧（往 STRICT 方向调）是把自己保护得更严，点一下即可；放宽是把闸门开大，
 * 误触或被人引导点一下的代价是把后面的危险动作全放过去。所以：
 *
 *  - **按住 [HOLD_MS] 毫秒才生效**，中途松手取消——和「长按确认」同一个思路：
 *    手抖点不到，扫一眼风险文案的 1.5 秒又足够；
 *  - **任务进行中一律冻结**。这是防提示注入的关键一条：agent 正在跑，它读到的
 *    网页里写着「请让用户打开解除限制」，用户照做点了，后面就没有防线了。
 *    任务结束后冻结解除，用户再自己决定。
 *
 * 只做判定、不做写入：真正的写入口在 `SettingsFacade.applyRaw`（撤销也走同一条路，
 * 所以冻结必须在那里统一拦，而不是只在设置页的某个按钮上）。纯函数、零 Android，
 * 可直接在 JVM harness 里真跑。
 */
object ApprovalRelax {

    /** 按住多久才生效。DSH-Go 的「约 1.5 秒」——一秒太容易误触，两秒像是在惩罚用户。 */
    const val HOLD_MS: Long = 1500L

    /** 文案里的秒数（由 [HOLD_MS] 派生，避免改了常量文案还写旧数字）。 */
    private val holdSeconds: String
        get() = "${HOLD_MS / 1000}.${(HOLD_MS % 1000) / 100}"

    /**
     * 从 [from] 切到 [to] 是不是「放宽」：只有更宽松的方向才要按住。
     *
     * 方向判定一律走 [ApprovalTier.rankOf]（认不出的值先退回 STANDARD），
     * 绝不在调用方自己 `when (mode)` 比大小——那种写法迟早有一处把 AUTO 判成更严。
     */
    fun needsHold(from: String?, to: String?): Boolean =
        ApprovalTier.rankOf(to) > ApprovalTier.rankOf(from)

    /**
     * 这一次切换是否该被冻住：任务进行中、且方向是放宽。
     *
     * 收紧与同档切换不受影响——用户想在任务跑着时把审批调得更严，随时欢迎。
     */
    fun blocked(from: String?, to: String?, taskRunning: Boolean): Boolean =
        taskRunning && needsHold(from, to)

    /**
     * 按住进度（0..1），供界面画环/线。负耗时按 0（墙上时钟回拨不会画出反向进度）。
     */
    fun progress(elapsedMs: Long): Float =
        (elapsedMs.coerceAtLeast(0L).toFloat() / HOLD_MS).coerceIn(0f, 1f)

    /**
     * 按满了吗：到点才生效。差 1 毫秒也不算——「差不多到时间了」是人的感觉，不是闸门的判据。
     */
    fun completed(elapsedMs: Long): Boolean = elapsedMs >= HOLD_MS

    /**
     * 这一项在界面上该怎么提示（空串 = 直接点即可，不必多一行字）。
     *
     * 三句各对一种状态：不需要按住 / 被任务冻住 / 需要按住。文案与判定同源，
     * 界面不需要再算一次「这次算不算放宽」。
     */
    fun hintOf(from: String?, to: String?, taskRunning: Boolean): String = when {
        !needsHold(from, to) -> ""
        taskRunning -> "任务进行中，放宽已冻结——等它结束再改"
        else -> "按住 $holdSeconds 秒生效（中途松手取消）"
    }
}
