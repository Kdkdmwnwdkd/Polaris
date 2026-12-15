package com.beichen.polaris.core.compensate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「部分撤回」的判定与措辞（§11.20.5）。
 *
 * 每条都对着一种「不报错、只是账记错了」：四舍五入改数字、0 元算进展、
 * 超额被悄悄截断、没有总额却除百分比、结清后还能继续加。
 */
class CompensationPartialTest {

    private fun note(text: String, at: Long = 1_700_000_000_000L): Note =
        Compensation.entryOf(text, at)!!.let { e ->
            Note(e.rule, e.label, e.subject, e.how, e.who, e.at, e.deadlineAt)
        }

    private val now = 1_700_000_100_000L

    // ------------------------------------------------------------ 金额解析

    @Test
    fun `解析整数元与一两位小数`() {
        assertEquals(15000L, CompensationPartial.parseCents("150"))
        assertEquals(15050L, CompensationPartial.parseCents("150.5"))
        assertEquals(15050L, CompensationPartial.parseCents("150.50"))
        assertEquals(50L, CompensationPartial.parseCents("0.5"))
        assertEquals(120000L, CompensationPartial.parseCents("1,200"))
        assertEquals(100L, CompensationPartial.parseCents("1"))
        assertEquals(8990L, CompensationPartial.parseCents("¥89.9"))
        assertEquals(20000L, CompensationPartial.parseCents("200 元"))
    }

    @Test
    fun `三位小数直接拒绝，不四舍五入`() {
        // 1.999 被记成 2.00 就是在改用户填的数字。
        assertNull(CompensationPartial.parseCents("1.999"))
        assertNull(CompensationPartial.parseCents("150.001"))
    }

    @Test
    fun `0、负数、乱填、乱放逗号与超上限一律拒绝`() {
        listOf("", "  ", "0", "0.0", "0.00", "-5", "abc", "12元5", "1,20", "1,2345", "1.2.3", "99999999")
            .forEach { bad ->
                assertNull("「$bad」不该被当成金额", CompensationPartial.parseCents(bad))
            }
    }

    @Test
    fun `分转人话：整元不带小数，其余两位`() {
        assertEquals("200", CompensationPartial.yuan(20000))
        assertEquals("150.50", CompensationPartial.yuan(15050))
        assertEquals("0.50", CompensationPartial.yuan(50))
        assertEquals("0", CompensationPartial.yuan(0))
        assertEquals("0", CompensationPartial.yuan(-1))
    }

    // ------------------------------------------------------------ 总额识别

    @Test
    fun `从原文里认总额：带货币标记才算，取最后一条`() {
        assertEquals(20000L, CompensationPartial.totalCentsOf("转账给张三 200 元"))
        assertEquals(8990L, CompensationPartial.totalCentsOf("确认支付 ¥89.9"))
        assertEquals(120000L, CompensationPartial.totalCentsOf("转给张三 1,200 元"))
        assertEquals(2000L, CompensationPartial.totalCentsOf("满 100 元减 20 元"))
    }

    @Test
    fun `认不出总额就是未知，不拿订单号或日期当金额`() {
        assertEquals(0L, CompensationPartial.totalCentsOf("转账给张三"))
        assertEquals(0L, CompensationPartial.totalCentsOf("订单 2026-12-15 共 3 件"))
        assertEquals(0L, CompensationPartial.totalCentsOf("确认支付"))
        assertEquals(0L, CompensationPartial.totalCentsOf(""))
    }

    // ------------------------------------------------------------ 登记与结清

    @Test
    fun `第一次登记进部分撤回，累计与还差都说清`() {
        val base = note("转账给张三 200 元")
        val out = CompensationPartial.add(base, "150", now)
        assertTrue(out.message, out.ok)
        val updated = out.note!!
        assertEquals(CompensationPartial.Stage.PARTIAL, CompensationPartial.stage(updated))
        assertEquals(15000L, updated.doneCents)
        assertEquals(1, updated.doneTimes)
        assertEquals(0L, updated.settledAt)
        val text = CompensationPartial.progressText(updated)
        assertTrue("要写累计：$text", text.contains("150"))
        assertTrue("要写总额：$text", text.contains("200"))
        assertTrue("要写还差：$text", text.contains("还差 50 元"))
        assertTrue("要写明是用户自己记的：$text", text.contains("你自己记的"))
    }

    @Test
    fun `多次部分撤回累计，分次写出来`() {
        val base = note("转账给张三 200 元")
        val first = CompensationPartial.add(base, "100", now).note!!
        val second = CompensationPartial.add(first, "50", now + 1_000).note!!
        assertEquals(15000L, second.doneCents)
        assertEquals(2, second.doneTimes)
        val text = CompensationPartial.progressText(second)
        assertTrue("要说清分几次：$text", text.contains("分 2 次记的"))
        assertTrue(text.contains("还差 50 元"))
    }

