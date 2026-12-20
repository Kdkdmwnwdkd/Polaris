package com.beichen.polaris.core.agent

/**
 * §11.17.4 (4)：连续 3 分钟没有新操作，任务自动结束。
 *
 * ## 为什么是「终止」而不是「提示」
 *
 * 手机上的任务大多 20 秒到 5 分钟。卡住时（模型请求挂住、工具等一个永远不出现的
 * 界面）如果没有出口，用户看到的是「一直在转」——他既不知道还要等多久，也不知道
 * 该不该按停止。DSH-Go 给的是阈值 3 分钟的**终止**：不是再弹一句提示，而是把这一轮
 * 收掉并说清原因。它和 §7 的「20 秒无新内容提示」不冲突：一个提醒、一个收尾。
 *
 * ## 三条口径
 *
 *  - **阈值整整 3 分钟**（[LIMIT_MS] = 180000ms），差 1 毫秒不算到点；
 *  - **没有锚点不算空闲**：首轮还没开始、或状态被清过时，不能把「不知道闲了多久」
 *    当成「闲了很久」；
 *  - **时钟回拨不算空闲**：系统时间被往回调时 `now - last` 是负数，按 0 处理；
 *    否则会算出「负闲了很久」或按绝对值误判到点。
 *
 * 只做纯判定，不碰协程与线程：计时器、事件喂入与「暂停等待用户」在 `IdleWatch`。
 */
object IdleEnd {

    /** 连续无新操作多久才自动结束：DSH-Go 的 3 分钟。 */
    const val LIMIT_MS: Long = 3 * 60_000L

    /**
     * 从 [lastActivityMs] 到 [nowMs] 的空闲毫秒数。
     *
     * 没有锚点（`<= 0`）或时钟回拨（`now <= last`）一律按 0——「读不到」不是「等很久」。
     */
    fun idleMs(lastActivityMs: Long, nowMs: Long): Long =
        if (lastActivityMs <= 0L || nowMs <= lastActivityMs) 0L else nowMs - lastActivityMs

    /**
     * 到点了吗：满 [LIMIT_MS] 才结束，差 1 毫秒不算。
     */
    fun shouldEnd(lastActivityMs: Long, nowMs: Long): Boolean =
        idleMs(lastActivityMs, nowMs) >= LIMIT_MS

    /**
     * 自动结束时给用户的一句话：说清**原因**、**不是模型出错**、以及**怎么接着做**。
     *
     * 三件事缺一不可：只说「已停止」用户会以为是模型失败；不说「继续」他就不知道
     * 进度还在、只是断在这里。
     */
    fun notice(): String =
        "已连续 3 分钟没有任何新操作，这一轮已自动结束（不是模型出错）。说「继续」可从断点接着做。"
}
