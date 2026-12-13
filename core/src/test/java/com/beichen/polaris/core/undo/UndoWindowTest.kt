package com.beichen.polaris.core.undo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 撤销窗口（总表 §11.21.3 后半）。
 *
 * 这组断言守的不是「气泡能不能显示」，是**「撤销」这两个字会不会变成一句空话**：
 *
 * - 超时之后还能撤 → 责任不清，用户以为自己已经认可了；
 * - 撤失败却说成功 → 文件没变，用户以为变了；
 * - 新动作之后还能撤旧动作 → 撤错了对象，而且没有任何提示。
 *
 * 时间由测试传入，所以这三条都不需要真机、不需要等时钟。
 */
class UndoWindowTest {

    private val t0 = 1_000_000L

    @Test
    fun `开窗给出 15 秒`() {
        val w = UndoWindow()
        val o = w.offer("b1", "保存 a.txt", t0)
        assertNotNull(o)
        assertEquals(UndoWindow.DEFAULT_SPAN_MS, o!!.expiresAtMs - o.openedAtMs)
        assertEquals(15_000L, o.remainingMs(t0))
        assertTrue(o.open)
    }

    @Test
    fun `差一毫秒还能撤，正好到点就不能了`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)

        assertNotNull("14.999 秒时窗口应仍活着", w.peek(t0 + 14_999L))
        assertNull("正好 15.000 秒应已过期", w.peek(t0 + 15_000L))
    }

    @Test
    fun `超时之后按撤销，不会偷偷执行回滚`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)
        var calls = 0

        val r = w.take(t0 + 15_001L) { calls++; true }

        assertEquals(UndoTake.TooLate, r)
        assertEquals("过期后不许再碰文件", 0, calls)
    }

    @Test
    fun `没留到副本就不开窗`() {
        val w = UndoWindow()
        assertNull(w.offer(null, "保存 a.txt", t0))
        assertNull("空白 id 也不能开窗", w.offer("   ", "保存 a.txt", t0))
        assertNull(w.peek(t0))
    }

    @Test
    fun `不知道撤什么就不开窗`() {
        val w = UndoWindow()
        // 一个没有标题的「撤销」按钮，用户点了也不知道会撤掉什么——宁可不开。
        assertNull(w.offer("b1", "  ", t0))
        assertNull(w.peek(t0))
    }

    @Test
    fun `新动作顶掉旧窗口，按下撤销执行的是新动作`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)
        w.offer("b2", "保存 b.txt", t0 + 1_000L)

        var used: String? = null
        val r = w.take(t0 + 2_000L) { used = it; true }

        assertEquals("b2", used)
        assertTrue(r is UndoTake.Undone)
        assertEquals("保存 b.txt", (r as UndoTake.Undone).label)
    }

    @Test
    fun `没开成新窗时，旧气泡也必须被顶掉`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)
        // 第二次动作没留到副本：不开窗，但旧气泡不能继续挂在上一件事上。
        assertNull(w.offer(null, "保存 b.txt", t0 + 1_000L))
        assertNull(w.peek(t0 + 1_000L))
    }

    @Test
    fun `撤销成功之后窗口关闭，再按是 TooLate`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)

        assertTrue(w.take(t0 + 1_000L) { true } is UndoTake.Undone)
        assertNull(w.peek(t0 + 1_000L))
        assertEquals(UndoTake.TooLate, w.take(t0 + 1_000L) { true })
        assertFalse("成功不算需要事前问", w.needsAsk)
    }

    @Test
    fun `撤销失败不许说撤销了，并要求下次事先问`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)

        val r = w.take(t0 + 1_000L) { false }

        assertTrue(r is UndoTake.Failed)
        val reason = (r as UndoTake.Failed).reason
        assertTrue("文案必须说清没撤回来：$reason", "没撤回来" in reason)
        assertFalse("不许出现「已撤销」", "已撤销" in reason)
        assertTrue("失败后下一次同类动作要先问", w.needsAsk)
    }

    @Test
    fun `回滚抛异常也算失败，不许逃成崩溃`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)

        val r = w.take(t0 + 1_000L) { error("磁盘炸了") }

        assertTrue(r is UndoTake.Failed)
        assertTrue(w.needsAsk)
    }

    @Test
    fun `用户确认过之后，不再一直弹事前问`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)
        w.take(t0 + 1_000L) { false }
        assertTrue(w.needsAsk)

        w.acknowledge()
        assertFalse(w.needsAsk)
    }

    @Test
    fun `主动关掉气泡等同接受`() {
        val w = UndoWindow()
        w.offer("b1", "保存 a.txt", t0)
        w.dismiss()

        assertNull(w.peek(t0 + 1_000L))
        assertEquals(UndoTake.TooLate, w.take(t0 + 1_000L) { true })
    }

    @Test
    fun `没有窗口时按撤销是 Nothing，不是 TooLate`() {
        val w = UndoWindow()
        // 两者界面处理不同：Nothing = 什么都不用说；TooLate = 该告诉用户「已经算保存了」。
        assertEquals(UndoTake.Nothing, w.take(t0) { true })
    }

    @Test
    fun `恢复出来的窗口用原来的截止时刻，不重开十五秒`() {
        // 跨会话撤销的命门：重启等于续命的话，几天前那一版会在某次启动后重新变成按钮。
        val w = UndoWindow()
        val old = UndoOffer("b1", "写入 a.txt", openedAtMs = t0, expiresAtMs = t0 + 15_000L)
        val back = w.restore(old)
        assertNotNull(back)
        assertEquals(t0 + 15_000L, back!!.expiresAtMs)
        assertEquals(5_000L, back.remainingMs(t0 + 10_000L))
        assertNull("过了原截止时刻就该消失", w.peek(t0 + 15_000L))
    }

    @Test
    fun `恢复一条截止不晚于开始的坏记录会被拒绝`() {
        val w = UndoWindow()
        assertNull(w.restore(UndoOffer("b1", "写入 a.txt", t0, t0)))
        assertNull(w.restore(UndoOffer("", "写入 a.txt", t0, t0 + 1)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `窗口时长必须为正`() {
        UndoWindow(0)
    }
}
