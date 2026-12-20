package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.6 (3)：自动续跑的重试退避（让被杀后的自动重试不要紧贴着再来）。
 *
 * 只编 `AutoResumePolicy.kt` + 这个文件（外加它需要的 `AgentRunState` 定义）就够跑，
 * 所以每一条口径都能进变异门禁。坏法全是「不报错、只是等错了」：
 *  - 首次续跑就被退避挡住；
 *  - 退避时间不翻倍 / 不封顶 / 封顶太早；
 *  - 到点不放行（差 1 毫秒多等）或没到点就放行；
 *  - 拿 `updatedAt` 当锚点（每完成一步就刷新，退避时有时无）；
 *  - 老数据没有时间戳就永远不再续跑；
 *  - 熔断优先于退避被反过来（次数已超限却先报退避）；
 *  - 退避期间还说话/覆盖启动提示。
 */
class AutoResumeBackoffTest {

    private val now = 1_700_000_000_000L

    private fun state(
        attempts: Int = 0,
        lastAutoResumeAt: Long = 0L,
        updatedAt: Long = now - 60_000L,
    ) = AgentRunState(
        sessionId = "sess-1",
        prompt = "把 README 整理成中文",
        stepIndex = 2,
        status = AgentRunState.STATUS_INTERRUPTED,
        startedAt = now - 600_000L,
        updatedAt = updatedAt,
        doneTools = listOf("read_file", "write_file"),
        note = "上次被中断",
        autoResumeAttempts = attempts,
        lastAutoResumeAt = lastAutoResumeAt,
    )

    private fun decide(st: AgentRunState, at: Long = now) = AutoResumePolicy.decide(
        AutoResumeInput(
            state = st,
            nowMs = at,
            activeSessionId = "sess-1",
            sessionExists = true,
            enabled = true,
            hasModel = true,
            isRunning = false,
            inputBlank = true,
            unknownWrites = 0,
        )
    )

    @Test
    fun `未续跑过不设退避：attempts 为 0 时不看时间戳`() {
        // 第一次续跑（attempts=0）即便带着时间戳，也不该被退避挡住。
        val v = decide(state(attempts = 0, lastAutoResumeAt = now))
        assertEquals(AutoResumeDecision.RESUME, v.decision)
        assertEquals(AutoResumeReason.OK, v.reason)
        assertEquals(0L, AutoResumePolicy.retryBackoffMs(0))
        assertEquals(0L, AutoResumePolicy.retryBackoffMs(-3))
    }

    @Test
    fun `旧数据无续跑时间戳照常续跑`() {
        // 老版本写下的状态有 attempts 但 lastAutoResumeAt 缺省为 0；升级后不能因此把可续进度废掉。
        // 故意把 now 取小（10 秒）——如果忘了判「时间戳 > 0」，它会落进 30 秒退避里被跳过。
        val v = decide(state(attempts = 1, lastAutoResumeAt = 0L), at = 10_000L)
        assertEquals(AutoResumeDecision.RESUME, v.decision)
        assertEquals(AutoResumeReason.OK, v.reason)
    }

    @Test
    fun `第一次冷启动要等 30 秒：差 1 毫秒仍跳过、满 30 秒放行`() {
        val st = state(attempts = 1, lastAutoResumeAt = now)

        // 差 1 毫秒不算到点。
        val early = decide(st, at = now + 29_999L)
        assertEquals(AutoResumeDecision.SKIP, early.decision)
        assertEquals(AutoResumeReason.RETRY_BACKOFF, early.reason)

        // 正好满 30 秒就放行（边界属于用户，不多等这一毫秒）。
        val onTime = decide(st, at = now + 30_000L)
        assertEquals(AutoResumeDecision.RESUME, onTime.decision)
        assertEquals(AutoResumeReason.OK, onTime.reason)
    }

    @Test
    fun `重试间隔逐次翻倍并封顶 10 分钟`() {
        assertEquals(30_000L, AutoResumePolicy.retryBackoffMs(1))
        assertEquals(60_000L, AutoResumePolicy.retryBackoffMs(2))
        assertEquals(120_000L, AutoResumePolicy.retryBackoffMs(3))
        assertEquals(240_000L, AutoResumePolicy.retryBackoffMs(4))
        assertEquals(480_000L, AutoResumePolicy.retryBackoffMs(5))
        assertEquals(600_000L, AutoResumePolicy.retryBackoffMs(6))
        // 再翻倍也不得超过 10 分钟（防止无限拉长 / 移位溢出）。
        assertEquals(600_000L, AutoResumePolicy.retryBackoffMs(7))
        assertEquals(600_000L, AutoResumePolicy.retryBackoffMs(100))
        assertEquals(600_000L, AutoResumePolicy.RETRY_MAX_MS)
    }

    @Test
    fun `退避期只跳过不说话`() {
        val v = decide(state(attempts = 1, lastAutoResumeAt = now), at = now + 10_000L)
        assertEquals(AutoResumeDecision.SKIP, v.decision)
        assertTrue("SKIP 不该有提示（启动提示已在教用户说继续）", v.message.isEmpty())
    }

    @Test
    fun `时钟回拨按退避处理`() {
        // 系统时间往回拨导致时间戳在未来：按「还没等够」处理，不能立刻重试。
        val st = state(attempts = 1, lastAutoResumeAt = now + 60_000L)
        val v = decide(st, at = now)
        assertEquals(AutoResumeDecision.SKIP, v.decision)
        assertEquals(AutoResumeReason.RETRY_BACKOFF, v.reason)
    }

    @Test
    fun `熔断优先于退避：次数超限仍报 ATTEMPT_LIMIT`() {
        // 已经续满 2 次：哪怕才过去 1 毫秒，也应报「停止自动继续」，而不是说「稍后再试」。
        val st = state(attempts = 2, lastAutoResumeAt = now)
        val v = decide(st, at = now + 1_000L)
        assertEquals(AutoResumeDecision.PROMPT_ONLY, v.decision)
        assertEquals(AutoResumeReason.ATTEMPT_LIMIT, v.reason)
    }

    @Test
    fun `退避看续跑时间不看 updatedAt`() {
        // updatedAt 刚刷新（每完成一步都会变）但续跑已过去 40 秒 → 已过退避，可续。
        val fresh = state(attempts = 1, lastAutoResumeAt = now - 40_000L, updatedAt = now)
        assertEquals(AutoResumeDecision.RESUME, decide(fresh).decision)

        // 反过来：updatedAt 很旧但刚续跑过 5 秒 → 仍在退避内。
        val justTried = state(attempts = 1, lastAutoResumeAt = now, updatedAt = now - 999_000L)
        val v = decide(justTried, at = now + 5_000L)
        assertEquals(AutoResumeDecision.SKIP, v.decision)
        assertEquals(AutoResumeReason.RETRY_BACKOFF, v.reason)
    }
}
