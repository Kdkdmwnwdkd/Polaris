package com.beichen.polaris.ui

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.LLMConfig
import com.beichen.polaris.core.ModelProfile
import com.beichen.polaris.core.PingResult
import com.beichen.polaris.skill.ModelConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型配置族的行为判据（纯 JVM，假存储 + 假工厂）。
 *
 * 这一层最容易出的不是崩溃，而是**状态分裂**：界面切了档案、主循环还在用旧配置；
 * 删了当前档案、config 仍指向它；任务模型找的档案已经没了却静默用空配置。
 * 所以下面的断言都盯着「同一时刻三个状态（档案表 / activeId / config）是否一致」。
 */
class ModelConfigControllerTest {

    private class FakeStore(
        var profiles: List<ModelProfile> = emptyList(),
        var activeId: String? = null
    ) {
        var saves = 0
        var lastSavedId: String = ""

        fun controller(
            provider: (String, LLMConfig) -> LLMClient = { id, _ -> FakeClient(id) },
            beforeBuild: () -> Unit = {},
            taskProfileId: () -> String = { "" },
            log: (String) -> Unit = {},
            newId: () -> String = { "generated" }
        ) = ModelConfigController(
            loadProfiles = { profiles },
            loadActiveId = { activeId },
            saveProfiles = { list, id ->
                profiles = list
                activeId = id
                saves++
                lastSavedId = id
            },
            provider = provider,
            beforeBuild = beforeBuild,
            taskProfileId = taskProfileId,
            log = log,
            newId = newId
        )
    }

    private class FakeClient(override val id: String) : LLMClient {
        override suspend fun chat(messages: List<ChatMessage>, tools: List<AgentTool>): AssistantMessage =
            throw UnsupportedOperationException("测试里不该真的发请求")

        override suspend fun testPing(): PingResult =
            throw UnsupportedOperationException("测试里不该真的发请求")
    }

    private fun cfg(model: String, key: String = "sk-x", url: String = "https://api.example.com/v1") =
        ModelConfig(baseUrl = url, apiKey = key, model = model)

    // —— 1. 空档案：建默认并落盘，App 不能因为配置坏了起不来 ——

    @Test
    fun `档案表为空时自建默认档案并落盘`() {
        val store = FakeStore()
        val c = store.controller()

        assertEquals(1, c.profiles.value.size)
        assertEquals("默认配置", c.profiles.value.first().name)
        assertEquals(c.profiles.value.first().id, c.activeProfileId.value)
        assertEquals(1, store.saves)
        assertEquals(c.activeProfileId.value, store.activeId)
    }

    // —— 2. activeId 漂移：回退第一个，并把内存态纠正过来 ——

    @Test
    fun `activeId 指向不存在的档案时回退第一个`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val b = ModelProfile("b", "乙", cfg("m-b"))
        val c = FakeStore(listOf(a, b), "gone").controller()

