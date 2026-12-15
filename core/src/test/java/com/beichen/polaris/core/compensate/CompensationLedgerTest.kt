package com.beichen.polaris.core.compensate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 「出了设备边界的事」账本（§11.20.5 的第二样）。
 *
 * 走**真实临时目录**而不是内存里假装：这一页的全部价值在「事后」，
 * 而事后最常见的形态是「进程被杀过一次」。只测内存等于没测。
 */
class CompensationLedgerTest {

    private fun tmp(): File =
        File(Files.createTempDirectory("compensate").toFile(), "compensate/notes.json")

    private fun entry(text: String, at: Long) = Compensation.entryOf(text, at)!!

    @Test
    fun `记一条就落盘，重开还在`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        CompensationLedger(file) { at }.record(listOf(entry("转账给张三", at)), at)

        val reopened = CompensationLedger(file) { at }
        assertEquals(1, reopened.size())
        assertEquals("transfer", reopened.snapshot().first().rule)
        assertEquals("转账给张三", reopened.snapshot().first().subject)
    }

    @Test
    fun `同一批里同一个对象只记一条，次数相加`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        // 审批重试会连点两次：记两条会让用户以为真转了两笔。
        ledger.record(listOf(entry("转账给张三", at), entry("转账给张三", at + 500)), at + 500)
        assertEquals(1, ledger.size())
        assertEquals(2, ledger.snapshot().first().hits)
        // 时间取最早的那次：多报一分钟就是「用户以为还来得及」。
        assertEquals(at, ledger.snapshot().first().at)
    }

    @Test
    fun `同一个对象的两笔不同金额不会被合并`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三 200 元", at), entry("转账给张三 500 元", at)), at)
        assertEquals(2, ledger.size())
    }

    @Test
    fun `超过 48 小时的记录会被清掉，刚过期的留着`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三", at)), at)
        // 47 小时后：还在（转账 24 小时窗口已过，但清单要留到第二天）。
        ledger.record(listOf(entry("确认支付", at + 47 * 3_600_000L)), at + 47 * 3_600_000L)
        assertEquals(2, ledger.size())
        // 49 小时后：老的那条清掉。
        val later = at + 49 * 3_600_000L
        val reopened = CompensationLedger(file) { later }
        assertEquals(1, reopened.size())
        assertEquals("payment", reopened.snapshot().first().rule)
    }

    @Test
    fun `容量上限按最老的淘汰，最新的始终在`() {
        val file = tmp()
        val base = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { base }
        for (i in 1..CompensationLedger.MAX_NOTES + 5) {
            val at = base + i
            ledger.record(listOf(entry("转账给张三 $i 元", at)), at)
        }
        assertEquals(CompensationLedger.MAX_NOTES, ledger.size())
        assertTrue(ledger.snapshot().first().subject.endsWith("元"))
        assertTrue(
            "最新的那条必须在",
            ledger.snapshot().any { it.subject.contains("${CompensationLedger.MAX_NOTES + 5} 元") }
        )
    }

    @Test
    fun `countSince 只数这一回合新增的`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三", at - 10_000)), at)
        ledger.record(listOf(entry("确认支付", at + 1_000)), at + 1_000)
        assertEquals(1, ledger.countSince(at))
    }

    @Test
    fun `清空之后文件里也空，重开不会回来`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三", at)), at)
        ledger.clear()
        assertTrue(ledger.snapshot().isEmpty())
        assertTrue("清空必须落盘", CompensationLedger(file) { at }.snapshot().isEmpty())
    }

    @Test
    fun `文件是坏的时候当作空账本，不抛异常`() {
        val file = tmp()
        file.parentFile?.mkdirs()
        file.writeText("{ 这不是 JSON")
        val ledger = CompensationLedger(file) { 0L }
        assertEquals(0, ledger.size())
        ledger.record(listOf(entry("转账给张三", 1L)), 1L)
        assertEquals(1, ledger.size())
    }

    @Test
    fun `部分撤回登记落盘，重开还在，原始记录不动`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三 200 元", at)), at)

        val out = ledger.partial(at, "transfer", "150", at + 60_000)
        assertTrue(out.message, out.ok)

        val reopened = CompensationLedger(file) { at + 60_000 }
        val note = reopened.snapshot().first()
        assertEquals(15000L, note.doneCents)
        assertEquals(1, note.doneTimes)
        assertEquals(0L, note.settledAt)
        assertEquals("转账给张三 200 元", note.subject)
        assertEquals(at, note.at)
    }

    @Test
    fun `超额或填错的登记不落盘、不改进度`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三 200 元", at)), at)
        assertEquals(true, ledger.partial(at, "transfer", "150", at).ok)

        assertEquals(false, ledger.partial(at, "transfer", "80", at + 1).ok)
        assertEquals(false, ledger.partial(at, "transfer", "1.999", at + 2).ok)
        assertEquals(15000L, CompensationLedger(file) { at }.snapshot().first().doneCents)
    }

    @Test
    fun `全部撤完与清掉登记都落盘`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三 200 元", at)), at)
        ledger.partial(at, "transfer", "50", at + 10)
        val settled = ledger.settle(at, "transfer", at + 20)
        assertTrue(settled.ok)
        val afterSettle = CompensationLedger(file) { at + 20 }.snapshot().first()
        assertEquals(20000L, afterSettle.doneCents)
        assertEquals(at + 20, afterSettle.settledAt)

        assertTrue(ledger.resetPartial(at, "transfer"))
        val afterReset = CompensationLedger(file) { at + 20 }.snapshot().first()
        assertEquals(0L, afterReset.doneCents)
        assertEquals(0, afterReset.doneTimes)
        assertEquals(0L, afterReset.settledAt)
        assertEquals("转账给张三 200 元", afterReset.subject)
    }

    @Test
    fun `找不到那一笔时拒绝，不凭空造记录`() {
        val file = tmp()
        val at = 1_700_000_000_000L
        val ledger = CompensationLedger(file) { at }
        ledger.record(listOf(entry("转账给张三 200 元", at)), at)

        val wrongRule = ledger.partial(at, "payment", "50", at)
        assertFalse(wrongRule.ok)
        assertTrue("要说清找不到：${wrongRule.message}", wrongRule.message.contains("找不到这一条"))
        assertFalse(ledger.partial(at + 1, "transfer", "50", at).ok)
        assertFalse(ledger.settle(at, "payment", at).ok)
        assertFalse(ledger.resetPartial(at, "payment"))
        assertEquals(1, ledger.size())
    }

    @Test
    fun `半截记录不会让整份账本丢掉——未知字段被忽略`() {
        val file = tmp()
        file.parentFile?.mkdirs()
        val at = 1_700_000_000_000L
        file.writeText(
            """
            [{"rule":"transfer","label":"转账","subject":"转账给张三","how":"点撤销","who":"对方",
              "at":$at,"deadlineAt":${at + 86_400_000},"hits":1,"futureField":"x"}]
            """.trimIndent()
        )
        val ledger = CompensationLedger(file) { at }
        assertEquals(1, ledger.size())
        assertFalse(ledger.snapshot().first().label.isBlank())
        // 老文件没有进度字段：按未处理读，不是坏数据。
        assertEquals(0L, ledger.snapshot().first().doneCents)
        assertEquals(0L, ledger.snapshot().first().settledAt)
    }
}
