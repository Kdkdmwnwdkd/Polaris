package com.beichen.polaris.core.undo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.3 未做项 ⑤：撤销凭证——写成功才开窗。
 *
 * 这组断言守的不是「气泡能不能显示」，是**「写失败」与「能撤销」这两句话不能同时出现**。
 * 旧写法在 `backupBeforeWrite(...)` 之后立刻把备份 id 送出去，`atomicWriteText` 在下一行——
 * 中间那一行抛异常，工具卡说「写入失败」，界面上的气泡却写着「12 秒内可撤」。
 *
 * 四条口径各对应一种「不报错、只是把人带错」的坏法：
 *
 * - 没 commit 就送 → 写失败也画气泡，用户以为那一下发生了；
 * - 重复 commit → 一次写入算两次，「本回合还改了 N 个文件」变成假的；
 * - abort 之后还能 commit → 第 1 条被绕过（异常分支里补一句 commit 很容易写出来）；
 * - 备份 id 为空就不送 → 写成功但没副本时，旧气泡挂在上一份文件上，按下去撤错对象。
 */
class WriteCommitTest {

    /** 收集回调收到的三样；「没送」用空列表表示。 */
    private class Sink {
        val calls = mutableListOf<Triple<String, String, String?>>()
        fun ticket(tool: String = "write_file", path: String = "notes/a.txt", backupId: String? = "b1") =
            WriteTicket(tool, path, backupId) { t, p, b -> calls += Triple(t, p, b) }
    }

    @Test
    fun `commit 原样送出工具名、路径与备份 id`() {
        val s = Sink()
        s.ticket().commit()
        assertEquals(1, s.calls.size)
        assertEquals(Triple("write_file", "notes/a.txt", "b1"), s.calls.single())
    }

    @Test
    fun `写失败 abort 之后，commit 一次都不送`() {
        val s = Sink()
        val t = s.ticket()
        t.abort()
        assertFalse("落定之后 commit 不许再送", t.commit())
        assertTrue("写失败不该出现任何气泡", s.calls.isEmpty())
    }

    @Test
    fun `重复 commit 只送一次`() {
        val s = Sink()
        val t = s.ticket()
        assertTrue("第一次送", t.commit())
        assertFalse("第二次不送", t.commit())
        assertEquals("一次写入只能算一次", 1, s.calls.size)
    }

    @Test
    fun `abort 幂等，且不会把已送出的撤销机会收回`() {
        val s = Sink()
        val t = s.ticket()
        t.commit()
        t.abort()
        t.abort()
        assertEquals("送出的事实不因后到的 abort 撤回", 1, s.calls.size)
    }

    @Test
    fun `备份为空也要送——写成功但没副本时必须顶掉旧气泡`() {
        val s = Sink()
        s.ticket(backupId = null).commit()
        assertEquals(1, s.calls.size)
        assertNull("原样透传 null，由 facade 决定不开窗", s.calls.single().third)
    }

    @Test
    fun `构造后未落定，commit 或 abort 之后落定`() {
        val s = Sink()
        val a = s.ticket()
        assertFalse("刚造出来还没落定", a.isSettled)
        a.commit()
        assertTrue(a.isSettled)

        val b = s.ticket()
        b.abort()
        assertTrue(b.isSettled)
    }

    @Test
    fun `回调抛异常也算落定——宁可少一个气泡，不许送两次，更不许把成功说成失败`() {
        var n = 0
        val t = WriteTicket("write_file", "a.txt", "b1") { _, _, _ ->
            n++
            error("界面层炸了")
        }
        assertTrue("界面出错不改写工具结果：这次写是成功的", t.commit())
        assertFalse("第二次不会再调回调", t.commit())
        assertEquals("回调只被调过一次", 1, n)
    }
}
