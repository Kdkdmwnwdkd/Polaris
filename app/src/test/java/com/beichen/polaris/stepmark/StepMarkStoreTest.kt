package com.beichen.polaris.stepmark

import com.beichen.polaris.core.agent.StepMark
import com.beichen.polaris.memory.MemoryStore
import com.beichen.polaris.ui.StepMarkActions
import com.beichen.polaris.ui.StepMarkCard
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 「标注入库」的应用层接线（§11.19.2 ③）。
 *
 * 这一层只测接线，但接线错了同样是安静的：标注写到了别的文件、记忆库没有那一条、
 * 审批卡查的键与写的键不是同一把——每一种都表现为「点了没反应」，代码一行不报错。
 */
class StepMarkStoreTest {

    private val dir: File = Files.createTempDirectory("stepmark-store").toFile()

    @After
    fun tearDown() {
        StepMarkStore.reset()
        dir.deleteRecursively()
    }

    @Test
    fun `同一个目录拿到同一个账本`() {
        assertSame(StepMarkStore.of(dir), StepMarkStore.of(dir))
    }

    @Test
    fun `标注落盘到 filesStepMark 下，重开还在`() {
        val key = "ui_tap#确认"
        assertTrue(StepMarkActions.mark(dir, key, MemoryStore(File(dir, "memory"))))
        assertTrue(File(dir, "stepmark/marks.json").exists())
        StepMarkStore.reset()
        val note = StepMarkStore.of(dir).latestAt(key)
        assertNotNull(note)
        assertEquals(1, note!!.hits)
    }

    @Test
    fun `第一次标注写一条负知识记忆，重复标同一步不重复写记忆`() {
        val memory = MemoryStore(File(dir, "memory"))
        val key = "ui_tap#确认"
        assertTrue(StepMarkActions.mark(dir, key, memory))
        val first = memory.activeContents().filter { it.contains("不该这么做") }
        assertEquals("应写一条负知识", 1, first.size)
        assertTrue("负知识应说清动作：${first.first()}", "点了「确认」" in first.first())

        assertTrue(StepMarkActions.mark(dir, key, memory))
        val second = memory.activeContents().filter { it.contains("不该这么做") }
        assertEquals("重复标只累加次数，不再写记忆", 1, second.size)
        assertEquals(2, StepMarkStore.of(dir).latestAt(key)!!.hits)
    }

    @Test
    fun `非法键不写账本也不写记忆`() {
        val memory = MemoryStore(File(dir, "memory"))
        assertFalse(StepMarkActions.mark(dir, "", memory))
        assertFalse(StepMarkActions.mark(dir, "not-a-key", memory))
        assertEquals(0, StepMarkStore.of(dir).size())
        assertTrue(memory.activeContents().none { it.contains("不该这么做") })
    }

    @Test
    fun `审批卡那一行按同一把键查到标注，没标过为空串`() {
        val args = JsonObject(mapOf("text" to JsonPrimitive("确认")))
        assertEquals("", StepMarkCard.lineFor(dir, "ui_tap", args))
        StepMarkActions.mark(dir, StepMark.keyOf("ui_tap", args.toString())!!, MemoryStore(File(dir, "memory")))
        val line = StepMarkCard.lineFor(dir, "ui_tap", args)
        assertTrue("应带提醒：$line", StepMark.NOTE in line)
        assertTrue("应声明仍由用户决定：$line", "仍由你决定" in line)
    }
}
