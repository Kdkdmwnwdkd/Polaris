package com.beichen.polaris.ui

import com.beichen.polaris.core.undo.UndoTake
import com.beichen.polaris.core.undo.UndoWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话页撤销气泡的接线层（§11.21.3 未做项 ①）。
 *
 * 判定与措辞在 `core/undo/WriteUndo`（那边有自己的测试）；这里守的是**接得对不对**：
 * 窗口有没有真开、顶窗有没有真顶、失败会不会被吞掉、换回合会不会清干净。
 * 时间由 lambda 注入，不需要等时钟。
 */
class ChatUndoFacadeTest {

    private var now = 1_000_000L
    private val restored = ArrayList<String>()

    private fun facade(ok: Boolean = true) = ChatUndoFacade(
        restore = { id -> restored += id; ok },
        now = { now }
    )

    @Test
    fun `写完文件开窗`() {
        val f = facade()
        f.record("write_file", "notes/a.txt", "b1")
        val o = f.offer.value
        assertNotNull("有副本就该给气泡", o)
        assertEquals("写入 notes/a.txt", o!!.label)
        assertEquals(15_000L, o.remainingMs(now))
    }

    @Test
    fun `没留到副本不开窗`() {
        val f = facade()
        f.record("write_file", "notes/a.txt", null)
        assertNull("给了也撤不回来", f.offer.value)
    }

    @Test
    fun `不认识的工具不打断已有窗口`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        f.record("ui_tap", "", null)
        assertNotNull(
            "点一下屏幕不该把刚出现的撤销气泡杀掉——那会让用户以为撤销期过了",
            f.offer.value
        )
    }

    @Test
    fun `连写两次，气泡换成第二次的`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        now += 1_000
        f.record("edit_file", "b.txt", "b2")
        assertEquals("改动 b.txt", f.offer.value!!.label)
        assertEquals("撤的必须是刚做的那件事", "b2", f.offer.value!!.backupId)
    }

    @Test
    fun `认识的写工具但没副本，旧窗口要顶掉`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        f.record("write_file", "c.txt", null)
        assertNull(
            "旧气泡还挂在上一份文件上，留着就会撤错对象",
            f.offer.value
        )
    }

    @Test
    fun `超时之后不能撤，且说明按写入处理`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        now += UndoWindow.DEFAULT_SPAN_MS
        f.peek()
        assertNull("到点气泡就该消失", f.offer.value)
        val r = f.take()
        assertTrue("超时是 TooLate", r is UndoTake.TooLate)
        assertTrue("要说清按写入处理", f.notice.value!!.contains("按写入处理"))
        assertTrue("一次回滚都不该发生", restored.isEmpty())
    }

    @Test
    fun `撤回来要说撤了什么`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        val r = f.take()
        assertTrue(r is UndoTake.Undone)
        assertEquals(listOf("b1"), restored)
        assertNull("撤完气泡消失", f.offer.value)
        assertEquals("已撤销：写入 a.txt", f.notice.value)
    }

    @Test
    fun `撤不回来要说现在是什么状态`() {
        val f = facade(ok = false)
        f.record("write_file", "a.txt", "b1")
        val r = f.take()
        assertTrue(r is UndoTake.Failed)
        assertTrue("必须点名文件", f.notice.value!!.contains("写入 a.txt"))
        assertTrue("必须说清新状态", f.notice.value!!.contains("仍是改过之后的样子"))
    }

    @Test
    fun `回滚抛异常也落到失败，不崩`() {
        val f = ChatUndoFacade(restore = { throw IllegalStateException("磁盘满了") }, now = { now })
        f.record("write_file", "a.txt", "b1")
        val r = f.take()
        assertTrue("异常逃出去就是一次崩溃，而用户只看到气泡消失", r is UndoTake.Failed)
    }

    @Test
    fun `点不用之后不能再撤`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        f.dismiss()
        assertNull(f.offer.value)
        assertTrue("关掉等同接受", f.take() is UndoTake.TooLate)
        assertTrue(restored.isEmpty())
    }

    @Test
    fun `多文件时补一句只撤这一份`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        assertNull("只有一份时不啰嗦", f.extra.value)
        f.record("write_file", "b.txt", "b2")
        val extra = f.extra.value
        assertNotNull(extra)
        assertTrue("要报还剩几个", extra!!.contains("1 个文件"))
        assertTrue("要说清只撤这一份", extra.contains("只撤这一份"))
    }

    @Test
    fun `新回合清掉上一回合的气泡与计数`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        f.record("write_file", "b.txt", "b2")
        f.beginTurn()
        assertNull("上一回合的气泡不能活着", f.offer.value)
        assertNull(f.extra.value)
        // 计数也归零：否则新回合第一次写就会说「还改了 1 个文件」，而那是上一回合的
        f.record("write_file", "c.txt", "b3")
        assertNull("新回合只有一份，不该有补充说明", f.extra.value)
    }

    @Test
    fun `结果提示弹过就清`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        f.take()
        assertNotNull(f.notice.value)
        f.clearNotice()
        assertNull("不清会重复弹", f.notice.value)
    }

    @Test
    fun `倒计时不会显示负数`() {
        val f = facade()
        f.record("write_file", "a.txt", "b1")
        now += 99_000
        assertFalse(
            "界面不能出现「-84 秒」",
            (f.offer.value?.remainingMs(now) ?: 0L) < 0L
        )
    }
}
