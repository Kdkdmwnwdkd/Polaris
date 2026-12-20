package com.beichen.polaris.core.agent

/**
 * §11.17.4 (1)：屏幕四周亮一圈光带——「手机正在被操作」的余光可见提示。
 *
 * ## 为什么是光带
 *
 * 任何「AI 正在操作中」的文字提示都要求用户盯着屏幕看；光带是**余光可见**的——
 * 眼角扫一下就知道「我手机现在被别人拿着」，不用把视线从手上的事挪开。它比任何文案都强，
 * 因为不需要阅读。
 *
 * ## 三态，而不是一亮一灭
 *
 *  - [Mode.OFF]：任务没在跑 —— 屏幕完全归你，一圈光都不留；
 *  - [Mode.RUNNING]：任务在跑 —— 一圈呼吸的光（「它正在动」）；
 *  - [Mode.WAITING]：任务挂着等用户（审批卡 / 提问卡 / 计划卡 / 接力卡）——
 *    一圈**常亮不呼吸**的微光：它没在动你的手机，是在等你回应。卡已经在屏幕上，光带不抢话。
 *
 * 呼吸与常亮区分的是「有没有在被操作」：如果等待时也呼吸，用户会以为它还急着在干活，
 * 反而去催或误点；如果等待时全灭，用户会以为任务已经结束了。
 *
 * ## 边界
 *
 * - 只在**本设备屏幕可见**时亮：App 退到后台或被系统遮住时自然看不到（没有常驻悬浮窗权限）；
 * - **没有「另一块屏」**：§11.17.6 (4) 的「把 agent 挪到另一块屏上干活」未做，所以
 *   DSH-Go 那条「后台屏跑的时候你的屏幕不亮光带」暂无需判断——将来有第二块屏时按同一 [modeOf] 接；
 * - 只做判定与数值（零 Android、零依赖、零 import）；画光带与逐帧推进在 UI 层。
 */
object RunningHalo {

    /** 光带显示状态。 */
    enum class Mode {
        /** 任务没在跑：一圈光都不画。 */
        OFF,

        /** 任务在跑：呼吸光带（「它正在操作这台手机」）。 */
        RUNNING,

        /** 任务挂着等用户回应：常亮不呼吸（「它没在动，是在等你」）。 */
        WAITING,
    }

    /** 呼吸一周期：1.6 秒。太快像警报灯、太慢像没在动。 */
    const val PERIOD_MS: Long = 1_600L

    /** 呼吸谷值不透明度：暗到不抢内容，又比完全消失更容易被余光看见。 */
    const val MIN_ALPHA: Float = 0.28f

    /** 呼吸峰值不透明度：亮但不盖住屏幕内容。 */
    const val MAX_ALPHA: Float = 0.78f

    /** 贴边实带厚度（dp）：3dp——一眼看得见，又不挡字。 */
    const val EDGE_DP: Float = 3f

    /** 外晕厚度（dp）：向内渐隐的光晕，比贴边实带厚得多。 */
    const val GLOW_DP: Float = 12f

    /** 外晕贴边处的 alpha 接实带的 35%：再亮就成一条 12dp 的色带，不像光晕。 */
    const val GLOW_ALPHA_RATIO: Float = 0.35f

    /**
     * 当前该亮哪种光。
     *
     * 任务没在跑就是 [Mode.OFF]（哪怕「等待」标记还残留——没在跑就不占屏幕）；
     * 在跑时挂着任一待用户回应的卡就是 [Mode.WAITING]，否则 [Mode.RUNNING]。
     */
    fun modeOf(running: Boolean, waitingForUser: Boolean): Mode = when {
        !running -> Mode.OFF
        waitingForUser -> Mode.WAITING
        else -> Mode.RUNNING
    }

    /**
     * 某一刻的光带不透明度。
     *
     * - [Mode.OFF]：恒 0；
     * - [Mode.WAITING]：恒 [MIN_ALPHA]（**不随 elapsedMs 变**——常亮不呼吸）；
     * - [Mode.RUNNING]：三角波在 [MIN_ALPHA]..[MAX_ALPHA] 间往返：0ms 谷、半周期峰、
     *   整周期回谷。负耗时按 0（系统时间被往回拨不出越界值）。
     */
    fun alphaAt(mode: Mode, elapsedMs: Long): Float = when (mode) {
        Mode.OFF -> 0f
        Mode.WAITING -> MIN_ALPHA
        Mode.RUNNING -> {
            val e = if (elapsedMs <= 0L) 0L else elapsedMs
            val phase = (e % PERIOD_MS) / PERIOD_MS.toFloat()
            val triangle = if (phase < 0.5f) phase * 2f else (1f - phase) * 2f
            MIN_ALPHA + (MAX_ALPHA - MIN_ALPHA) * triangle
        }
    }
}
