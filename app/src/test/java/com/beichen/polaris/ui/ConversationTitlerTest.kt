package com.beichen.polaris.ui

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.PingResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话标题生成的行为判据（2026-12-06）。
 *
 * ## 为什么这批断言值得写
 *
 * 这段逻辑以前在 `ChatViewModel.maybeGenerateTitle`，判据为零，但它决定的是
 * 一个**用户每天都会看到**的东西：抽屉里每个会话叫什么。它的四条规则都是
 * 「不做也不会崩、做了就烦人」的类型：
 *
 * - 该生成时不生成 → 一排「新对话」，分不清谁是谁；
 * - 不该生成时生成 → 一次多余的模型调用（本地档还要抢 prefill 的 CPU）；
 * - 覆盖用户手改的标题 → 用户改一次、被 AI 改回去一次，最后放弃改名；
 * - 本地档调模型 → 拿到「我能回答问题、解释概念……」当标题（真机发生过）。
 *
 * ## 怎么让异步可断言
 *
 * 生产跑在 `Dispatchers.IO`，测试传入 `Dispatchers.Unconfined`：`launch` 会就地执行到
 * 第一个真挂起点，假客户端没有挂起，所以 `maybe()` 返回时结果已经落定。这样不需要
 * `runBlocking`/`advanceTimeBy`，失败时也能直接看到断言行号。
 */
class ConversationTitlerTest {

    private class FakeClient(
        private val reply: String?,
        private val boom: Throwable? = null
    ) : LLMClient {
        override val id: String = "fake"
        var calls = 0
        var lastMessages: List<ChatMessage> = emptyList()

        override suspend fun chat(messages: List<ChatMessage>, tools: List<AgentTool>): AssistantMessage {
            calls++
            lastMessages = messages
            boom?.let { throw it }
            return AssistantMessage(reply.orEmpty())
        }

        override suspend fun testPing(): PingResult = throw UnsupportedOperationException()
    }

    private class Harness(
        titles: Map<String, String> = mapOf("c1" to "新对话"),
        local: Boolean = false,
        reply: String? = "模型配置入门",
        boom: Throwable? = null
    ) {
        private val store = titles.toMutableMap()
        val titles: MutableMap<String, String> get() = store
        val renames = mutableListOf<Pair<String, String>>()
        var refreshed = 0
        var local = local
        val client = FakeClient(reply, boom)
        var clientRequested = 0
        val logs = mutableListOf<String>()

        val titler = ConversationTitler(
            scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()),
            titleOf = { id -> store[id] },
            rename = { id, title ->
                renames += id to title
                store[id] = title
            },
            onRenamed = { refreshed++ },
            isLocalProvider = { local },
            taskClient = {
                clientRequested++
                client
            },
            log = { logs += it },
            io = Dispatchers.Unconfined
        )
    }

    // —— 该不该生成 ——

    @Test
    fun `无信息量的开场不生成`() {
        val h = Harness()
        h.titler.maybe("c1", "你好")
        assertEquals("不该调模型", 0, h.clientRequested)
        assertTrue("不该改名", h.renames.isEmpty())
    }

    @Test
    fun `用户手改过的标题永不覆盖`() {
        val h = Harness(titles = mapOf("c1" to "我的周报草稿"))
        h.titler.maybe("c1", "帮我写一份这周的周报，重点写支付模块")
        assertTrue("覆盖了手改标题：${h.renames}", h.renames.isEmpty())
        assertEquals("手改标题仍调了模型", 0, h.clientRequested)
    }

    @Test
    fun `默认标题会被生成替换`() {
        val h = Harness(titles = mapOf("c1" to "新对话"), reply = "「支付模块周报」")
        h.titler.maybe("c1", "帮我写一份这周的周报，重点写支付模块")
        assertEquals(listOf("c1" to "支付模块周报"), h.renames)
        assertEquals(1, h.refreshed)
    }

    @Test
    fun `早期截取的首句标题也允许替换`() {
        val text = "帮我看看这个崩溃日志"
        val h = Harness(titles = mapOf("c1" to text.take(20)), reply = "崩溃日志排查")
        h.titler.maybe("c1", text)
        assertEquals(listOf("c1" to "崩溃日志排查"), h.renames)
    }

    @Test
    fun `会话不存在时按空标题处理，不抛`() {
        val h = Harness(titles = emptyMap())
        h.titler.maybe("c-missing", "这个会话已经删了但回调还在")
        assertEquals(listOf("c-missing" to "模型配置入门"), h.renames)
    }

    // —— 本地档：不调模型 ——

    @Test
    fun `本地档截取首句且不调模型`() {
        val h = Harness(local = true)
        val text = "分析这份崩溃日志"
        h.titler.maybe("c1", text)
        assertEquals("本地档不该请求客户端", 0, h.clientRequested)
        assertEquals(listOf("c1" to text), h.renames)
        assertTrue("日志要能证明没调模型：${h.logs}", h.logs.any { it.contains("未调用模型") })
    }

    @Test
    fun `本地档首行清洗后为空则不改名`() {
        // 有信息量（第二行有汉字）但首行是纯标点：clean 取首行 → null，不能拿空串去改名
        val h = Harness(local = true)
        h.titler.maybe("c1", "？！\n帮我看看这个日志")
        assertTrue("空标题不该上屏：${h.renames}", h.renames.isEmpty())
    }

    @Test
    fun `本地档首句与现标题相同则不重复落盘`() {
        val text = "分析这份崩溃日志"
        val h = Harness(titles = mapOf("c1" to text), local = true)
        h.titler.maybe("c1", text)
        assertTrue("同名不该再写一次：${h.renames}", h.renames.isEmpty())
    }

    // —— 云端档：清洗与失败 ——

    @Test
    fun `云端档清洗引号与前缀`() {
        val h = Harness(reply = "「支付模块周报」")
        h.titler.maybe("c1", "帮我写一份这周的周报，重点写支付模块")
        assertEquals(listOf("c1" to "支付模块周报"), h.renames)
    }

    @Test
    fun `模型返回空内容时保持原标题`() {
        val h = Harness(reply = "   ")
        h.titler.maybe("c1", "帮我写一份这周的周报，重点写支付模块")
        assertTrue("空标题上了屏：${h.renames}", h.renames.isEmpty())
        assertEquals("新对话", h.titles["c1"])
    }

    @Test
    fun `生成失败静默，不抛不改名`() {
        val h = Harness(boom = java.io.IOException("network down"))
        h.titler.maybe("c1", "帮我写一份这周的周报，重点写支付模块")
        assertTrue("失败不该改名：${h.renames}", h.renames.isEmpty())
        assertTrue("失败要留日志：${h.logs}", h.logs.any { it.contains("保持原标题") })
    }

    @Test
    fun `提示词里只有标题生成要求，不带工具`() {
        val h = Harness()
        h.titler.maybe("c1", "帮我写一份这周的周报，重点写支付模块")
        val sys = h.client.lastMessages.first() as com.beichen.polaris.core.SystemMessage
        assertTrue("系统提示丢了", sys.content.contains("标题生成器"))
        assertTrue("要求只输出标题", sys.content.contains("只输出标题"))
    }

    @Test
    fun `默认标题常量与产品文案一致`() {
        assertEquals("新对话", ConversationTitler.DEFAULT_TITLE)
    }
}