    @Test
    fun `累计恰好等于总额自动结清，之后不能再加`() {
        val base = note("转账给张三 200 元")
        val first = CompensationPartial.add(base, "150", now).note!!
        val second = CompensationPartial.add(first, "50", now + 5_000).note!!
        assertEquals(CompensationPartial.Stage.DONE, CompensationPartial.stage(second))
        assertEquals(now + 5_000, second.settledAt)
        assertEquals(20000L, second.doneCents)
        val again = CompensationPartial.add(second, "1", now + 6_000)
        assertFalse(again.ok)
        assertTrue("要说清为什么拒：${again.message}", again.message.contains("已经标记全部撤回"))
        val text = CompensationPartial.progressText(second)
        assertTrue("结清后说已全部撤回：$text", text.contains("已全部撤回"))
        assertFalse("结清后不许再写还差：$text", text.contains("还差"))
    }

    @Test
    fun `超额直接拒绝且不动账，提示最多还能记多少`() {
        val base = note("转账给张三 200 元")
        val first = CompensationPartial.add(base, "150", now).note!!
        val over = CompensationPartial.add(first, "80", now + 1_000)
        assertFalse(over.ok)
        assertNull("拒绝时不许给出改过的记录", over.note)
        assertTrue("要说清上限：${over.message}", over.message.contains("最多还能记 50 元"))
        assertTrue(over.message.contains("200"))
    }

    @Test
    fun `总额未知时不设上限，也不写百分比`() {
        val base = note("确认支付")
        val out = CompensationPartial.add(base, "15", now)
        assertTrue(out.ok)
        val updated = out.note!!
        assertEquals(CompensationPartial.Stage.PARTIAL, CompensationPartial.stage(updated))
        val text = CompensationPartial.progressText(updated)
        assertTrue("要说明认不出总额：$text", text.contains("认不出总额"))
        assertFalse("不编百分比：$text", text.contains("%"))
    }

    @Test
    fun `填错金额时一个字都不动`() {
        val base = note("转账给张三 200 元")
        listOf("0", "-3", "1.999", "abc", "").forEach { bad ->
            val out = CompensationPartial.add(base, bad, now)
            assertFalse("「$bad」应被拒", out.ok)
            assertNull(out.note)
            assertTrue(out.message.isNotBlank())
        }
    }

    @Test
    fun `全部撤完：总额已知补到总额，总额未知只标结清`() {
        val known = note("转账给张三 200 元")
        val partial = CompensationPartial.add(known, "150", now).note!!
        val settled = CompensationPartial.settle(partial, now + 1_000)
        assertTrue(settled.ok)
        assertEquals(CompensationPartial.Stage.DONE, CompensationPartial.stage(settled.note!!))
        assertEquals(20000L, settled.note!!.doneCents)
        assertEquals(now + 1_000, settled.note!!.settledAt)
        assertFalse("已结清不能再结清", CompensationPartial.settle(settled.note!!, now + 2_000).ok)

        val unknown = note("确认支付")
        val s2 = CompensationPartial.settle(unknown, now).note!!
        assertEquals(CompensationPartial.Stage.DONE, CompensationPartial.stage(s2))
        assertEquals(0L, s2.doneCents)
        val text = CompensationPartial.progressText(s2)
        assertTrue(text.contains("已标记全部撤回"))
        assertTrue(text.contains("不会去核对"))
    }

    @Test
    fun `清掉登记把三样归零，原始动作字段不动`() {
        val base = note("转账给张三 200 元")
        val settled = CompensationPartial.settle(base, now).note!!
        // 必须从「已结清」的条开始清：若只从部分撤回开始，settledAt 本来就是 0，
        // 漏清结清标记也看不出来。
        val reset = CompensationPartial.reset(settled)
        assertEquals(CompensationPartial.Stage.NONE, CompensationPartial.stage(reset))
        assertEquals(0L, reset.doneCents)
        assertEquals(0, reset.doneTimes)
        assertEquals(0L, reset.settledAt)
        assertEquals(base.subject, reset.subject)
        assertEquals(base.at, reset.at)
        assertEquals(base.rule, reset.rule)
        assertEquals("", CompensationPartial.progressText(reset))
    }

    @Test
    fun `卡片状态句：已结清不再说还剩`() {
        val base = note("转账给张三 200 元")
        assertTrue(
            "未处理时照常报窗口",
            CompensationPartial.headerStatus(base, now).contains("还剩")
        )
        val settled = CompensationPartial.settle(base, now).note!!
        val header = CompensationPartial.headerStatus(settled, now)
        assertTrue("结清后改口：$header", header.contains("已撤完"))
        assertFalse("结清后不许再催：$header", header.contains("还剩"))
    }

    @Test
    fun `旧格式记录没有进度字段时按未处理读`() {
        val note = Note(
            rule = "transfer", label = "转账", subject = "转账给张三 200 元",
            how = "点撤销", who = "对方", at = now, deadlineAt = now + 86_400_000
        )
        assertEquals(0L, note.doneCents)
        assertEquals(0, note.doneTimes)
        assertEquals(0L, note.settledAt)
        assertEquals(CompensationPartial.Stage.NONE, CompensationPartial.stage(note))
        assertEquals("", CompensationPartial.progressText(note))
        assertNotNull(CompensationPartial.totalCentsOf(note.subject))
    }
}
