package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/**
 * 判据库（[DoneLibrary]，总表 §11.21.8 ① 的「可携带」）。
 *
 * 这一组守的是两件容易被写歪的事：
 *  1. **归属**——任务类判得对不对（判宽了会串类，判窄了就永远不响）；
 *  2. **边界**——库里的话只能当提示，不能变成判据（测试与 harness 各钉一遍）。
 *
 * 另外几条看起来琐碎、实际最容易漏：时钟回拨、未来时间、损坏文件里的 `lastAt = 0`。
 * 它们都不报错，只让提示里出现一句荒唐话。
 */
class DoneLibraryTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private fun note(task: String, vararg lines: String, hits: Int = 1, at: Long = now) =
        DoneNote(task = task, lines = lines.toList(), hits = hits, lastAt = at)

    /** 把时间戳按 UTC 格式化成提示里那天的样子（`MM-dd`）。 */
    private fun dayOf(at: Long): String =
        java.time.Instant.ofEpochMilli(at).atZone(ZoneOffset.UTC)
            .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd"))

    // —— 归属 ——

    @Test
    fun `退款与付款各自判得出`() {
        assertEquals(listOf("refund"), DoneLibrary.tasks("帮我把这单退掉，退款到原卡"))
        assertEquals(listOf("pay"), DoneLibrary.tasks("下单并付款"))
    }

    @Test
    fun `命中多个词时取最长的那个`() {
        // 「退差价」比「退款」更具体；两者同属 refund，只算一次。
        assertEquals(listOf("refund"), DoneLibrary.tasks("申请退差价"))
    }

    @Test
    fun `口语说法也认`() {
        // 「把这单退掉」是用户嘴里最常见的那句，少了它就只认书面语。
        assertEquals(listOf("refund"), DoneLibrary.tasks("把这单退掉"))
    }

    @Test
    fun `同一类命中多个词只算一次`() {
        assertEquals("删除和清空都是 delete，不能出现两条", listOf("delete"), DoneLibrary.tasks("删除并清空缓存"))
    }

    @Test
    fun `不命中就不猜`() {
        assertEquals(emptyList<String>(), DoneLibrary.tasks("帮我看看今天天气"))
        assertEquals(emptyList<String>(), DoneLibrary.tasks(""))
    }

    @Test
    fun `一句话里两件事最多留两类`() {
        val got = DoneLibrary.tasks("先退款，再重新下单付款")
        assertEquals("最多两类，多了就是猜", 2, got.size)
        assertTrue(got.containsAll(listOf("refund", "pay")))
    }

    @Test
    fun `不认识的任务 id 一律丢掉`() {
        assertFalse(DoneLibrary.isTask("hack"))
        val merged = DoneLibrary.merge(emptyList(), listOf(note("hack", "出现：x")), now)
        assertEquals("脏 id 不能进库", 0, merged.size)
    }

    // —— 记 ——

    @Test
    fun `第一次记：次数一、时间就是现在`() {
        val got = DoneLibrary.remember(emptyList(), listOf("refund"), listOf("出现：退款成功"), now)
        assertEquals(1, got.size)
        assertEquals(1, got[0].hits)
        assertEquals(now, got[0].lastAt)
        assertEquals(listOf("出现：退款成功"), got[0].lines)
    }

    @Test
    fun `再记一次：判据换成新的，次数加一`() {
        val first = DoneLibrary.remember(emptyList(), listOf("refund"), listOf("出现：退款成功"), now)
        val second = DoneLibrary.remember(first, listOf("refund"), listOf("出现：退款已到账"), now + 1000)
        assertEquals(1, second.size)
        assertEquals(2, second[0].hits)
        assertEquals("App 改版后旧句子就不准了，要换", listOf("出现：退款已到账"), second[0].lines)
    }

    @Test
    fun `时钟回拨不把记录改旧`() {
        val first = DoneLibrary.remember(emptyList(), listOf("refund"), listOf("出现：退款成功"), now)
        val second = DoneLibrary.remember(first, listOf("refund"), listOf("出现：退款成功"), now - day)
        assertEquals("回拨不能把 lastAt 变小", now, second[0].lastAt)
    }

    @Test
    fun `没有任务类就不入库`() {
        assertEquals(0, DoneLibrary.remember(emptyList(), emptyList(), listOf("出现：x"), now).size)
    }

    @Test
    fun `判据为空不入库`() {
        assertEquals(0, DoneLibrary.remember(emptyList(), listOf("refund"), listOf("  "), now).size)
    }

    @Test
    fun `入库前抹掉订单号`() {
        val got = DoneLibrary.remember(
            emptyList(), listOf("refund"), listOf("出现：订单 20261127001 已退款"), now
        )
        assertEquals("库要跟着备份走，不能把单号一起搬", listOf("出现：订单 # 已退款"), got[0].lines)
    }

    @Test
    fun `整串金额抹成一个井号`() {
        assertEquals(listOf("#"), DoneLibrary.portable(listOf("￥89.00")))
    }

    @Test
    fun `条数与单条长度都有上限`() {
        val many = (1..9).map { "出现：第 $it 步完成" }
        val got = DoneLibrary.portable(many)
        assertEquals(DoneLibrary.MAX_LINES, got.size)

        val long = "出现：" + "很".repeat(200)
        val one = DoneLibrary.portable(listOf(long))
        assertEquals(DoneLibrary.MAX_LINE, one[0].length)
        assertTrue(one[0].endsWith("…"))
    }

    @Test
    fun `重复的判据只留一条`() {
        assertEquals(1, DoneLibrary.portable(listOf("出现：退款成功", "出现：退款成功")).size)
    }

    // —— 查 ——

    @Test
    fun `查的是命中的那一类，不跨类`() {
        val notes = listOf(note("pay", "出现：支付成功"), note("refund", "出现：退款成功"))
        assertEquals("出现：退款成功", DoneLibrary.find(notes, listOf("refund"))?.lines?.get(0))
        assertNull("没有卸载的记录，不能拿别人的顶上", DoneLibrary.find(notes, listOf("uninstall")))
    }

    @Test
    fun `同类多条时取最近的那条`() {
        val notes = listOf(
            note("refund", "出现：旧句子", at = now - 10 * day),
            note("refund", "出现：新句子", at = now - day)
        )
        assertEquals("出现：新句子", DoneLibrary.find(notes, listOf("refund"))?.lines?.get(0))
    }

    // —— 提示 ——

    @Test
    fun `提示里必须说清不是本次判据`() {
        val text = DoneLibrary.hint(note("refund", "出现：退款成功"), now, ZoneOffset.UTC)!!
        assertTrue("没有这句，用户会以为系统已经拿它核过了", text.contains("不是本次判据"))
        assertTrue("要说清是哪一类事", text.contains("退款"))
        assertTrue("要带日期：App 改版后旧句子会失真", text.contains(dayOf(now)))
    }

    @Test
    fun `太久以前的记录不再提示`() {
        val old = note("refund", "出现：退款成功", at = now - (DoneLibrary.KEEP_DAYS + 1) * day)
        assertNull("半年前的提示语可能已经改了", DoneLibrary.hint(old, now, ZoneOffset.UTC))
    }

    @Test
    fun `未来时间不显示成明天`() {
        val future = note("refund", "出现：退款成功", at = now + 3 * day)
        val text = DoneLibrary.hint(future, now, ZoneOffset.UTC)
        assertTrue("夹到现在，日期必须是今天", text != null && text.contains(dayOf(now)))
    }

    @Test
    fun `损坏的记录不提示`() {
        assertNull(DoneLibrary.hint(note("refund", "出现：x", at = 0), now, ZoneOffset.UTC))
        assertNull(DoneLibrary.hint(note("refund"), now, ZoneOffset.UTC))
        assertNull(DoneLibrary.hint(null, now, ZoneOffset.UTC))
    }

    @Test
    fun `提示最多显示三条，其余说还有几条`() {
        val many = note("refund", "出现：a", "出现：b", "出现：c", "出现：d", "出现：e")
        val text = DoneLibrary.hint(many, now, ZoneOffset.UTC)!!
        assertTrue(text.contains("还有 2 条"))
    }

    // —— 合并（备份恢复） ——

    @Test
    fun `合并：次数相加，判据跟时间新的一边`() {
        val local = listOf(note("refund", "出现：本机句子", hits = 2, at = now - day))
        val incoming = listOf(note("refund", "出现：对方句子", hits = 1, at = now))
        val got = DoneLibrary.merge(local, incoming, now)
        assertEquals(1, got.size)
        assertEquals("两台各自攒的经验要相加", 3, got[0].hits)
        assertEquals("判据跟更新的那一边", listOf("出现：对方句子"), got[0].lines)
    }

    @Test
    fun `合并时对方的未来时间夹到现在`() {
        val incoming = listOf(note("refund", "出现：x", at = now + 5 * day))
        val got = DoneLibrary.merge(emptyList(), incoming, now)
        assertEquals("对方时钟快，不能让记录跑到未来", now, got[0].lastAt)
    }

    @Test
    fun `合并后每一类只留一条`() {
        val local = listOf(note("refund", "出现：本机", hits = 1, at = now - day))
        val incoming = listOf(
            note("refund", "出现：对方", hits = 1, at = now),
            note("pay", "出现：支付成功")
        )
        val got = DoneLibrary.merge(local, incoming, now)
        assertEquals("refund 合并成一条，pay 新增一条", 2, got.size)
        assertEquals(listOf("refund", "pay"), got.map { it.task })
    }

    @Test
    fun `上限装得下全部任务类`() {
        // 任务类写死在表里，条数上限只是防御将来扩表；装不下就会「加了新类，老的被挤掉」。
        assertTrue(DoneLibrary.MAX_NOTES >= 8)
    }
}
