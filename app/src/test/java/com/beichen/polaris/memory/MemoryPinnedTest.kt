package com.beichen.polaris.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * §11.21.6「标永远别忘」的判据。
 *
 * `pinned` 的语义在数据层已经存在很久（不进衰减、不被淘汰、冲突时不覆盖），
 * 但此前**只有写入那一刻能钉**——界面上没有任何入口把一条早就存在的记忆变成
 * 「永远别忘」。这一份守的是入口补上之后，语义没有被顺手改坏。
 *
 * 最容易写错的两处：
 *  1. 钉住把已失效的条目**复活**了（用户要的是「别再拿它回答」，不是「重新用它」）；
 *  2. 解钉之后仍然受保护（界面显示已取消，淘汰时却还是不动它——两种状态都对不上）。
 */
class MemoryPinnedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newDir(): File = tmp.newFolder()

    @Test
    fun `默认不钉，钉上之后读盘仍在`() {
        val dir = newDir()
        val s = MemoryStore(dir)
        val a = s.add("每天七点起床", kind = "fact")
        assertFalse("默认不钉", a.pinned)

        assertTrue("钉住应成功", s.setPinned(a.id, true))
        assertTrue("内存里要钉上", s.snapshot().first { it.id == a.id }.pinned)

        val reopened = MemoryStore(dir)
        assertTrue("落盘后重开仍钉着", reopened.snapshot().first { it.id == a.id }.pinned)
    }

    @Test
    fun `钉不存在的 id 返回 false 且条数不变`() {
        val s = MemoryStore(newDir())
        s.add("喜欢喝美式", kind = "preference")
        assertEquals(1, s.totalSize())

        assertFalse("不存在的 id 不能假装成功", s.setPinned("no-such-id", true))
        assertEquals("库不能变", 1, s.totalSize())
    }

    @Test
    fun `钉住的条目不被新事实取代`() {
        val s = MemoryStore(newDir())
        val old = s.add("住在北京市朝阳区", kind = "fact")
        assertTrue(s.setPinned(old.id, true))

        val outcome = s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
        assertTrue("应该是一条新记录，而不是取代", outcome is AddOutcome.Added)
        val before = s.snapshot().first { it.id == old.id }
        assertEquals("钉住的不能被标失效", 0L, before.invalidAt)
    }

    @Test
    fun `解钉之后新事实可以取代它`() {
        val s = MemoryStore(newDir())
        val old = s.add("住在北京市朝阳区", kind = "fact")
        assertTrue(s.setPinned(old.id, true))
        assertTrue(s.setPinned(old.id, false))

        val outcome = s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
        assertTrue("解钉后应能取代", outcome is AddOutcome.Superseded)
        val after = s.snapshot().first { it.id == old.id }
        assertTrue("旧的应被标失效", after.invalidAt > 0)
    }

    @Test
    fun `钉住不复活已失效的条目`() {
        val s = MemoryStore(newDir())
        val old = s.add("住在北京市朝阳区", kind = "fact")
        s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
        val invalid = s.snapshot().first { it.id == old.id }
        assertTrue("前置：应已失效", invalid.invalidAt > 0)

        assertTrue(s.setPinned(old.id, true))
        val after = s.snapshot().first { it.id == old.id }
        assertEquals("钉住不许复活", invalid.invalidAt, after.invalidAt)
        assertFalse("失效的条目仍不参与检索", after.isActive)
    }

    @Test
    fun `重复钉同一边界不改更新时间`() {
        val s = MemoryStore(newDir())
        val a = s.add("住在朝阳区", kind = "fact")
        assertTrue(s.setPinned(a.id, true))
        val t0 = s.snapshot().first { it.id == a.id }.updatedAt

        Thread.sleep(5)
        assertTrue(s.setPinned(a.id, true))
        val t1 = s.snapshot().first { it.id == a.id }.updatedAt
        assertEquals("点了两下不该让它跳到最前", t0, t1)
    }

    @Test
    fun `取消钉住会刷新更新时间，让改动可见`() {
        val s = MemoryStore(newDir())
        val a = s.add("住在朝阳区", kind = "fact")
        s.setPinned(a.id, true)
        val t0 = s.snapshot().first { it.id == a.id }.updatedAt

        Thread.sleep(5)
        assertTrue(s.setPinned(a.id, false))
        val after = s.snapshot().first { it.id == a.id }
        assertFalse(after.pinned)
        assertTrue("解钉是一次真实改动，应刷新时间", after.updatedAt > t0)
    }
}