        assertEquals("a", c.activeProfileId.value)
        assertEquals("m-a", c.config.value.model)
    }

    // —— 3. 更新：只改当前档案，且清洗真的生效 ——

    @Test
    fun `更新只改当前档案并清洗字段`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val b = ModelProfile("b", "乙", cfg("m-b"))
        val store = FakeStore(listOf(a, b), "a")
        val c = store.controller()

        c.update(cfg("m-new", key = "sk-a b", url = "https://api.example.com/v1/"))

        assertEquals("sk-ab", c.config.value.apiKey)
        assertEquals("https://api.example.com/v1", c.config.value.baseUrl)
        assertEquals("m-new", c.config.value.model)
        // 另一份档案一个字都不该动
        assertEquals("m-b", c.profiles.value.first { it.id == "b" }.config.model)
        assertEquals(1, store.saves)
    }

    // —— 4. 新建：不继承供应商、立即切换、空白名有回退 ——

    @Test
    fun `新建档案从零开始并立即切换`() {
        // 当前档案故意用 claude：新建若「继承当前供应商」，这里会变成 claude 而不是 openai
        val a = ModelProfile("a", "甲", cfg("m-a").copy(providerId = "claude"))
        val store = FakeStore(listOf(a), "a")
        var seq = 0
        val c = store.controller(newId = { "new-${++seq}" })

        val id = c.add("  ")

        assertEquals("new-1", id)
        assertEquals(id, c.activeProfileId.value)
        assertEquals("配置 2", c.profiles.value.first { it.id == id }.name)
        assertEquals("", c.config.value.apiKey)
        assertEquals("", c.config.value.baseUrl)
        assertEquals("openai", c.config.value.providerId)
    }

    // —— 5. 切换：不存在的 id 是 no-op，不能把配置切空 ——

    @Test
    fun `切换到不存在的档案不改变现状`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val c = FakeStore(listOf(a), "a").controller()

        c.switch("nope")

        assertEquals("a", c.activeProfileId.value)
        assertEquals("m-a", c.config.value.model)
    }

    @Test
    fun `切换到另一份档案后配置与 activeId 同步`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val b = ModelProfile("b", "乙", cfg("m-b"))
        val c = FakeStore(listOf(a, b), "a").controller()

        c.switch("b")

        assertEquals("b", c.activeProfileId.value)
        assertEquals("m-b", c.config.value.model)
    }

    // —— 6. 重命名：空白名忽略（防止用户清空后按确定） ——

    @Test
    fun `重命名空白名不生效`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val store = FakeStore(listOf(a), "a")
        val c = store.controller()

        c.rename("a", "   ")

        assertEquals("甲", c.profiles.value.first().name)
        assertEquals(0, store.saves)
    }

    // —— 7. 删除：至少留一个；删当前要连带换 config ——

    @Test
    fun `只剩一个档案时拒绝删除`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val store = FakeStore(listOf(a), "a")
        val c = store.controller()

        c.delete("a")

        assertEquals(1, c.profiles.value.size)
        assertEquals(0, store.saves)
    }

    @Test
    fun `删掉当前档案会切到剩下第一个并换配置`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val b = ModelProfile("b", "乙", cfg("m-b"))
        val store = FakeStore(listOf(a, b), "b")
        val c = store.controller()

        c.delete("b")

        assertEquals(listOf("a"), c.profiles.value.map { it.id })
        assertEquals("a", c.activeProfileId.value)
        assertEquals("m-a", c.config.value.model)
        assertEquals(1, store.saves)
    }

    @Test
    fun `删掉非当前档案不动 activeId 与配置`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val b = ModelProfile("b", "乙", cfg("m-b"))
        val c = FakeStore(listOf(a, b), "b").controller()

        c.delete("a")

        assertEquals("b", c.activeProfileId.value)
        assertEquals("m-b", c.config.value.model)
    }

    // —— 8. 记哪个模型：本地统一记 local-llama，避免被云端价目表误命中 ——

    @Test
    fun `本地供应商统一记 local-llama`() {
        val local = ModelProfile("l", "本地", ModelConfig(providerId = "local-llama", model = "gpt-4o-mini"))
        val c = FakeStore(listOf(local), "l").controller()

        assertEquals("local-llama", c.currentModel())
    }

    @Test
    fun `云端记模型名`() {
        val a = ModelProfile("a", "甲", cfg("deepseek-chat"))
        val c = FakeStore(listOf(a), "a").controller()

        assertEquals("deepseek-chat", c.currentModel())
    }

    // —— 9. 主客户端：用当前配置、取前刷新 Key 池、同值不重复打日志 ——

    @Test
    fun `主客户端用当前配置且取前刷新 Key 池`() {
        val a = ModelProfile("a", "甲", cfg("m-a", key = "sk-a"))
        var built: LLMConfig? = null
        var providerId = ""
        var refreshes = 0
        val c = FakeStore(listOf(a), "a").controller(
            provider = { id, cfg -> providerId = id; built = cfg; FakeClient(id) },
            beforeBuild = { refreshes++ }
        )

        c.mainClient()

        assertEquals("openai", providerId)
        assertEquals("m-a", built!!.model)
        assertEquals("sk-a", built!!.apiKey)
        assertEquals(1, refreshes)
    }

    @Test
    fun `同一份配置不重复打主客户端日志`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val lines = mutableListOf<String>()
        val c = FakeStore(listOf(a), "a").controller(log = { lines += it })

        c.mainClient()
        c.mainClient()
        assertEquals(1, lines.size)

        c.update(cfg("m-b"))
        c.mainClient()
        assertEquals(2, lines.size)
    }

    // —— 10. 任务客户端：指定档案优先，档案没了回退主配置 ——

    @Test
    fun `任务客户端用指定档案，档案不存在则回退主配置`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val b = ModelProfile("b", "乙", cfg("m-b"))
        var used = ""
        var taskId = "b"
        val c = FakeStore(listOf(a, b), "a").controller(
            provider = { _, cfg -> used = cfg.model; FakeClient("openai") },
            taskProfileId = { taskId }
        )

        c.taskClient()
        assertEquals("m-b", used)

        taskId = "gone"
        c.taskClient()
        assertEquals("m-a", used)
    }

    @Test
    fun `任务客户端不刷新备用 Key 池`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        var refreshes = 0
        val c = FakeStore(listOf(a), "a").controller(beforeBuild = { refreshes++ })

        c.taskClient()

        assertEquals(0, refreshes)
    }

    @Test
    fun `reload 后档案表与 activeId 一起换`() {
        val a = ModelProfile("a", "甲", cfg("m-a"))
        val store = FakeStore(listOf(a), "a")
        val c = store.controller()
        val b = ModelProfile("b", "乙", cfg("m-b"))

        store.profiles = listOf(a, b)
        store.activeId = "b"
        c.reload()

        assertEquals(listOf("a", "b"), c.profiles.value.map { it.id })
        assertEquals("b", c.activeProfileId.value)
        // reload 只换表与 id；config 由下一次 update/switch 或重建时对齐——
        // 这是既有语义，本批不借重构改行为。
        assertNotEquals("", c.activeProfileId.value)
        assertTrue(c.profiles.value.isNotEmpty())
    }
}
