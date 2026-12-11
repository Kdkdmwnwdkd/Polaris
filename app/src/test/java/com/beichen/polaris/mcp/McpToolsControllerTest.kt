package com.beichen.polaris.mcp

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolRegistry
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.mcp.McpServerConfig
import com.beichen.polaris.core.mcp.McpToolLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `McpToolsController` 的四条语义判据。
 *
 * 这层原来长在 `ChatViewModel` 里，问题不是「代码难读」，而是三条行为没人钉：
 *  - 工具装没装上（停用的有没有撤）；
 *  - 服务器挂了，首条消息还等不等（答案是**不等**，8 秒到点照跑）；
 *  - 配置读崩了，启动会不会跟着崩（答案是**不会**，按没有服务器处理）。
 *
 * 这些都是异步的，肉眼看不出来；只有把「刷新一次」真的跑完再断言才作数。
 */
class McpToolsControllerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class FakeTool(override val name: String) : AgentTool {
        override val description: String = "fake"
        override val parameters: JsonSchema = JsonSchema()
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult.ok(message = "ok")
    }

    /** 按服务器 id 给工具；[failing] 里的服务器「连不上」。 */
    private class FakeLoader(
        private val toolsByServer: Map<String, List<String>>,
        private val failing: Set<String> = emptySet()
    ) : McpToolLoader {
        val loaded = mutableListOf<String>()

        override suspend fun load(server: McpServerConfig, maxTools: Int): Result<List<AgentTool>> {
            loaded += server.id
            if (server.id in failing) return Result.failure(IllegalStateException("连不上 ${server.id}"))
            return Result.success(toolsByServer[server.id].orEmpty().map { FakeTool(it) })
        }
    }

    private fun cfg(id: String, enabled: Boolean = true) =
        McpServerConfig(id = id, name = id, url = "http://$id", enabled = enabled)

    private fun controller(
        registry: ToolRegistry,
        loader: McpToolLoader,
        servers: () -> List<McpServerConfig>
    ) = McpToolsController(
        scope = scope,
        registry = registry,
        loadServers = servers,
        loader = loader
    )

    @Test
    fun `只连启用的服务器，停用的不占用连接`() = runBlocking {
        val registry = ToolRegistry()
        val loader = FakeLoader(mapOf("a" to listOf("a1", "a2"), "b" to listOf("b1")))
        val c = controller(registry, loader) { listOf(cfg("a"), cfg("b", enabled = false)) }

        c.refresh().join()
        c.awaitReady(timeoutMs = 2_000)

        assertTrue(c.isReady)
        assertEquals(listOf("a"), loader.loaded)
        assertEquals(listOf("a1", "a2"), registry.names().sorted())
    }

    @Test
    fun `服务器连不上也要放行首条消息`() = runBlocking {
        val registry = ToolRegistry()
        val loader = FakeLoader(mapOf("a" to listOf("a1")), failing = setOf("a"))
        val c = controller(registry, loader) { listOf(cfg("a")) }

        c.refresh().join()
        c.awaitReady(timeoutMs = 2_000)

        assertTrue("失败路径必须 complete，否则首条消息白等 8 秒", c.isReady)
        assertNotNull(c.lastResult)
        assertEquals(1, c.lastResult!!.failed.size)
        assertTrue(registry.names().isEmpty())
    }

    @Test
    fun `配置读崩按空列表处理，启动不跟着崩`() = runBlocking {
        val registry = ToolRegistry()
        val loader = FakeLoader(emptyMap())
        val c = controller(registry, loader) { throw IllegalStateException("prefs 坏了") }

        c.refresh().join()
        c.awaitReady(timeoutMs = 2_000)

        assertTrue(c.isReady)
        assertNotNull(c.lastResult)
        assertTrue(loader.loaded.isEmpty())
    }

    @Test
    fun `停用后再次刷新会撤掉那台的工具`() = runBlocking {
        val registry = ToolRegistry()
        val loader = FakeLoader(mapOf("a" to listOf("a1"), "b" to listOf("b1", "b2")))
        var servers = listOf(cfg("a"), cfg("b"))
        val c = controller(registry, loader) { servers }

        c.refresh().join()
        c.awaitReady()
        assertEquals(listOf("a1", "b1", "b2"), registry.names().sorted())

        servers = listOf(cfg("a"), cfg("b", enabled = false))
        c.refresh().join()
        c.awaitReady()

        assertEquals(listOf("a1"), registry.names().sorted())
        assertEquals(2, c.lastResult!!.revoked)
    }

    @Test
    fun `同一份配置刷两次是幂等的`() = runBlocking {
        val registry = ToolRegistry()
        val loader = FakeLoader(mapOf("a" to listOf("a1")))
        val c = controller(registry, loader) { listOf(cfg("a")) }

        c.refresh().join()
        c.awaitReady()
        c.refresh().join()
        c.awaitReady()

        assertEquals(1, registry.names().size)
        // 指纹没变就不重连：第二次连 loader 都不该被调——重连一次就断一次正在用的会话。
        assertEquals(1, loader.loaded.size)
        assertEquals("第二次不该重复装", 0, c.lastResult!!.installed)
        assertEquals(0, c.lastResult!!.revoked)
    }

    @Test
    fun `没刷新过时等待会按超时返回而不是永久挂住`() = runBlocking {
        val c = controller(ToolRegistry(), FakeLoader(emptyMap())) { emptyList() }

        val start = System.currentTimeMillis()
        c.awaitReady(timeoutMs = 80)
        val elapsed = System.currentTimeMillis() - start

        assertFalse(c.isReady)
        assertTrue("至少要等满 80ms，实际 $elapsed", elapsed >= 70)
        assertTrue("超时后必须返回，实际 $elapsed", elapsed < 1_500)
    }
}
