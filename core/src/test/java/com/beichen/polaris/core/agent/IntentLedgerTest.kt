package com.beichen.polaris.core.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * §11.19.3 意图回声第二格：意图账本（IntentLedger）的纯口径。
 *
 * 每条都对着一种「不报错、只是把回声做歪」的坏法：
 *  - 不压空白/不截长 → 带换行的长段贴进过程流，一行变一堵墙；
 *  - 空句也收 → 用户看到空引号「要做：」，以为回声是坏的；
 *  - 同回合堆条目 → 改口一次账本多一条，同一件事记成两件；
 *  - reset 清账本 → 下一回合账本空了，「意图账本第一条」还没开始就没了；
 *  - 上限失效 → 账本无限长；
 *  - seq 不递增 / clear 不复位 → 条目先后认不出，测试间串状态。
 */
class IntentLedgerTest {

    @Before
    fun setUp() = IntentLedger.clear()

    @After
    fun tearDown() = IntentLedger.clear()

    @Test
    fun `记一句：压成一行并去首尾空白`() {
        val out = IntentLedger.record(1_000L, "  我要退的是\n【订单 20261127001，￥89，\t未发货】  ")
        assertTrue(out is IntentLedger.Outcome.Echoed)
        val e = (out as IntentLedger.Outcome.Echoed).entry
        assertEquals("我要退的是 【订单 20261127001，￥89， 未发货】", e.text)
        assertTrue("不能带换行", "\n" !in e.text && "\t" !in e.text)
        assertEquals("首次是本回合第一条", true, out.firstInTurn)
        assertEquals(1, e.seq)
        assertEquals(1_000L, e.atMonoMs)
        assertEquals(e.text, IntentLedger.current())
    }

    @Test
    fun `空句不收：空白返回 null，record 返回 Empty 且账本不动`() {
        assertNull(IntentLedger.normalize(""))
        assertNull(IntentLedger.normalize("   "))
        assertNull(IntentLedger.normalize("\n\t\n"))
        assertNull(IntentLedger.normalize("　　"))

        assertEquals(IntentLedger.Outcome.Empty, IntentLedger.record(1_000L, "   "))
        assertTrue("空话不能写进账本", IntentLedger.entries().isEmpty())
        assertNull(IntentLedger.current())
    }

    @Test
    fun `超长截到 120 字并留省略号`() {
        val raw = "退".repeat(500)
        val norm = IntentLedger.normalize(raw)!!
        assertEquals(IntentLedger.MAX_CHARS, norm.length)
        assertTrue("截断要留省略号", norm.endsWith("…"))
        assertEquals(IntentLedger.MAX_CHARS - 1, norm.trimEnd('…').length)
        // 边界：正好 120 字不截
        assertEquals(120, IntentLedger.normalize("a".repeat(120))!!.length)
        assertEquals(120, IntentLedger.normalize("a".repeat(120))!!.filter { it != '…' }.length)
    }

    @Test
    fun `第一次记下：seq 从 1 起、current 跟上、entries 有一条`() {
        val out = IntentLedger.record(2_000L, "我要退的是【订单 20261127001，￥89，未发货】")
        val e = (out as IntentLedger.Outcome.Echoed).entry
        assertEquals(1, e.seq)
        assertEquals(2_000L, e.atMonoMs)
        assertEquals(listOf(e), IntentLedger.entries())
        assertEquals("我要退的是【订单 20261127001，￥89，未发货】", IntentLedger.current())
    }

    @Test
    fun `同回合改口：覆盖那一条、账本仍一条、seq 不涨`() {
        val first = IntentLedger.record(1_000L, "我要退的是【订单 A】") as IntentLedger.Outcome.Echoed
        val again = IntentLedger.record(5_000L, "我要退的是【订单 B，已付款】") as IntentLedger.Outcome.Echoed
        assertEquals("改口不算新一条", false, again.firstInTurn)
        assertEquals("改口沿用原序号（返回的也是原条）", first.entry.seq, again.entry.seq)
        assertEquals("同一回合沿用原序号", first.entry.seq, again.entry.seq)
        assertEquals(1, IntentLedger.entries().size)
        assertEquals("我要退的是【订单 B，已付款】", IntentLedger.entries().single().text)
        assertEquals("改口时刻取最新一次", 5_000L, IntentLedger.entries().single().atMonoMs)
        assertEquals("我要退的是【订单 B，已付款】", IntentLedger.current())
    }

    @Test
    fun `reset 只清本回合指针：current 为 null，账本还在`() {
        IntentLedger.record(1_000L, "我要退的是【订单 20261127001】")
        IntentLedger.reset()
        assertNull("下一回合还没摊开", IntentLedger.current())
        assertEquals("账本不能被回合清场清掉", 1, IntentLedger.entries().size)
    }

    @Test
    fun `reset 后再记是新条目：账本两条、旧的留着、seq 递增`() {
        val a = (IntentLedger.record(1_000L, "第一件事") as IntentLedger.Outcome.Echoed).entry
        IntentLedger.reset()
        val b = IntentLedger.record(2_000L, "第二件事") as IntentLedger.Outcome.Echoed
        assertEquals("新回合的算第一条", true, b.firstInTurn)
        assertEquals("序号跨回合不重置", a.seq + 1, b.entry.seq)
        assertEquals(listOf("第一件事", "第二件事"), IntentLedger.entries().map { it.text })
        assertEquals("第二件事", IntentLedger.current())
    }

    @Test
    fun `同一回合重复记不虚增：记十次仍是一条`() {
        repeat(10) { i -> IntentLedger.record(1_000L + i, "第 $i 版") }
        assertEquals(1, IntentLedger.entries().size)
        assertEquals("第 9 版", IntentLedger.entries().single().text)
    }

    @Test
    fun `账本上限 30：超出丢最老的，最新一条还在`() {
        for (i in 1..31) {
            IntentLedger.record(i.toLong(), "意图 $i")
            if (i < 31) IntentLedger.reset()
        }
        val list = IntentLedger.entries()
        assertEquals(IntentLedger.MAX_ENTRIES, list.size)
        assertEquals("最老的被丢", "意图 2", list.first().text)
        assertEquals("最新一条还在", "意图 31", list.last().text)
        assertEquals("序号继续递增", 31, list.last().seq)
        assertEquals("最后一条是本回合当前", "意图 31", IntentLedger.current())
    }

    @Test
    fun `clear 整本清空：entries 空、current 空、seq 从 1 重来`() {
        IntentLedger.record(1_000L, "一句")
        IntentLedger.clear()
        assertTrue(IntentLedger.entries().isEmpty())
        assertNull(IntentLedger.current())
        val e = (IntentLedger.record(2_000L, "重来") as IntentLedger.Outcome.Echoed).entry
        assertEquals("清空后序号重新从 1 起", 1, e.seq)
    }
}
