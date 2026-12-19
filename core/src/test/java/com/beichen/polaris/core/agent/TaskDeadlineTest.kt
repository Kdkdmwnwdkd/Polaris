package com.beichen.polaris.core.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * §11.19.5 时间资源第二格：任务交期（TaskDeadline）的纯口径。
 *
 * 每条都对着一种「不报错、只是把事做反」：
 *  - 分钟数不夹紧 → 0 分钟「马上停」或 999 分钟「永远不停」；
 *  - 能往后延 → 模型遇到阻力把 10 分钟改成 20 分钟，用户以为还在 10 分钟内；
 *  - 到点能续命 → 过期的交期被再设一次就复活；
 *  - 不随回合清 → 下一轮「继续」第一步就被上个任务的交期拦住；
 *  - 取错过截止 → 交期被系统 30 分钟盖过（用户说 10 分钟，实际 30 分钟才停）；
 *  - 剩余时间向下取整/不说到点 → 剩 1 毫秒显示「0 秒」，或到点仍说「还剩 0 分钟」；
 *  - 提醒窗口不限 → 离得远也每步念倒计时，真到最后 60 秒模型已经学会无视它；
 *  - 收尾文案冒充系统预算 → 用户没说过「30 分钟」，却被告诉「你说的时间到了」。
 */
class TaskDeadlineTest {

    @Before
    fun setUp() = TaskDeadline.reset()

    @After
    fun tearDown() = TaskDeadline.reset()

    @Test
    fun `设交期：分钟数夹到 1–30`() {
        assertEquals(1, TaskDeadline.clampMinutes(-3))
        assertEquals("0 分钟按 1 分钟算（马上停等于一步都做不完）", 1, TaskDeadline.clampMinutes(0))
        assertEquals(1, TaskDeadline.clampMinutes(1))
        assertEquals(10, TaskDeadline.clampMinutes(10))
        assertEquals(30, TaskDeadline.clampMinutes(30))
        assertEquals("超 30 按 30 算（再长也是系统预算先到）", 30, TaskDeadline.clampMinutes(31))
        assertEquals(30, TaskDeadline.clampMinutes(999))
    }

    @Test
    fun `设交期：第一次设置记下到点时刻`() {
        val out = TaskDeadline.set(nowMonoMs = 1_000L, rawMinutes = 10)
        assertEquals(TaskDeadline.Outcome.Set(10, 601_000L), out)
        assertEquals(600_000L, TaskDeadline.remainingMs(1_000L)!!)
        assertEquals(10, TaskDeadline.activeMinutes())
        // 0 分钟也按夹紧后的 1 分钟记，不是 0 毫秒
        TaskDeadline.reset()
        assertEquals(
            TaskDeadline.Outcome.Set(1, 1_000L + 60_000L),
            TaskDeadline.set(nowMonoMs = 1_000L, rawMinutes = 0)
        )
    }

    @Test
    fun `同一回合只缩不延：往后推被拒且原交期不动`() {
        TaskDeadline.set(0L, 10) // 到点 600_000
        val out = TaskDeadline.set(60_000L, 10) // 想重新要 10 分钟 → 到点 660_000
        assertEquals(TaskDeadline.Outcome.Longer(10, 600_000L), out)
        assertEquals("被拒后原交期不动", 540_000L, TaskDeadline.remainingMs(60_000L)!!)
        assertEquals(10, TaskDeadline.activeMinutes())
    }

    @Test
    fun `缩到同一时刻算缩短；先夹紧分钟数再判`() {
        TaskDeadline.set(0L, 10) // 到点 600_000
        // t=60_000 再要 9 分钟 → 正好同一时刻 600_000：算缩短，不算延期
        assertEquals(
            TaskDeadline.Outcome.Shortened(10, 9, 600_000L),
            TaskDeadline.set(60_000L, 9)
        )
        // 要 5 分钟 → 到点 360_000：剩余必须真的变少
        assertEquals(
            TaskDeadline.Outcome.Shortened(9, 5, 360_000L),
            TaskDeadline.set(60_000L, 5)
        )
        assertEquals(300_000L, TaskDeadline.remainingMs(60_000L)!!)
        // 先夹紧再判：999 分钟被夹成 30 分钟（到点 1_860_000 > 360_000）→ 仍被拒，不是「接受一个 999 分钟的延期」
        assertEquals(TaskDeadline.Outcome.Longer(5, 360_000L), TaskDeadline.set(60_000L, 999))
        assertEquals(300_000L, TaskDeadline.remainingMs(60_000L)!!)
    }

