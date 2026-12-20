package com.beichen.polaris.core.agent

/**
 * §11.17.4 (2)：停止是「按住 1 秒才生效」的手势，松手即取消。
 *
 * ## 为什么停止要比复述难一档
 *
 * 运行中那个红色停止键就在输入栏旁边，手指滑过去、屏幕误触、放进兜里蹭到一下，
 * 一个跑了一半的任务就没了——而停止**不可恢复**（下一条「继续」是重新开始，不是接上）。
 * DSH-Go 的做法是把「同一个键的两个动作」用时间长度区分：点一下轻、按住重。
 *
 *  - **按住满 [HOLD_MS] 才触发停止**，按住过程画一圈（[sweepDegrees]）；
 *  - **中途松手取消**，不停止、不留下任何状态；
 *  - **短按只提示**（[hint]），不执行任何破坏动作；
 *  - **差 1 毫秒不算满**——「差不多到时间了」是人的感觉，不是闸门的判据。
 *
 * 只做判定、不做手势：真正的按压识别与画圈在界面层（`HoldStopButton.kt`），
 * 判定留在零 Android 的纯函数里，才能在 JVM 里被逐条打靶。
 *
 * 边界：运行时没有「可恢复的暂停」语义（`stop` 会取消整个回合、唤醒挂起卡片），
 * 所以单击**不映射成暂停**——只提示不动作，避免做出一个「看起来暂停了、其实没有」的键。
 */
object HoldStop {

    /** 按住多久才触发停止。DSH-Go 的「按住 1 秒」。 */
    const val HOLD_MS: Long = 1000L

    /** 按住过程中画一整圈的圆心角。 */
    const val RING_DEGREES: Float = 360f

    /**
     * 按住进度（0..1），供界面画圈。
     *
     * 负耗时按 0（时钟回拨不会画出反向圈），超时封顶 1（画完一圈不再多转）。
     */
    fun progress(elapsedMs: Long): Float =
        (elapsedMs.coerceAtLeast(0L).toFloat() / HOLD_MS).coerceIn(0f, 1f)

    /**
     * 这一圈画到多少度（0..360）：到点正好闭合一整圈。
     *
     * 单独成函数而不是界面里 `progress * 360`：画圈的弧度与判定同源，
     * 改 [HOLD_MS] 或 [RING_DEGREES] 时两者不会各算各的。
     */
    fun sweepDegrees(elapsedMs: Long): Float = RING_DEGREES * progress(elapsedMs)

    /**
     * 按满了吗：到点才生效。差 1 毫秒也不算。
     */
    fun completed(elapsedMs: Long): Boolean = elapsedMs >= HOLD_MS

    /**
     * 短按松手后的提示：说清「按住 1 秒」与「松手取消」，不装作已经停了。
     *
     * 文案与判定同源，界面不必再拼一遍数字。
     */
    fun hint(): String = "按住 1 秒才会停止（松手取消）"
}
