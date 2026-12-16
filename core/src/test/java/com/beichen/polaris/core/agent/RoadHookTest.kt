package com.beichen.polaris.core.agent

import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 路口预警与 loop 的接缝（§11.19.2 ①）：查一句、收一下。
 *
 * 错法都是安静的：失败没记（预警永远不响）、预警没挂到结果上（模型看不到）、
 * 成功也被当成失败记（走两步就触发）、改掉了错误标记（模型以为这步成功了）。
 */
class RoadHookTest {

    private val t0 = 1_700_000_000_000L
    private val pkg = "com.tencent.mm"

    private fun book() = RoadBook(File(Files.createTempDirectory("road-hook").toFile(), "roads.json")) { t0 }

    private fun call() = ToolCall("c1", "ui_tap", JsonObject(mapOf("text" to JsonPrimitive("确认"))))

    private fun message(ok: Boolean, content: String = "结果正文") =
        ToolMessage("c1", "ui_tap", call().arguments, content, isError = !ok)

    @Test
    fun `没书或没任务类不查也不挂`() {
        assertEquals("", RoadHook.advice(null, "refund", pkg, 1))
        val m = message(ok = false)
        assertSame(m, RoadHook.after(null, m, "预警", "exception", "refund", pkg, 1, "t1", call()))
    }

    @Test
    fun `失败记进账簿，成功不记`() {
        val b = book()
        RoadHook.after(b, message(ok = true), "", "ok", "refund", pkg, 2, "t1", call())
        assertEquals("成功不该记", 0, b.size())
        RoadHook.after(b, message(ok = false), "", "exception", "refund", pkg, 2, "t1", call())
        assertEquals("失败应记", 1, b.size())
        val n = b.snapshot(t0).single()
        assertEquals("refund", n.task)
        assertEquals(pkg, n.pkg)
        assertEquals(2, n.step)
        assertEquals("ui_tap", n.tool)
        assertEquals("exception", n.code)
    }

    @Test
    fun `闸门类结果码不记`() {
        val b = book()
        RoadHook.after(b, message(ok = false), "", "approval_denied", "refund", pkg, 2, "t1", call())
        RoadHook.after(b, message(ok = false), "", "service_not_ready", "refund", pkg, 2, "t1", call())
        assertEquals(0, b.size())
    }

    @Test
    fun `预警挂在结果最前，原文与错误标记不变`() {
        val b = book()
        val m = message(ok = false, "没找到那个按钮")
        val out = RoadHook.after(b, m, "⚠️ 路口预警：示例", "exception", "refund", pkg, 2, "t1", call())
        assertEquals("⚠️ 路口预警：示例\n没找到那个按钮", out.content)
        assertTrue("仍是错误消息", out.isError)
        assertEquals("id 不变", m.id, out.id)
        assertTrue(RoadHook.hasAdvice(out))
        assertFalse(RoadHook.hasAdvice(m))
    }

    @Test
    fun `空预警不改消息，有预警才挂在第一条`() {
        val b = book()
        val m = message(ok = true, "成功正文")
        assertSame(m, RoadHook.after(b, m, "", "ok", "refund", pkg, 2, "t1", call()))
        for (i in 1..3) b.record("o$i", "refund", pkg, 2, "ui_tap", "exception", at = t0)
        val line = RoadHook.advice(b, "refund", pkg, 2)
        assertTrue(line, line.startsWith(RoadHook.PREFIX))
        assertEquals("没到门槛别查", "", RoadHook.advice(b, "refund", pkg, 3))
    }

    @Test
    fun `同一回合重试只更新最近一次，不重复计回合`() {
        val b = book()
        RoadHook.after(b, message(ok = false), "", "exception", "refund", pkg, 1, "t1", call())
        RoadHook.after(b, message(ok = false), "", "click_not_found", "refund", pkg, 1, "t1", call())
        val n = b.snapshot(t0).single()
        assertEquals("同回合只算一个", 1, n.turns)
        assertEquals("最近结果码应更新", "click_not_found", n.code)
        RoadHook.after(b, message(ok = false), "", "exception", "refund", pkg, 1, "t2", call())
        assertEquals("新回合应加一", 2, b.snapshot(t0).single().turns)
    }
}
