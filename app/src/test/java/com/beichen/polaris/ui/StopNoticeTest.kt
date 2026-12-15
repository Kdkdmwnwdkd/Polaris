package com.beichen.polaris.ui

import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.ToolCall
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 停止摘要的接线层：把 `_messages` 里的工具卡翻成一句人话。
 *
 * 这一层的错法与 `StopSummary` 不同——那边错在措辞，这边错在**归类**：
 * 把「被中断」当「失败」、把 `cancelled` 当 `cancelled_unknown`（顺序反了）、
 * 把还在转圈的写卡当成已完成。三种都不会报错，只让用户少看一眼或白紧张一次。
 */
class StopNoticeTest {

    private fun tool(
        name: String,
        result: String = "[ok] code=ok\nmessage: 完成",
        isError: Boolean = false,
        running: Boolean = false,
    ) = UiItem.Tool(
        call = ToolCall("id-$name-${result.hashCode()}", name, JsonObject(emptyMap())),
        result = result,
        isError = isError,
        running = running,
    )

    private fun readOnlyOf(vararg readOnly: String): (String) -> Boolean? =
        { name -> if (name in readOnly) true else false }

    @Test
    fun `只读卡说没有改动`() {
        val text = StopNotice.of(
            listOf(tool("ui_tree"), tool("ui_screenshot")),
            readOnlyOf("ui_tree", "ui_screenshot"),
        )
        assertTrue(text, text.contains("2 步查看"))
        assertTrue(text, text.contains("没有改动"))
    }

    @Test
    fun `写卡成功说已生效`() {
        val text = StopNotice.of(listOf(tool("ui_tap")), readOnlyOf())
        assertTrue(text, text.contains("1 步改动已生效"))
        assertTrue(text, text.contains("ui_tap"))
    }

    @Test
    fun `写卡业务失败不说已生效`() {
        val text = StopNotice.of(
            listOf(tool("write_file", result = "[error] code=io_error\nmessage: 没权限", isError = true)),
            readOnlyOf(),
        )
        assertFalse(text, text.contains("已生效"))
        assertTrue(text, text.contains("没成功"))
    }

    /** `cancelled_unknown` 是「写可能已生效」，必须单独报；不能并进「没改动」。 */
    @Test
    fun `中断的写报不确定且不说没改动`() {
        val text = StopNotice.of(
            listOf(
                tool("ui_tree"),
                tool(
                    "ui_tap",
                    result = "[error] code=cancelled_unknown\nmessage: 该调用已被用户停止",
                    isError = true,
                ),
            ),
            readOnlyOf("ui_tree"),
        )
        assertTrue(text, text.contains("不确定"))
        assertTrue(text, text.contains("ui_tap"))
        assertFalse(text, text.contains("没有改动"))
    }

    /** `cancelled` 是「确定没发生」：既不算成功也不算失败，一句都不该出现。 */
    @Test
    fun `中断的只读不报不确定也不算失败`() {
        val text = StopNotice.of(
            listOf(
                tool("ui_tree", result = "[error] code=cancelled\nmessage: 已停止", isError = true),
                tool("ui_tap"),
            ),
            readOnlyOf("ui_tree"),
        )
        assertFalse(text, text.contains("不确定"))
        assertFalse(text, text.contains("没成功"))
        assertTrue(text, text.contains("1 步改动已生效"))
    }

    /** 还在转圈的写卡：终态没到，只能按「可能已生效」报。 */
    @Test
    fun `还在转圈的写卡报不确定`() {
        val text = StopNotice.of(listOf(tool("pay_confirm", result = "", running = true)), readOnlyOf())
        assertTrue(text, text.contains("不确定"))
        assertTrue(text, text.contains("pay_confirm"))
    }

    /** 还在转圈的只读卡：确定没发生什么，提了只会制造焦虑。 */
    @Test
    fun `还在转圈的只读卡不提`() {
        val text = StopNotice.of(
            listOf(tool("ui_tree", result = "", running = true)),
            readOnlyOf("ui_tree"),
        )
        assertFalse(text, text.contains("不确定"))
        assertFalse(text, text.contains("ui_tree"))
    }

    @Test
    fun `非工具项被忽略`() {
        val text = StopNotice.of(
            listOf(UiItem.User("你好"), UiItem.Assistant("我在"), tool("ui_tap")),
            readOnlyOf(),
        )
        assertTrue(text, text.contains("1 步改动已生效"))
    }

    @Test
    fun `拿不到定义按写处理`() {
        val text = StopNotice.of(listOf(tool("mcp__x__do")), { null })
        assertTrue(text, text.contains("已生效"))
        assertFalse(text, text.contains("没有改动"))
    }

    @Test
    fun `空表不说没改动以外的任何结论`() {
        val text = StopNotice.of(emptyList(), readOnlyOf())
        assertTrue(text, text.contains("什么都没改"))
    }

    // —— 第二句：停在哪儿、能退什么（§11.21.7 后半，SafePoint 的接线） ——

    @Test
    fun `写完文件后指向真能按的回滚入口`() {
        val written = UiItem.Tool(
            call = ToolCall(
                "id-w", "write_file",
                kotlinx.serialization.json.JsonObject(
                    mapOf("path" to kotlinx.serialization.json.JsonPrimitive("notes/a.txt"))
                )
            ),
            result = "[ok] code=write_ok\nmessage: 完成",
            isError = false,
        )
        val text = StopNotice.of(listOf(written), readOnlyOf())
        assertTrue(text, text.contains("停得干净"))
        assertTrue(text, text.contains("notes/a.txt"))
        // 这句话必须指向**真实存在**的入口：编辑器的自动备份区能一键回滚。
        assertTrue(text, text.contains("编辑器 → 自动备份"))
    }

