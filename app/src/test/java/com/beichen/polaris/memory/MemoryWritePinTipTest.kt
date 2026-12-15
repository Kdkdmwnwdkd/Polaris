package com.beichen.polaris.memory

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * §11.21.6：新写的记忆撞上一条用户钉住的记忆时，回执不能只说「已记住」。
 *
 * 钉住的那条不会被自动取代，两条同时生效；如果回执不点明，模型看到两条互相矛盾
 * 的记忆会随机挑一条回答，用户也不知道自己有一条被钉着。
 */
class MemoryWritePinTipTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun args(content: String, kind: String): JsonObject = JsonObject(
        mapOf("content" to JsonPrimitive(content), "kind" to JsonPrimitive(kind))
    )

    @Test
    fun `撞上钉住的记忆时回执说明两条并存且不能删`() = runBlocking {
        val store = MemoryStore(tmp.newFolder())
        val pinned = store.add("住在北京市朝阳区", kind = "fact")
        store.setPinned(pinned.id, true)

        val r = MemoryWriteTool(store).execute(args("住在北京市朝阳区望京街道", "fact"))
        assertTrue("应写入成功：${r.message}", r.ok)
        assertEquals("memory_written", r.code)
        assertTrue("要说明是钉住的记忆：${r.message}", r.message.indexOf("钉住") >= 0)
        assertTrue("要说明两条都保留：${r.message}", r.message.indexOf("两条都保留") >= 0)
        assertTrue("不能教模型调用 memory_forget：${r.message}", r.message.indexOf("别为它调用 memory_forget") >= 0)
        assertTrue("钉住的仍生效", store.snapshot().first { it.id == pinned.id }.isActive)
    }

    @Test
    fun `没有钉住冲突时不带这段提示`() = runBlocking {
        val store = MemoryStore(tmp.newFolder())
        val pinned = store.add("住在北京市朝阳区", kind = "fact")
        store.setPinned(pinned.id, true)

        val r = MemoryWriteTool(store).execute(args("我的邮箱是 work@example.com", "fact"))
        assertTrue(r.ok)
        assertEquals("memory_written", r.code)
        assertTrue("无关内容不该出现钉住提示：${r.message}", r.message.indexOf("钉住") < 0)
    }

    @Test
    fun `取代普通旧条目的回执也带上钉住冲突`() = runBlocking {
        val store = MemoryStore(tmp.newFolder())
        val pinned = store.add("住在北京市朝阳区", kind = "fact")
        store.setPinned(pinned.id, true)
        store.add("住在北京市朝阳区望京街道", kind = "fact")

        val r = MemoryWriteTool(store).execute(args("住在北京市朝阳区望京街道望京SOHO", "fact"))
        assertTrue("应写入成功：${r.message}", r.ok)
        assertEquals("memory_superseded", r.code)
        assertTrue("取代旧版的同时也要提醒撞上了钉住的那条：${r.message}", r.message.indexOf("永远别忘") >= 0)
        assertTrue("钉住的仍生效", store.snapshot().first { it.id == pinned.id }.isActive)
    }
}
