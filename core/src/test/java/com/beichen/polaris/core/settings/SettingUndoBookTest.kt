package com.beichen.polaris.core.settings

import com.beichen.polaris.core.agent.ApprovalTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置撤销的窗口（§11.21.3 未做项 ②）。
 *
 * 与文件撤销（`UndoWindow`）同一套纪律：超时即接受、失败说状态、新动作顶掉旧的。
 * 多出来的一条是本模块独有的——**撤销之前这一项又被改过，就不撤**。
 * 少了它，15 秒内手快改两次，按撤销会把第二次的修改悄悄抹掉，
 * 用户只会觉得「设置自己变回去了」。
 */
class SettingUndoBookTest {

    private var now = 1_000_000L

    private fun book(span: Long = SettingUndoBook.DEFAULT_SPAN_MS) = SettingUndoBook(span)

    /** 撤销要写回的值（默认期望，测试里逐条覆盖）。 */
    private val off = SettingValue.Flag(false)

    @Test
    fun `开窗之后 15 秒内可撤`() {
        val b = book()
        val o = b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)
        assertEquals(15_000L, o.remainingMs(now))
        assertNotNull(b.peek(now))
        assertEquals("打开「自动续跑」", o.label)
    }

    @Test
    fun `第 15 秒整就过期：晚一秒也不能算`() {
        val b = book()
        b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)
        assertNotNull("23 999 毫秒时还在", b.peek(now + 14_999))
        assertNull("正好 15 000 毫秒已结束", b.peek(now + 15_000))
    }

    @Test
    fun `没有窗口时按撤销返回 Nothing，超时之后返回 TooLate`() {
        val b = book()
        assertEquals(
            SettingUndoBook.Take.Nothing,
            b.take(now, read = { off }, apply = { _, _ -> true })
        )

        b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)
        now += 15_000
        assertEquals(
            "超时之后责任已清，不能装作还能撤",
            SettingUndoBook.Take.TooLate,
            b.take(now, read = { off }, apply = { _, _ -> true })
        )
    }

    @Test
    fun `撤销成功写回改动前的值，并关窗`() {
        val b = book()
        b.offer(SettingId.APPROVAL_TIER, "把「审批档位」调回「逐步确认」",
            SettingValue.Tier(ApprovalTier.STRICT), SettingValue.Tier(ApprovalTier.AUTO), now)

        var written: SettingValue? = null
        val r = b.take(now + 1_000, read = { SettingValue.Tier(ApprovalTier.AUTO) }) { _, v ->
            written = v
            true
        }
        assertEquals(SettingUndoBook.Take.Undone("把「审批档位」调回「逐步确认」"), r)
        assertEquals(SettingValue.Tier(ApprovalTier.STRICT), written)
        assertNull("撤完就不能再撤", b.peek(now + 1_001))
    }

    @Test
    fun `写入失败要说清现在是什么值`() {
        val b = book()
        b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)
        val r = b.take(now, read = { off }, apply = { _, _ -> false })
        assertTrue("必须是 Failed，实际：$r", r is SettingUndoBook.Take.Failed)
        val reason = (r as SettingUndoBook.Take.Failed).reason
        assertTrue("要点名是哪一项，实际：$reason", "「自动续跑」" in reason)
        assertTrue("要说清现在是「关」，实际：$reason", "关" in reason)
    }

    @Test
    fun `第二个改动顶掉第一个窗口：按撤销只撤最近那一项`() {
        val b = book()
        b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)
        b.offer(SettingId.PLAN_MODE, "打开「计划模式」", SettingValue.Flag(true), off, now + 1)

        val o = b.peek(now + 1)!!
        assertEquals("撤的必须是刚动的那一项", SettingId.PLAN_MODE, o.id)
    }

    @Test
    fun `撤销之前又被改过：不覆盖，并说清楚`() {
        val b = book()
        b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)

        var applied = false
        val r = b.take(now + 2_000, read = { SettingValue.Flag(true) }) { _, _ ->
            applied = true
            true
        }
        assertFalse("现值已经变了，绝不能再写", applied)
        assertTrue(r is SettingUndoBook.Take.Failed)
        assertTrue("要说清为什么没撤，实际：$r", "又被改过" in (r as SettingUndoBook.Take.Failed).reason)
    }

    @Test
    fun `读不出现值也不写：不能在不知道现状时覆盖`() {
        val b = book()
        b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)

        var applied = false
        val r = b.take(now, read = { error("boom") }) { _, _ ->
            applied = true
            true
        }
        assertFalse(applied)
        assertTrue("实际：$r", r is SettingUndoBook.Take.Failed)
        assertTrue("要给下一步，实际：$r", "读不到" in (r as SettingUndoBook.Take.Failed).reason)
    }

    @Test
    fun `不可撤销的改动可以关掉旧窗口，免得按钮按下去撤错项`() {
        val b = book()
        b.offer(SettingId.AUTO_RESUME, "打开「自动续跑」", SettingValue.Flag(true), off, now)
        b.close()
        assertNull("旧气泡必须消失", b.peek(now))
        assertEquals(
            SettingUndoBook.Take.TooLate,
            b.take(now, read = { off }, apply = { _, _ -> true })
        )
    }

    @Test
    fun `空文案要兜底，不能拼出「· 12 秒内可撤」`() {
        val b = book()
        val o = b.offer(SettingId.PLAN_MODE, "   ", SettingValue.Flag(true), off, now)
        assertEquals("恢复「计划模式」", o.label)
    }

    @Test
    fun `剩余毫秒不为负：界面不该显示 -3 秒`() {
        val b = book()
        val o = b.offer(SettingId.PLAN_MODE, "打开「计划模式」", SettingValue.Flag(true), off, now)
        assertEquals(0L, o.remainingMs(now + 99_999))
    }

    @Test
    fun `reset 之后既没有窗口，也不认为「刚关过」`() {
        val b = book()
        b.offer(SettingId.PLAN_MODE, "打开「计划模式」", SettingValue.Flag(true), off, now)
        b.reset()
        assertNull(b.peek(now))
        assertEquals(
            "reset 是清场，不是用户接受——按撤销应回到 Nothing",
            SettingUndoBook.Take.Nothing,
            b.take(now, read = { off }, apply = { _, _ -> true })
        )
    }

    @Test
    fun `窗口时长必须为正：0 秒会变成「闪一下就没了」`() {
        var threw = false
        runCatching { SettingUndoBook(0) }.onFailure { threw = true }
        assertTrue("构造处必须炸，而不是运行时装作正常", threw)
    }

    @Test
    fun `档案类失败文案不露出 id`() {
        val b = book()
        val text = b.describe(SettingValue.Profile("9f1c-very-long-uuid"))
        assertEquals("另一套模型", text)
    }
}
