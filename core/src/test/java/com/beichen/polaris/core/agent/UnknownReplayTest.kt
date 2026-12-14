package com.beichen.polaris.core.agent

import com.beichen.polaris.core.FailureGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.7 第 3 条：结果不明的动作不许换通道重放。
 *
 * 这里钉纯判定与状态机：写超时记为未知、未知在案时写调用一律拦（换工具也一样）、
 * 只读放行且只有成功的只读才解除、回合入口清空。执行器里「真的拦在审批之前、
 * 真的在结果返回后记账」由 UnknownReplayVerification harness 钉。
 */
class UnknownReplayTest {

    @Test
    fun `写操作的超时类结果算结果不明`() {
        assertTrue(UnknownReplay.isUnknownResult("tool_timeout_unknown", true, readOnly = false))
        assertTrue("shell 池/提权超时的通用码也算", UnknownReplay.isUnknownResult("timeout", true, readOnly = false))
        assertTrue("MCP 写工具远端超时也算", UnknownReplay.isUnknownResult("mcp_timeout", true, readOnly = false))
    }

    @Test
    fun `只读工具的超时不算结果不明`() {
        assertFalse("只读超时没有副作用，重试无害", UnknownReplay.isUnknownResult("tool_timeout", true, readOnly = true))
        assertFalse(UnknownReplay.isUnknownResult("timeout", true, readOnly = true))
        assertFalse(UnknownReplay.isUnknownResult("tool_timeout_unknown", true, readOnly = true))
    }

    @Test
    fun `确定的失败与成功都不算结果不明`() {
        assertFalse("成功不是未知", UnknownReplay.isUnknownResult("shell_ok", false, readOnly = false))
        assertFalse("审批拒绝是确定没做", UnknownReplay.isUnknownResult("approval_denied", true, readOnly = false))
        assertFalse("工具自报失败是确定结果", UnknownReplay.isUnknownResult("shell_failed", true, readOnly = false))
        assertFalse("非超时码不算", UnknownReplay.isUnknownResult("io_error", true, readOnly = false))
    }

    @Test
    fun `只有成功的只读调用算核实`() {
        assertTrue(UnknownReplay.isVerified(readOnly = true, isError = false))
        assertFalse("只读失败说明没看到东西，不算核实", UnknownReplay.isVerified(readOnly = true, isError = true))
        assertFalse("写操作成功不是核实手段", UnknownReplay.isVerified(readOnly = false, isError = false))
    }

    @Test
    fun `没有待核实项时写调用照常放行`() {
        val g = UnknownReplayGuard()
        assertNull(g.check(readOnly = false))
        assertNull(g.pending())
    }

    @Test
    fun `写超时记下待核实，之后同一工具再调用被拦`() {
        val g = UnknownReplayGuard()
        g.onExecuted("ui_tap", "tool_timeout_unknown", isError = true, readOnly = false)
        assertNotNull("应记下未知项", g.pending())
        assertEquals("ui_tap", g.pending()?.tool)
        val blocked = g.check(readOnly = false)
        assertNotNull("待核实期间写调用必须拦", blocked)
        assertEquals(UnknownReplay.CODE_BLOCKED, blocked?.code)
        assertTrue("文案要点出是哪一步：${blocked?.message}", blocked?.message.orEmpty().contains("ui_tap"))
        assertTrue("文案要说是结果不明：${blocked?.message}", blocked?.message.orEmpty().contains("结果不明"))
        assertTrue("hint 要明确说不要重试：${blocked?.hint}", blocked?.hint.orEmpty().contains("不要重试"))
        assertTrue("hint 要指向只读核实：${blocked?.hint}", blocked?.hint.orEmpty().contains("核实"))
    }

    @Test
    fun `换一个工具或换一条通道同样被拦`() {
        val g = UnknownReplayGuard()
        g.onExecuted("shell_run", "timeout", isError = true, readOnly = false)
        // check 不看工具名与参数：ui_click / shell_background / http_request……全是写调用，一样拦
        assertEquals(
            UnknownReplay.CODE_BLOCKED,
            g.check(readOnly = false)?.code
        )
        assertEquals(
            "拦的内容仍是最初那一步",
            "shell_run",
            g.pending()?.tool
        )
    }

    @Test
    fun `只读调用放行且不改变待核实状态`() {
        val g = UnknownReplayGuard()
        g.onExecuted("ui_tap", "tool_timeout_unknown", isError = true, readOnly = false)
        assertNull("只读是核实手段，必须放行", g.check(readOnly = true))
        assertNotNull("还没核实，写仍拦", g.check(readOnly = false))
    }

    @Test
    fun `只读失败不算核实，写仍被拦`() {
        val g = UnknownReplayGuard()
        g.onExecuted("ui_tap", "tool_timeout_unknown", isError = true, readOnly = false)
        val cleared = g.onExecuted("ui_tree", "service_not_ready", isError = true, readOnly = true)
        assertFalse("失败的只读没有清掉未知", cleared)
        assertNotNull("未知还在", g.pending())
        assertNotNull("写仍拦", g.check(readOnly = false))
    }

    @Test
    fun `成功的只读调用解除拦截`() {
        val g = UnknownReplayGuard()
        g.onExecuted("ui_tap", "tool_timeout_unknown", isError = true, readOnly = false)
        val cleared = g.onExecuted("ui_tree", "ok", isError = false, readOnly = true)
        assertTrue("成功只读应清掉未知", cleared)
        assertNull(g.pending())
        assertNull("核实完成后写操作恢复", g.check(readOnly = false))
    }

    @Test
    fun `没有未知项时成功的只读不报告解除`() {
        val g = UnknownReplayGuard()
        assertFalse(g.onExecuted("ui_tree", "ok", isError = false, readOnly = true))
    }

    @Test
    fun `只读超时不产生待核实项`() {
        val g = UnknownReplayGuard()
        g.onExecuted("ui_tree", "tool_timeout", isError = true, readOnly = true)
        assertNull(g.pending())
        assertNull(g.check(readOnly = false))
    }

    @Test
    fun `clear 清空待核实项`() {
        val g = UnknownReplayGuard()
        g.onExecuted("ui_tap", "tool_timeout_unknown", isError = true, readOnly = false)
        g.clear()
        assertNull(g.pending())
        assertNull(g.check(readOnly = false))
    }

    @Test
    fun `回合入口清空未知状态，不跨回合继承`() {
        val fg = FailureGuard()
        fg.unknownReplay.onExecuted("ui_tap", "tool_timeout_unknown", isError = true, readOnly = false)
        assertNotNull("回合内保留", fg.unknownReplay.check(readOnly = false))
        fg.resetForTurn()
        assertNull("换回合清空", fg.unknownReplay.pending())
        assertNull("新回合写操作放行", fg.unknownReplay.check(readOnly = false))
    }

    @Test
    fun `清空全部状态时也清未知`() {
        val fg = FailureGuard()
        fg.unknownReplay.onExecuted("ui_tap", "timeout", isError = true, readOnly = false)
        fg.clear()
        assertNull(fg.unknownReplay.pending())
    }
}
