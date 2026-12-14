package com.beichen.polaris.core.agent

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.TokenUsage
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.5 未做项：失败 / 被停止回合的读数（TurnGauge）。
 *
 * 这几条守的全是「不报错、只是数字不对」：
 * 把上一回合的用量算进来、附截图后把前面的步数切掉、快照不复制读到的是后来的列表、
 * 没回传 usage 被当成 0 元。
 */
class TurnGaugeTest {

    private fun tool(id: String, name: String = "ui_tap") =
        ToolMessage(id = id, name = name, content = "ok")

    private fun assistant(content: String = "", usage: TokenUsage? = null, tools: List<String> = emptyList()) =
        AssistantMessage(
            content = content,
            toolCalls = tools.map { com.beichen.polaris.core.ToolCall(it, "ui_tap", kotlinx.serialization.json.JsonObject(emptyMap())) },
            usage = usage
        )

    @Test
    fun `没有快照时是空读数，不是零元`() {
        val r = TurnGauge().reading()
        assertEquals(0, r.steps)
        assertTrue(r.toolIds.isEmpty())
        assertFalse("没快照时不能声称供应商回传了用量", r.usageReported)
        assertEquals(TokenUsage.EMPTY, r.usage)
    }

    @Test
    fun `只算本轮，上一回合的工具与用量不进来`() {
        val g = TurnGauge()
        val prefix = listOf(
            SystemMessage("sys"),
            UserMessage("上一轮"),
            assistant("旧回答", TokenUsage(99_000, 9_000)),
            tool("old-tool"),
            UserMessage("这一轮")
        )
        g.observe(prefix)
        g.observe(
            prefix + listOf(
                assistant("新回答", TokenUsage(1_000, 100), listOf("c1")),
                tool("c1")
            )
        )
        val r = g.reading()
        assertEquals("只数本轮工具", 1, r.steps)
        assertEquals("只算本轮调用 id", setOf("c1"), r.toolIds)
        assertEquals("只算本轮用量", TokenUsage(1_000, 100), r.usage)
        assertTrue(r.usageReported)
    }

    @Test
    fun `工具截图回灌的合成用户消息不重置锚点`() {
        // 附了截图后 loop 会补一条 UserMessage("请看下面由工具返回的画面：", ...)——
        // 若拿「最后一条 UserMessage」当锚点，前面的步数会被一刀切掉。
        val g = TurnGauge()
        val prefix = listOf(SystemMessage("sys"), UserMessage("帮我看看"))
        g.observe(prefix)
        g.observe(
            prefix + listOf(
                assistant("第一步", TokenUsage(1_000, 100)),
                tool("c1"),
                UserMessage("请看下面由工具返回的画面：", listOf("data:image/jpeg;base64,xx")),
                assistant("第二步", TokenUsage(2_000, 200)),
                tool("c2")
            )
        )
        val r = g.reading()
        assertEquals("附截图前的那一步不能丢", 2, r.steps)
        assertEquals(setOf("c1", "c2"), r.toolIds)
        assertEquals(TokenUsage(3_000, 300), r.usage)
    }

    @Test
    fun `后续快照不会挪动锚点`() {
        val g = TurnGauge()
        g.observe(listOf(SystemMessage("sys"), UserMessage("问题")))
        g.observe(
            listOf(
                SystemMessage("sys"), UserMessage("问题"),
                assistant("答", TokenUsage(500, 50)), tool("c1")
            )
        )
        val r = g.reading()
        assertEquals(1, r.steps)
        assertEquals(TokenUsage(500, 50), r.usage)
    }

    @Test
    fun `快照必须复制，之后往原列表追加不能改读数`() {
        val g = TurnGauge()
        val live = mutableListOf<ChatMessage>(
            SystemMessage("sys"), UserMessage("问题")
        )
        g.observe(live)
        live.add(assistant("答", TokenUsage(500, 50)))
        live.add(tool("c1"))
        g.observe(live)
        live.add(tool("late"))
        live.add(assistant("后来才到", TokenUsage(9_000, 900)))
        val r = g.reading()
        assertEquals("当时那一下只有一步", 1, r.steps)
        assertEquals("后来的用量不能倒灌进当时的快照", TokenUsage(500, 50), r.usage)
    }

    @Test
    fun `供应商没回传 usage 时 reported 为假`() {
        val g = TurnGauge()
        val prefix = listOf(SystemMessage("sys"), UserMessage("问题"))
        g.observe(prefix)
        g.observe(prefix + listOf(assistant("无用量", usage = null), tool("c1")))
        val r = g.reading()
        assertEquals(1, r.steps)
        assertFalse("没回传不能当成 0 元", r.usageReported)
        assertEquals(TokenUsage.EMPTY, r.usage)
    }

    @Test
    fun `reset 清空并按新回合重新定锚`() {
        val g = TurnGauge()
        val first = listOf(SystemMessage("sys"), UserMessage("第一轮"))
        g.observe(first)
        g.observe(first + tool("old"))
        assertEquals(1, g.reading().steps)
        g.reset()
        assertFalse(g.reading().usageReported)
        assertEquals(0, g.reading().steps)
        // 第二轮的历史比第一轮长（带上一轮对话）；新锚点必须是这份快照的最后一条。
        val second = listOf(
            SystemMessage("sys"),
            UserMessage("第一轮"),
            assistant("旧答", TokenUsage(99_000, 9_000)),
            tool("old"),
            UserMessage("第二轮")
        )
        g.observe(second)
        g.observe(second + assistant("答", TokenUsage(10, 1)))
        val r = g.reading()
        assertEquals("新锚点是第二轮的用户消息，旧工具不进来", 0, r.steps)
        assertTrue(r.usageReported)
        assertEquals("旧回合的用量不许带进来", TokenUsage(10, 1), r.usage)
    }

    @Test
    fun `空快照被忽略不影响下一次定锚`() {
        val g = TurnGauge()
        g.observe(emptyList())
        val prefix = listOf(SystemMessage("sys"), UserMessage("问题"))
        g.observe(prefix)
        g.observe(prefix + tool("c1"))
        assertEquals(1, g.reading().steps)
    }

    @Test
    fun `多轮用量相加，工具 id 全收集`() {
        val g = TurnGauge()
        val prefix = listOf(SystemMessage("sys"), UserMessage("问题"))
        g.observe(prefix)
        g.observe(
            prefix + listOf(
                assistant("", TokenUsage(1_000, 100, cachedPromptTokens = 300)),
                tool("c1"),
                assistant("", TokenUsage(2_000, 200)),
                tool("c2"),
                assistant("答", TokenUsage(3_000, 300))
            )
        )
        val r = g.reading()
        assertEquals(2, r.steps)
        assertEquals(setOf("c1", "c2"), r.toolIds)
        assertEquals(TokenUsage(6_000, 600, cachedPromptTokens = 300), r.usage)
    }
}
