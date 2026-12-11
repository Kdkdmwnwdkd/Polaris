package com.beichen.polaris.ui

/**
 * 流尾心跳（总表 §5.3）：**超过 20 秒没有新内容，就说一句。**
 *
 * ## 为什么这条是 §2 的强制配套
 *
 * §2 定的是「过程实时，结果整段」——正文攒着一次性给。代价是：正文出来的那二十秒，
 * 屏幕上只有「思考中」转圈，**和卡死长得一模一样**。用户不知道是在憋大招还是已经死了，
 * 只能杀掉重来；重来一次又白花一遍 token。
 *
 * 一句「已 35 秒无新内容 · 可中断重试」把这两种状态分开，且给出动作。
 *
 * ## 为什么判定要独立成纯函数
 *
 * 它有四个边界，真机上一次只可能撞见一个，剩下的全靠猜：
 *
 * | 边界 | 写错的后果 |
 * |---|---|
 * | 19.9 秒就显示 | 每次正常长回答都闪一下，用户学会无视它 → 真卡住时也看不见 |
 * | 运行结束还显示 | 消息已经答完了，底下挂一行「已 80 秒无新内容」，像没答完 |
 * | 时钟回拨（now < last）崩溃或显示负数 | `Monotonic` 正常时不会发生，但墙钟会 |
 * | 文案写死「20 秒」 | 真的卡了 3 分钟，用户看到「已 20 秒」，以为刚卡 |
 *
 * 前三条都不会崩，只会在真机上烂。
 */

object HeartbeatPolicy {

    /** 多久没动静开始提示。低于这个值会闪，见类注释。 */
    const val THRESHOLD_MS: Long = 20_000L

    /** UI 侧轮询间隔。只影响文案里的秒数跟手程度，不影响判定阈值。 */
    const val TICK_MS: Long = 1_000L

    /**
     * 现在该不该显示心跳。
     *
     * @param running 这一轮是否还在跑（跑完立刻收起，不留残影）
     * @param lastActivityAt 最后一次有新内容的时刻（单调时钟）
     * @param now 当前时刻（同一时钟源）
     */
    fun shouldShow(running: Boolean, lastActivityAt: Long, now: Long): Boolean {
        if (!running) return false
        // 时钟回拨：宁可不说，也不要说「已 -3 秒」
        if (now < lastActivityAt) return false
        return now - lastActivityAt >= THRESHOLD_MS
    }

    /**
     * 提示文案。
     *
     * 秒数取实际等待时长而不是固定 20——固定值会让「刚卡」和「卡了三分钟」看起来一样，
     * 而这两者的处置完全不同（前者再等，后者该杀）。
     */
    fun text(elapsedMs: Long): String {
        val seconds = elapsedMs.coerceAtLeast(0L) / 1000L
        return "已 $seconds 秒无新内容 · 可中断重试"
    }
}
