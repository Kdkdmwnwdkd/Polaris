package com.beichen.polaris.core.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * §11.19.5 时间资源第三格：动作时间窗（ActionWindow）的纯口径。
 *
 * 每条都对着一种「不报错、只是把事做反」：
 *  - 秒数不夹紧 → 负秒的窗已经过了，9999 秒等于永远等不到；
 *  - 能放宽 → 模型解不了题就把「10 秒后才行」改回「随便什么时候都行」；
 *  - 过期能续命 → 过期的窗再设一次就复活，窗外永远拦不住；
 *  - 窗边界把端点算到窗外 → 说好的那一秒反而做不了；
 *  - 只读也被拦 → 窗没到时连读屏、问用户都做不到；
 *  - resume_later 也被拦 → 「太早先等」这条唯一退路被自己堵死；
 *  - 剩余时间向下取整 → 还差 1 毫秒说「0 秒」，看着像已经过了；
 *  - reset 不清 → 下一轮第一个写动作就被上一轮旧窗拦住。
 */
class ActionWindowTest {

    @Before
    fun setUp() = ActionWindow.reset()

    @After
    fun tearDown() = ActionWindow.reset()

    @Test
    fun `设窗：秒数夹到 0–1800，先夹紧再判`() {
        assertEquals(0, ActionWindow.clampEarliest(-5))
        assertEquals(0, ActionWindow.clampEarliest(0))
        assertEquals(1800, ActionWindow.clampEarliest(9999))
        assertEquals(1, ActionWindow.clampLatest(0))
        assertEquals(1, ActionWindow.clampLatest(-9))
        assertEquals(1800, ActionWindow.clampLatest(9999))
        // 省略的一端取默认：最早 0（现在）、最晚 1800
        assertEquals(
            ActionWindow.Outcome.Set(0, 1800, 1_000L, 1_801_000L),
            ActionWindow.set(1_000L, null, null)
        )
        // 全套越界输入按夹紧后的秒数落，不是无限也不是立刻过期
        ActionWindow.reset()
        assertEquals(
            ActionWindow.Outcome.Set(0, 1800, 2_000L, 1_802_000L),
            ActionWindow.set(2_000L, -100, 9999)
        )
    }

    @Test
    fun `第一次设窗记下两端绝对时刻`() {
        val out = ActionWindow.set(5_000L, 10, 60)
        assertEquals(ActionWindow.Outcome.Set(10, 60, 15_000L, 65_000L), out)
        assertEquals(ActionWindow.Phase.Before(10_000L), ActionWindow.check(5_000L))
        assertEquals(ActionWindow.Phase.Within, ActionWindow.check(15_000L))
        assertEquals(ActionWindow.Phase.After(5_000L), ActionWindow.check(70_000L))
    }

    @Test
    fun `只缩不宽：放宽被拒且原窗不动`() {
        ActionWindow.set(0L, 10, 60) // 10_000 .. 60_000
        // 想放宽到 0..120：拒，原窗不动
        assertEquals(
            ActionWindow.Outcome.Wider(10, 60, 10_000L, 60_000L),
            ActionWindow.set(0L, 0, 120)
        )
        assertEquals(ActionWindow.Phase.Before(10_000L), ActionWindow.check(0L))
        // 收紧到 10..30（落在原窗 10..60 内）：接受
        assertEquals(
            ActionWindow.Outcome.Narrowed(10, 60, 10, 30, 10_000L, 30_000L),
            ActionWindow.set(0L, 10, 30)
        )
        // 收紧真的生效：31 秒已经出窗（没有落盘的话这里会算窗内）
        assertEquals(ActionWindow.Phase.After(1_000L), ActionWindow.check(31_000L))
        // 再收紧到 15..20（落在当前 10..30 内）：接受
        assertEquals(
            ActionWindow.Outcome.Narrowed(10, 30, 15, 20, 15_000L, 20_000L),
            ActionWindow.set(0L, 15, 20)
        )
        // 15..25 越了当前 15..20 的右端：拒
        assertEquals(
            ActionWindow.Outcome.Wider(15, 20, 15_000L, 20_000L),
            ActionWindow.set(0L, 15, 25)
        )
    }

    @Test
    fun `收紧到旧窗内算收紧，过期的窗不能续命`() {
        ActionWindow.set(0L, 10, 60) // 10_000 .. 60_000
        // t=20_000 时设 0..20 秒：20_000..40_000 ⊂ 10_000..60_000 → 收紧
        assertEquals(
            ActionWindow.Outcome.Narrowed(10, 60, 0, 20, 20_000L, 40_000L),
            ActionWindow.set(20_000L, 0, 20)
        )
        // 窗过期后再设：40_001 起算的 0..60 秒是 40_001..100_001，越出 40_000 → 拒（不能续命）
        assertEquals(ActionWindow.Phase.After(1L), ActionWindow.check(40_001L))
        assertEquals(
            ActionWindow.Outcome.Wider(0, 20, 20_000L, 40_000L),
            ActionWindow.set(40_001L, 0, 60)
        )
        assertEquals("被拒后窗仍是过期的原窗", ActionWindow.Phase.After(1L), ActionWindow.check(40_001L))
    }

