package com.beichen.polaris.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * §11.19.5 时间资源第一格：一次性触发（once）与「定时继续」（ResumeLater）的纯口径。
 *
 * 每条对应一种「安静地坏掉」：
 * - 一次性到点前就响 / 到点后反复响 → 用户被提前打扰或永远关不掉；
 * - 归一化把时刻丢掉 → 存下去变成「每天一次」或永不触发；
 * - 分钟数不夹紧 → 0 分钟的通知在用户读完上一句之前就响；或排到几天后；
 * - 时长说法把 90 分钟说成 1 小时 → 用户以为 1 小时，实际 1.5 小时。
 */
class WorkflowOnceTest {

    private fun once(at: Long, enabled: Boolean = true) = Workflow(
        id = "w1",
        name = "稍后继续",
        prompt = ResumeLater.PROMPT,
        trigger = WorkflowTrigger.once(at),
        enabled = enabled
    )

    @Test
    fun `一次性触发：到点前不响，到点才响`() {
        val at = 1_800_000_000_000L
        val wf = once(at)
        assertFalse("到点前 1 毫秒不该响", isWorkflowDue(wf, null, at - 1))
        assertTrue("到点那一刻该响", isWorkflowDue(wf, null, at))
        assertTrue("过点后第一次巡检仍该响（休眠/关机补提醒）", isWorkflowDue(wf, null, at + 60_000))
    }

    @Test
    fun `一次性触发：提醒过一次后永不再响`() {
        val at = 1_800_000_000_000L
        val wf = once(at)
        assertFalse("lastRunAt 已落盘就不该再响", isWorkflowDue(wf, at, at))
        assertFalse("隔天巡检也不该复活", isWorkflowDue(wf, at, at + 86_400_000L))
    }

    @Test
    fun `一次性触发：停用与坏时刻都不响`() {
        val at = 1_800_000_000_000L
        assertFalse("停用状态下到点不响", isWorkflowDue(once(at, enabled = false), null, at + 1))
        assertFalse("atMillis=0 是坏数据，不能当成 1970 年就到期", isWorkflowDue(once(0L), null, at))
    }

    @Test
    fun `一次性归一化保留时刻，其它类型把时刻清掉`() {
        val t = WorkflowTrigger.normalized("once", 8, 0, emptyList(), 60, 123_456L)
        assertEquals(WorkflowTrigger.TYPE_ONCE, t.type)
        assertEquals(123_456L, t.atMillis)

        val daily = WorkflowTrigger.normalized("daily", 8, 0, emptyList(), 60, 123_456L)
        assertEquals(WorkflowTrigger.TYPE_DAILY, daily.type)
        assertEquals("每天任务不该带着一次性时间戳", 0L, daily.atMillis)

        val bad = WorkflowTrigger.normalized("once", 8, 0, emptyList(), 60, -5L)
        assertEquals("负时刻夹成 0（坏数据不触发）", 0L, bad.atMillis)
    }

    @Test
    fun `一次性描述写着日期与时分`() {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 18, 21, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val t = WorkflowTrigger.once(cal.timeInMillis)
        assertEquals("一次性 · 12-18 21:30", describeTrigger(t, Calendar.getInstance(TimeZone.getTimeZone("UTC"))))
        assertEquals("坏时刻只说一次性", "一次性", describeTrigger(WorkflowTrigger.once(0L), cal))
    }

    @Test
    fun `定时继续：分钟数夹到 1 分钟至 24 小时`() {
        assertEquals(1, ResumeLater.clampMinutes(0))
        assertEquals(1, ResumeLater.clampMinutes(-5))
        assertEquals(20, ResumeLater.clampMinutes(20))
        assertEquals(1440, ResumeLater.clampMinutes(1441))
        assertEquals(1440, ResumeLater.clampMinutes(2000))
    }

    @Test
    fun `定时继续：到点时刻按夹紧后的分钟算`() {
        assertEquals("0 分钟被夹成 1 分钟", 60_000L, ResumeLater.dueAt(0L, 0))
        assertEquals(1_200_000L, ResumeLater.dueAt(0L, 20))
        assertEquals(1440 * 60_000L, ResumeLater.dueAt(0L, 1441))
        assertEquals(1_000L + 600_000L, ResumeLater.dueAt(1_000L, 10))
    }

    @Test
    fun `定时继续：整小时用小时说，其余用分钟`() {
        assertEquals("20 分钟", ResumeLater.describe(20))
        assertEquals("1 小时", ResumeLater.describe(60))
        assertEquals("90 分钟", ResumeLater.describe(90))
        assertEquals("24 小时", ResumeLater.describe(1440))
        assertEquals("0 分钟被夹成 1 分钟", "1 分钟", ResumeLater.describe(0))
    }
}
