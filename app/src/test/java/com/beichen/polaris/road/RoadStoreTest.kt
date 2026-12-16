package com.beichen.polaris.road

import com.beichen.polaris.core.agent.Road
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 「路口预警」的应用层接线（§11.19.2 ①）。
 *
 * 单例坏了是安静的：主循环写进一份账、页面读另一份（永远空）；或页面点了「清掉」，
 * 主循环下一次记失败把旧表整份写回（清了没用）。
 */
class RoadStoreTest {

    private val dir: File = Files.createTempDirectory("road-store").toFile()

    @After
    fun tearDown() {
        RoadStore.reset()
        dir.deleteRecursively()
    }

    @Test
    fun `同一个目录拿到同一个账本`() {
        assertSame(RoadStore.of(dir), RoadStore.of(dir))
    }

    @Test
    fun `落盘到 filesRoad 下，重开还在`() {
        val book = RoadStore.of(dir)
        for (i in 1..3) {
            book.record("t$i", "refund", "com.tencent.mm", 2, "ui_tap", "click_not_found", at = 1000L + i)
        }
        assertTrue("应写 road/roads.json", File(dir, "road/roads.json").exists())
        RoadStore.reset()
        val reopened = RoadStore.of(dir)
        assertEquals(1, reopened.size())
        assertNotNull("重开后应能查预警", reopened.warn("refund", "com.tencent.mm", 2, at = 2000L))
    }

    @Test
    fun `清空走单例，之后重开不复活`() {
        val book = RoadStore.of(dir)
        book.record("t1", "pay", "com.tencent.mm", 0, "ui_tap", "exception", at = 1000L)
        book.clear()
        assertEquals(0, book.size())
        RoadStore.reset()
        assertEquals("清了不该被旧表写回", 0, RoadStore.of(dir).size())
    }

    @Test
    fun `不同目录各自一份`() {
        val other = Files.createTempDirectory("road-store-other").toFile()
        try {
            RoadStore.of(dir).record("t1", "delete", "com.a.app", 1, "ui_tap", "exception", at = 1000L)
            assertEquals(1, RoadStore.of(dir).size())
            assertEquals(0, RoadStore.of(other).size())
        } finally {
            RoadStore.reset()
            other.deleteRecursively()
        }
    }

    @Test
    fun `文件位置与保留期常量一致`() {
        val book = RoadStore.of(dir)
        for (i in 1..3) {
            book.record("t$i", "install", "com.b.app", 0, "ui_tap", "exception", at = 1000L)
        }
        val file = File(dir, "road/roads.json")
        assertTrue(file.exists())
        assertTrue(
            "文件里应带任务类",
            Road.decode(file.readText()).single().task == "install"
        )
        assertEquals(3, Road.WARN_TURNS)
    }
}
