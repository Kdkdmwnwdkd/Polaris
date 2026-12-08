package com.beichen.polaris.core.agent

import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 停止语：用户点「停止」之后，唯一一句告诉他「要不要去核对」的话。
 *
 * 这类文案错了不报错、不崩溃，只在真机上让人**默默少看一眼**——所以判据钉的不是
 * 「措辞好不好」，而是四条会直接导致误判的口径：
 *  1. 拿不到工具定义时按「写」算（与 `onInterrupt` 的默认值方向相反）；
 *  2. 写失败不能说成「已生效」；
 *  3. 被中断的写操作既不算成功也不算失败，必须单独报「不确定」；
 *  4. 只读被中断时不提（提了只会制造焦虑）。
 */
class StopSummaryTest {

    private fun step(name: String, readOnly: Boolean, ok: Boolean = true) =
        StopSummary.Step(name, readOnly, ok)

    // —— 前缀：8 处 harness 与 UI 都按这句识别「本轮是被停的」 ——

    @Test
    fun `前缀固定不改`() {
        val line = StopSummary.line(emptyList())
        assertTrue(line.startsWith("⏹ 已根据请求停止。"))
        assertEquals("⏹ 已根据请求停止。", StopSummary.PREFIX)
    }

    // —— 没动手 ——

    @Test
    fun `一步没跑就说啥也没改`() {
        val line = StopSummary.line(emptyList())
        assertTrue(line, line.contains("什么都没改"))
    }

    @Test
    fun `只读过说没有改动`() {
        val line = StopSummary.line(
            listOf(step("ui_tree", true), step("ui_screenshot", true), step("read_file", true))
        )
        assertTrue(line, line.contains("3 步查看"))
        assertTrue(line, line.contains("没有改动"))
    }

    // —— 有写：成功 / 失败必须分开说 ——

    @Test
    fun `写成功说已生效并列名字`() {
        val line = StopSummary.line(listOf(step("ui_tap", false), step("ui_tree", true)))
        assertTrue(line, line.contains("1 步改动已生效"))
        assertTrue(line, line.contains("ui_tap"))
        assertTrue(line, line.contains("要撤回的话"))
    }

    @Test
    fun `写失败不许说已生效`() {
        val line = StopSummary.line(listOf(step("write_file", false, ok = false)))
        assertFalse(line, line.contains("已生效"))
        assertTrue(line, line.contains("没成功"))
        assertTrue(line, line.contains("write_file"))
        // 没有成功的写，就不该出现「撤回」的指引——那是无中生有。
        assertFalse(line, line.contains("要撤回的话"))
    }

    @Test
    fun `成功与失败同时存在时分两句`() {
        val line = StopSummary.line(
            listOf(
                step("ui_tap", false, ok = true),
                step("write_file", false, ok = false),
                step("ui_tree", true),
            )
        )
        assertTrue(line, line.contains("1 步改动已生效（ui_tap）"))
        assertTrue(line, line.contains("1 步写操作没成功（write_file）"))
        assertTrue(line, line.contains("1 步查看"))
    }

    // —— 被中断的写：最重要的一句 ——

    @Test
    fun `被中断的写单独报不确定`() {
        val line = StopSummary.line(listOf(step("ui_tree", true)), listOf("ui_tap"))
        assertTrue(line, line.contains("不确定"))
        assertTrue(line, line.contains("ui_tap"))
        // 前一句说了「没有改动」，后一句又说有个写可能生效——不能互相矛盾。
        // 所以有 haltedWrite 时，第一段不许说「没有改动任何东西」。
        assertFalse(line, line.contains("没有改动任何东西"))
    }

    @Test
    fun `只有被中断的写时不许说啥也没改`() {
        val line = StopSummary.line(emptyList(), listOf("pay_confirm"))
        // 两种「没事」措辞都不许出现：否则用户会把「有个写可能生效」读成「什么都没动」。
        assertFalse(line, line.contains("什么都没改"))
        assertFalse(line, line.contains("没有改动"))
        assertTrue(line, line.contains("不确定"))
    }

    @Test
    fun `只读被中断不提`() {
        // 只读工具被 kill 确定没发生什么，提一句只会让用户去翻一个不存在的坑。
        val line = StopSummary.line(listOf(step("ui_tap", false)), emptyList())
        assertFalse(line, line.contains("不确定"))
        assertFalse(line, line.contains("⚠️"))
    }

    // —— 未知工具：方向必须保守 ——

    @Test
    fun `拿不到工具定义时按写处理`() {
        val s = StopSummary.stepOf("some_mcp_tool", readOnly = null, ok = true)
        assertFalse("未知工具必须按有副作用算", s.readOnly)
        val line = StopSummary.line(listOf(s))
        assertTrue(line, line.contains("已生效"))
        assertFalse(line, line.contains("没有改动"))
    }

    @Test
    fun `显式只读不被覆盖`() {
        assertTrue(StopSummary.stepOf("ui_tree", readOnly = true, ok = true).readOnly)
        assertFalse(StopSummary.stepOf("ui_tap", readOnly = false, ok = true).readOnly)
    }

    // —— 不刷屏 ——

    @Test
    fun `名字超过三个给计数`() {
        val line = StopSummary.line(
            listOf(
                step("a_tool", false), step("b_tool", false),
                step("c_tool", false), step("d_tool", false),
            )
        )
        assertTrue(line, line.contains("等 4 个动作"))
        assertFalse(line, line.contains("d_tool"))
        assertTrue("仍要说清总数", line.contains("4 步"))
    }

    @Test
    fun `同名动作只列一次`() {
        val line = StopSummary.line(
            listOf(step("ui_tap", false), step("ui_tap", false), step("ui_tap", false))
        )
        assertTrue(line, line.contains("3 步改动已生效（ui_tap）"))
        assertEquals(1, Regex("ui_tap").findAll(line).count())
    }

    @Test
    fun `空输入不崩且始终以固定前缀开头`() {
        val cases = listOf(
            StopSummary.line(emptyList()),
            StopSummary.line(emptyList(), listOf("x")),
            StopSummary.line(listOf(step("y", true))),
            StopSummary.line(listOf(step("z", false, ok = false))),
        )
        cases.forEach { assertTrue(it, it.startsWith(StopSummary.PREFIX)) }
    }

    // —— 入口：从消息里取「本回合」——

    @Test
    fun `ofTurn 只算本回合，不把历史里的写操作算进来`() {
        val msgs = listOf(
            UserMessage("历史"),
            ToolMessage("old", "pay_confirm", content = "ok"),
            UserMessage("这一轮"),
            ToolMessage("new", "ui_tree", content = "ok"),
        )
        val line = StopSummary.ofTurn(msgs, historyCount = 2) { n -> n == "ui_tree" }
        assertTrue(line, line.contains("1 步查看"))
        assertFalse(line, line.contains("已生效"))
    }

    @Test
    fun `ofTurn 拿不到定义时仍按写处理`() {
        val msgs = listOf(UserMessage("x"), ToolMessage("1", "ui_tap", content = "ok"))
        assertTrue(StopSummary.ofTurn(msgs, 0) { null }.contains("已生效"))
    }
}