    @Test
    fun `无效窗：最早不早于最晚被拒`() {
        assertEquals(ActionWindow.Outcome.Invalid(10, 10), ActionWindow.set(0L, 10, 10))
        assertEquals(ActionWindow.Outcome.Invalid(30, 10), ActionWindow.set(0L, 30, 10))
        assertEquals("有效窗不该被判无效", ActionWindow.Outcome.Set(0, 1, 0L, 1_000L), ActionWindow.set(0L, 0, 1))
    }

    @Test
    fun `check：窗前的等待、窗内（含边界）、窗后的已过`() {
        assertNull("没设窗时没有阶段", ActionWindow.check(0L))
        ActionWindow.set(0L, 10, 60) // 10_000 .. 60_000
        assertEquals(ActionWindow.Phase.Before(10_000L), ActionWindow.check(0L))
        assertEquals(ActionWindow.Phase.Before(1L), ActionWindow.check(9_999L))
        assertEquals("最早那一刻算窗内", ActionWindow.Phase.Within, ActionWindow.check(10_000L))
        assertEquals(ActionWindow.Phase.Within, ActionWindow.check(30_000L))
        assertEquals("最晚那一刻仍算窗内", ActionWindow.Phase.Within, ActionWindow.check(60_000L))
        assertEquals(ActionWindow.Phase.After(1L), ActionWindow.check(60_001L))
    }

    @Test
    fun `只拦写动作：只读与 resume_later 放行`() {
        assertNull("没设窗不拦", ActionWindow.intercept(0L, "ui_tap", readOnly = false))
        ActionWindow.set(0L, 10, 60)
        assertNotNull("窗前的写动作要拦", ActionWindow.intercept(0L, "ui_tap", readOnly = false))
        assertNull("只读工具放行（读屏 / 查状态要做准备）", ActionWindow.intercept(0L, "ui_screenshot", readOnly = true))
        assertNull("resume_later 放行（太早先等这条退路）", ActionWindow.intercept(0L, "resume_later", readOnly = false))
        assertNull("时间类只读放行", ActionWindow.intercept(0L, "set_deadline", readOnly = true))
        assertNull("窗内的写动作放行", ActionWindow.intercept(10_000L, "ui_tap", readOnly = false))
        assertNotNull("窗后的写动作也要拦", ActionWindow.intercept(60_001L, "ui_tap", readOnly = false))
        assertNull("窗后的只读仍放行（核实手段）", ActionWindow.intercept(60_001L, "ui_screenshot", readOnly = true))
    }

    @Test
    fun `窗外拦截回执写清还差多久、已过多久，窗内放行`() {
        ActionWindow.set(0L, 5, 30) // 5_000 .. 30_000
        val early = ActionWindow.intercept(2_000L, "ui_tap", readOnly = false)!!
        assertEquals("action_window_too_early", early.code)
        assertTrue("要写清还差 3 秒：${early.message}", "还差 3 秒" in early.message)
        assertTrue("要写清最早是第 5 秒：${early.message}", "5 秒" in early.message)
        assertTrue("要留等待这条退路：${early.hint}", "resume_later" in early.hint)
        assertTrue("要说明这一步没有执行：${early.message}", "没有执行" in early.message)
        val late = ActionWindow.intercept(40_000L, "ui_tap", readOnly = false)!!
        assertEquals("action_window_expired", late.code)
        assertTrue("要写清已过 10 秒：${late.message}", "已过 10 秒" in late.message)
        assertTrue("要写清最晚是第 30 秒：${late.message}", "30 秒" in late.message)
        assertTrue("要说明不会补做：${late.hint}", "不会补做" in late.hint)
        assertNull("窗内放行", ActionWindow.intercept(5_000L, "ui_tap", readOnly = false))
        assertNull("最晚那一刻仍放行", ActionWindow.intercept(30_000L, "ui_tap", readOnly = false))
    }

    @Test
    fun `描述时长向上取整到秒`() {
        assertEquals("0 秒", ActionWindow.describeDuration(0L))
        assertEquals("负也按 0 秒", "0 秒", ActionWindow.describeDuration(-500L))
        assertEquals("1 毫秒也说 1 秒", "1 秒", ActionWindow.describeDuration(1L))
        assertEquals("不足 1 秒向上取整", "1 秒", ActionWindow.describeDuration(999L))
        assertEquals("1 秒", ActionWindow.describeDuration(1_000L))
        assertEquals("整分钟说分钟", "1 分钟", ActionWindow.describeDuration(60_000L))
        assertEquals("分秒混说", "2 分 5 秒", ActionWindow.describeDuration(125_000L))
        assertEquals("59.001 秒进位成 1 分钟", "1 分钟", ActionWindow.describeDuration(59_001L))
    }

    @Test
    fun `reset 清场：下一回合可重设更宽的窗`() {
        ActionWindow.set(0L, 10, 60)
        ActionWindow.reset()
        assertNull("reset 后没有窗", ActionWindow.check(0L))
        assertNull("reset 后不拦写动作", ActionWindow.intercept(0L, "ui_tap", readOnly = false))
        assertEquals(
            "下一回合可重新设更宽的窗",
            ActionWindow.Outcome.Set(0, 1800, 0L, 1_800_000L),
            ActionWindow.set(0L, 0, 1800)
        )
    }
}
