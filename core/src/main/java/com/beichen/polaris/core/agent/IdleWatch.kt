package com.beichen.polaris.core.agent

import com.beichen.polaris.core.AgentLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * §11.17.4 (4)：看住一轮有没有新动静，连续 3 分钟没有就调 [onIdle] 收掉。
 *
 * ## 什么算「新操作」
 *
 * 三类都算，任意一条都重置计时：
 *  - **回合事件**：`TurnStarted` / `LlmCallStarted` / `LlmCallEnded` / 工具开始与结束 /
 *    `StepClosed` 等（经 [wrap] 包在观察者外面，不改观察者自身）；
 *  - **流式增量**：正文与思考的每一段（`GenerationRunController` 调 [touch]）——
 *    模型正在连续吐字不是卡住，不能按 3 分钟把它掐掉；
 *  - **用户在操作**：[wrap] 的 `waitingForUser` 为真时（审批卡、提问卡、计划卡、
 *    接力卡挂着）每拍视为有动静——在等用户，不是任务卡住。
 *
 * ## 为什么用 `TICK_MS` 的轮询而不是每 3 分钟一次的定时器
 *
 * 定时器到点时得知道「最后一次活动是什么时候」；轮询每 5 秒问一次 [IdleEnd.shouldEnd]，
 * 判定仍是纯函数、与时钟回拨/无锚点的边界同源。5 秒粒度对 3 分钟阈值足够，且
 * 用户一操作下一拍就重置。
 *
 * ## 只调一次
 *
 * [ending] 在调用 [onIdle] 前置位，防止 `stop()` 收尾前又有一拍重复触发；新回合
 * 的 `TurnStarted` 会清零。回合结束（`TurnEnded`）立刻 [disarm]，不在两轮之间空转。
 *
 * 自动结束的标记经 [consumeAutoEnded] 一次性交给停止文案：用户要看到的是
 * 「3 分钟没动静被收掉、可以继续说继续」，而不是一句冷冰冰的「已停止」。
 */
object IdleWatch {

    /** 心跳间隔：5 秒问一次纯判定，对 3 分钟阈值足够。 */
    const val TICK_MS: Long = 5_000L

    @Volatile private var lastActivityMs: Long = 0L
    @Volatile private var job: Job? = null
    @Volatile private var ending: Boolean = false
    @Volatile private var autoEnded: Boolean = false

    /** 记一次新动静。`@Volatile` 足够：只写一个时刻，读侧只做比较。 */
    fun touch(nowMs: Long = System.currentTimeMillis()) {
        lastActivityMs = nowMs
    }

    /**
     * 把本对象包在真实观察者外面：先按事件更新动静与计时器，再转给 [delegate]。
     *
     * @param waitingForUser 是否正挂着等用户的卡（审批 / 提问 / 计划 / 接力）。
     *   为真时计时器每拍重置——等用户不算「没有新操作」。
     * @param onIdle 到点后收掉本轮的入口（生产传 `stop()`）。
     */
    fun wrap(
        delegate: TurnObserver,
        scope: CoroutineScope,
        waitingForUser: () -> Boolean,
        onIdle: () -> Unit,
    ): TurnObserver = TurnObserver { event ->
        when (event) {
            is TurnEvent.TurnStarted -> {
                ending = false
                autoEnded = false
                touch()
                arm(scope, waitingForUser, onIdle)
            }
            is TurnEvent.TurnEnded -> {
                touch()
                disarm()
            }
            else -> touch()
        }
        delegate.onEvent(event)
    }

    private fun arm(scope: CoroutineScope, waitingForUser: () -> Boolean, onIdle: () -> Unit) {
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                if (waitingForUser()) {
                    touch()
                    continue
                }
                if (!ending && IdleEnd.shouldEnd(lastActivityMs, System.currentTimeMillis())) {
                    ending = true
                    autoEnded = true
                    AgentLogger.w("IdleWatch", "连续 3 分钟没有任何新操作，自动结束本轮")
                    runCatching { onIdle() }
                    break
                }
            }
        }
    }

    private fun disarm() {
        job?.cancel()
        job = null
    }

    /** 这一轮是不是被空闲看门收掉的；取一次即清（只让停止文案认领一次）。 */
    fun consumeAutoEnded(): Boolean {
        val v = autoEnded
        autoEnded = false
        return v
    }

    /** 计时器是否在跑（`AppGraph.resetAll` 与 harness 用）。 */
    fun isArmed(): Boolean = job?.isActive == true

    /**
     * 清场：停表并清掉时刻与标记。
     *
     * 供 [com.beichen.polaris.AppGraph.resetAll] 与测试调用（回调由调用方持有，不在此处）。
     */
    fun reset() {
        disarm()
        lastActivityMs = 0L
        ending = false
        autoEnded = false
    }
}
