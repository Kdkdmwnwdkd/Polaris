package com.beichen.polaris.core.compensate

import com.beichen.polaris.core.agent.UiDangerWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 补偿路径（§11.20.5）：出了设备边界之后「怎么撤、多久内、找谁」。
 *
 * 这些断言守的是「说了等于没说」的四类坏法：
 *  - 编一个用户会照着做的期限（30 分钟内可取消）；
 *  - 过期了还说「还能撤」，用户点进一个没有撤销入口的页面；
 *  - 高危词加了词却没有归属，钱的事没人说怎么救；
 *  - 把「付款码」这种入口记成一次付款。
 */
class CompensationTest {

    @Test
    fun `转账给的是 24 小时窗口，付款给的是没有确定期限`() {
        val transfer = Compensation.of("转账给张三")
        assertNotNull(transfer)
        assertEquals("transfer", transfer!!.id)
        assertEquals(Compensation.TRANSFER_WINDOW_MS, transfer.windowMs)

        val pay = Compensation.of("确认支付")
        assertNotNull(pay)
        assertEquals("payment", pay!!.id)
        assertEquals("编一个期限比没有更坏", Compensation.NO_WINDOW, pay.windowMs)
    }

    @Test
    fun `最长的词赢——申请退款不会记成付款`() {
        assertEquals("refund", Compensation.of("申请退款")?.id)
        assertEquals("order", Compensation.of("提交订单")?.id)
        assertEquals("message", Compensation.of("发送消息")?.id)
    }

    @Test
    fun `入口不算动作——付款码、支付密码、收款码都不记`() {
        assertNull(Compensation.of("付款码"))
        assertNull(Compensation.of("支付密码"))
        assertNull(Compensation.of("收款码"))
        assertNull(Compensation.of("扫码付"))
    }

    @Test
    fun `高危词表每一条都有归属，且动作类必须能给出补偿路径`() {
        val words = UiDangerWords.words()
        assertTrue("词表不该为空", words.isNotEmpty())
        words.forEach { w ->
            val cover = Compensation.COVER[w]
            assertNotNull("高危词「$w」没有归属（动作还是入口？）", cover)
            if (cover == Compensation.Coverage.ACT) {
                assertNotNull("「$w」是动作，却给不出怎么撤", Compensation.of(w))
            } else {
                assertNull("「$w」登记为入口，却被判成了动作", Compensation.of(w))
            }
        }
    }

    @Test
    fun `归属表里不能有词表里不存在的死条目`() {
        val words = UiDangerWords.words().toSet()
        Compensation.COVER.keys.forEach { w ->
            assertTrue("「$w」已经不在高危词表里，归属条目成了死规则", w in words)
        }
    }

    @Test
    fun `规则表每一条都写清了怎么撤与找谁，且 id 不重复`() {
        assertEquals("id 不能重复", Compensation.RULES.size, Compensation.RULES.map { it.id }.toSet().size)
        Compensation.RULES.forEach { r ->
            assertTrue("${r.id} 的 how 太短，等于没说", r.how.length >= 12)
            assertTrue("${r.id} 的 who 太短，等于没说", r.who.length >= 2)
            assertTrue("${r.id} 没有主词", r.anyOf.isNotEmpty())
        }
    }

    private fun entry(text: String, at: Long = 1_000_000L): Compensation.Entry =
        Compensation.entryOf(text, at)!!

    @Test
    fun `窗口内说还剩，过期后必须改口且不再暗示还有入口`() {
        val e = entry("转账给张三", at = 0L)
        val day = 24L * 60 * 60 * 1000
        assertEquals(Compensation.State.OPEN, Compensation.state(e, day - 60_000))
        assertTrue(Compensation.statusText(e, day - 60_000).startsWith("还剩"))
        assertEquals(Compensation.State.EXPIRED, Compensation.state(e, day + 60_000))
        val expired = Compensation.statusText(e, day + 60_000)
        assertTrue("过期后不许再说还能撤：$expired", expired.startsWith("已经过期"))
        assertFalse("过期文案里不该出现「还剩」", expired.contains("还剩"))
    }

    @Test
    fun `没有确定期限既不是永久，也不该说还剩`() {
        val e = entry("确认支付", at = 0L)
        assertEquals(Compensation.State.OPEN_ENDED, Compensation.state(e, 10L * 24 * 3600_000))
        val text = Compensation.statusText(e, 0L)
        assertTrue(text, text.contains("没有确定期限"))
        assertFalse("没有期限不能说「还剩」", text.contains("还剩"))
    }

    @Test
    fun `时钟回拨按刚开始算，且剩余时间不会超过窗口本身`() {
        val e = entry("转账给张三", at = 5_000L)
        // 记录时刻比现在晚：按 at 起算，剩余正好一个窗口。
        assertEquals(Compensation.TRANSFER_WINDOW_MS, Compensation.leftMs(e, 0L))
        assertEquals(Compensation.State.OPEN, Compensation.state(e, 0L))
    }

    @Test
    fun `对象文案原样保留——不抹数字，两笔转账不能被合成一条`() {
        val a = Compensation.entryOf("转账给张三 200 元", 1L)!!
        val b = Compensation.entryOf("转账给张三 500 元", 2L)!!
        assertEquals("转账给张三 200 元", a.subject)
        assertTrue("金额必须留在文案里", a.subject.contains("200"))
        assertTrue("两笔不同的转账不是同一条", a.subject != b.subject)
    }

    @Test
    fun `对象太长会截断，但不会截成空串`() {
        val e = Compensation.entryOf("转账".repeat(60), 1L)!!
        assertEquals(Compensation.MAX_SUBJECT, e.subject.length)
        assertTrue(e.subject.isNotEmpty())
    }

    @Test
    fun `空文案与纯空白判不出规则，不记账`() {
        assertNull(Compensation.of(""))
        assertNull(Compensation.of("   "))
        assertNull(Compensation.entryOf("返回", 1L))
    }

    @Test
    fun `时长写法不写 0——一分钟以内说「不到 1 分钟」`() {
        assertEquals("不到 1 分钟", Compensation.span(0))
        assertEquals("不到 1 分钟", Compensation.span(59_000))
        assertEquals("1 分钟", Compensation.span(60_000))
        assertEquals("1 小时", Compensation.span(3_600_000))
        assertEquals("2 天", Compensation.span(2L * 24 * 3_600_000))
    }

    @Test
    fun `小票那句只说条数与最近一笔，细节留给清单页`() {
        val now = 1_000L
        val open = Compensation.entryOf("转账给张三", now - 60_000)!!
        val expired = Compensation.entryOf("确认支付", now - 72L * 3_600_000)!!
        val line = Compensation.summary(listOf(open, expired), now)
        assertNotNull(line)
        assertTrue("要说清有几条：$line", line!!.contains("2 步"))
        assertTrue("要给出去处：$line", line.contains("设置 → 数据"))
        assertTrue("要说最近一笔还剩多久：$line", line.contains("还剩"))
        assertNull("没有条目就不说话", Compensation.summary(emptyList(), now))
    }

    @Test
    fun `全是过期条目时，小票不说还剩`() {
        val now = 10L * 24 * 3_600_000
        val expired = Compensation.entryOf("转账给张三", 0L)!!
        val line = Compensation.summary(listOf(expired), now)!!
        assertFalse(line, line.contains("还剩"))
        assertTrue(line, line.contains("过期"))
    }
}