    @Test
    fun `只读回合不加第二句`() {
        val text = StopNotice.of(listOf(tool("ui_tree")), readOnlyOf("ui_tree"))
        assertFalse(text, text.contains("停得干净"))
    }

    // —— shell_run 的写目标识别（§11.21.7 尚未做项） ——

    private fun shellTool(
        command: String,
        result: String = "[ok] code=ok\nmessage: 完成",
        isError: Boolean = false,
        running: Boolean = false,
    ) = UiItem.Tool(
        call = ToolCall(
            "id-shell-" + command.hashCode(),
            "shell_run",
            JsonObject(mapOf("command" to kotlinx.serialization.json.JsonPrimitive(command))),
        ),
        result = result,
        isError = isError,
        running = running,
    )

    @Test
    fun `只读 shell 命令按查看算而不是改动`() {
        // 注册表里 shell_run 恒为写（readOnlyOf 返回 false），但命令本身确定只读。
        val text = StopNotice.of(listOf(shellTool("ls -la")), readOnlyOf())
        assertTrue(text, text.contains("1 步查看"))
        assertTrue(text, text.contains("没有改动"))
        assertFalse(text, text.contains("改动已生效"))
    }

    @Test
    fun `只读 shell 命令失败不报半截`() {
        val text = StopNotice.of(
            listOf(shellTool("ls /nope", result = "[error] code=exit_2\nmessage: 没有那个文件", isError = true)),
            readOnlyOf(),
        )
        assertFalse("只读命令失败不该说停在半截：$text", text.contains("停在半截"))
        assertFalse("只读命令失败不该算写失败：$text", text.contains("没成功"))
    }

    @Test
    fun `带重定向的 shell 命令说出写到的文件`() {
        val text = StopNotice.of(listOf(shellTool("echo hi > notes/a.txt")), readOnlyOf())
        assertTrue(text, text.contains("改动已生效"))
        assertTrue(text, text.contains("notes/a.txt"))
        assertTrue(text, text.contains("没有备份"))
        assertFalse(text, text.contains("自动备份"))
    }

    @Test
    fun `运行中的只读 shell 不报不确定`() {
        val text = StopNotice.of(
            listOf(shellTool("ls -la", result = "", running = true)),
            readOnlyOf(),
        )
        assertFalse("只读 shell 被中断无副作用：$text", text.contains("不确定"))
    }

    // —— 停止气泡的动作（§11.21.7 尚未做项：气泡能承载动作） ——

    private fun writeTool(path: String, isError: Boolean = false) = UiItem.Tool(
        call = ToolCall(
            "id-write-$path-$isError",
            "write_file",
            JsonObject(mapOf("path" to kotlinx.serialization.json.JsonPrimitive(path))),
        ),
        result = if (isError) "[error] code=io_error\nmessage: 没权限" else "[ok] code=write_ok\nmessage: 完成",
        isError = isError,
    )

    @Test
    fun `写完文件时停止气泡带上可退动作`() {
        val n = StopNotice.notice(listOf(writeTool("notes/a.txt")), readOnlyOf())
        assertTrue(n.text, n.text.contains("编辑器 → 自动备份"))
        assertTrue("有可退文件却没有动作", n.canRetreat)
    }

    @Test
    fun `只读回合不带动`() {
        val n = StopNotice.notice(listOf(tool("ui_tree")), readOnlyOf("ui_tree"))
        assertFalse("只读回合不该出现「去自动备份」按钮", n.canRetreat)
    }

    @Test
    fun `碰屏完成不带动`() {
        val n = StopNotice.notice(listOf(tool("ui_tap")), readOnlyOf())
        assertFalse("碰屏没有备份可退，不该给自动备份按钮", n.canRetreat)
    }

    @Test
    fun `文件写失败不带动`() {
        val n = StopNotice.notice(listOf(writeTool("notes/a.txt", isError = true)), readOnlyOf())
        assertFalse("原子写失败没碰过文件，不该给自动备份按钮", n.canRetreat)
        assertFalse("失败不该指向自动备份：${n.text}", n.text.contains("自动备份"))
    }

    @Test
    fun `半截 + 可退文件仍带动作`() {
        val n = StopNotice.notice(
            listOf(
                writeTool("a.txt"),
                shellTool("echo hi > b.txt", result = "[error] code=exit_1\nmessage: 失败", isError = true),
            ),
            readOnlyOf(),
        )
        assertTrue("有文件写完整且可退，应带动作", n.canRetreat)
        assertTrue(n.text, n.text.contains("停在半截"))
        assertTrue(n.text, n.text.contains("自动备份"))
    }

    @Test
    fun `shell 写到的文件没有备份不带动作`() {
        val n = StopNotice.notice(listOf(shellTool("echo hi > out.txt")), readOnlyOf())
        assertFalse("shell 重定向没有备份可退，不该给自动备份按钮", n.canRetreat)
        assertFalse(n.text, n.text.contains("自动备份"))
    }

    @Test
    fun `of 与 notice 的正文同源`() {
        val tail = listOf(writeTool("a.txt"), tool("ui_tap"))
        assertEquals(StopNotice.notice(tail, readOnlyOf()).text, StopNotice.of(tail, readOnlyOf()))
    }
}