    @Test
    fun `到点后不能靠再设一次续命`() {
        TaskDeadline.set(0L, 1) // 到点 60_000
        assertEquals("到点那一刻剩 0", 0L, TaskDeadline.remainingMs(60_000L)!!)
        assertEquals("过点是负数", -1L, TaskDeadline.remainingMs(60_001L)!!)
        val out = TaskDeadline.set(60_001L, 1) // 到点 120_001 > 60_000 → 拒
        assertEquals(TaskDeadline.Outcome.Longer(1, 60_000L), out)
        assertEquals("到期时刻没有被续上", -1L, TaskDeadline.remainingMs(60_001L)!!)
    }

    @Test
    fun `reset 后不带旧交期进下一回合`() {
        TaskDeadline.set(0L, 10)
        TaskDeadline.reset()
        assertNull("reset 后没有剩余", TaskDeadline.remainingMs(0L))
        assertNull(TaskDeadline.activeMinutes())
        assertNull("reset 后不再提醒", TaskDeadline.reminder(590_000L))
        assertEquals("reset 后 cap 回系统截止", 7_777L, TaskDeadline.capEndsAt(7_777L))
        // 下一回合重新设 30 分钟，不再受上一回合 10 分钟的限制
        assertEquals(TaskDeadline.Outcome.Set(30, 1_800_000L), TaskDeadline.set(0L, 30))
    }

    @Test
    fun `capEndsAt 取系统截止与交期更早者`() {
        assertEquals("没交期时原样返回系统截止", 50_000L, TaskDeadline.capEndsAt(50_000L))
        TaskDeadline.set(0L, 1) // 交期到点 60_000
        assertEquals("系统截止更早 → 取系统", 50_000L, TaskDeadline.capEndsAt(50_000L))
        assertEquals("交期更早 → 取交期", 60_000L, TaskDeadline.capEndsAt(9_999_999L))
        assertEquals("相等时就是它", 60_000L, TaskDeadline.capEndsAt(60_000L))
    }

    @Test
    fun `describeRemaining 向上取整到秒，到点说「到点了」`() {
        assertEquals("到点了", TaskDeadline.describeRemaining(0L))
        assertEquals("负也说到点了", "到点了", TaskDeadline.describeRemaining(-5_000L))
        assertEquals("还剩 1 毫秒也说 1 秒", "1 秒", TaskDeadline.describeRemaining(1L))
        assertEquals("不足 1 秒向上取整", "1 秒", TaskDeadline.describeRemaining(999L))
        assertEquals("1 秒", TaskDeadline.describeRemaining(1_000L))
        assertEquals("整分钟说分钟", "1 分钟", TaskDeadline.describeRemaining(60_000L))
        assertEquals("分秒混说", "2 分 5 秒", TaskDeadline.describeRemaining(125_000L))
        assertEquals("10 分钟", TaskDeadline.describeRemaining(600_000L))
        assertEquals("59.001 秒进位成 1 分钟", "1 分钟", TaskDeadline.describeRemaining(59_001L))
    }

    @Test
    fun `reminder 只在最后 60 秒出现，并且叫模型别再开新步骤`() {
        assertNull("没定交期不提醒", TaskDeadline.reminder(0L))
        TaskDeadline.set(0L, 10) // 到点 600_000
        assertNull("离得远不念倒计时", TaskDeadline.reminder(0L))
        assertNull("还剩 61 秒仍不提醒", TaskDeadline.reminder(539_000L))
        val note = TaskDeadline.reminder(540_000L)
        assertTrue("最后 60 秒要提醒：$note", note != null && "交期提醒" in note && "1 分钟" in note)
        assertTrue("要明确叫它别再开新步骤", "别再开新步骤" in note!!)
        val last = TaskDeadline.reminder(599_000L)!!
        assertTrue("最后 1 秒还在提醒：$last", "1 秒" in last)
        assertNull("到点后不再提醒（步边界会收尾）", TaskDeadline.reminder(600_000L))
    }

    @Test
    fun `stopMessage 写清是交期到点、按「继续」做剩下的`() {
        val msg = TaskDeadline.stopMessage(10)
        assertTrue("要写明交期几分钟：$msg", "交期 10 分钟" in msg)
        assertTrue("要说是「你说的时间」到了，不是系统预算", "到你说的时间了" in msg)
        assertTrue("要说明保留与继续", "回复「继续」" in msg && "交期只管这一轮" in msg)
        assertTrue("不能冒充系统预算的文案", "连续运行" !in msg)
    }
}
