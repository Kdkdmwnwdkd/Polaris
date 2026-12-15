package com.beichen.polaris.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    // ---- §11.21.6 未做项：钉住条目与冲突的提示 ----------------------------------

    @Test
    fun `新事实与钉住的冲突时 Added 带上对方`() {
        val s = MemoryStore(newDir())
        val old = s.add("住在北京市朝阳区", kind = "fact")
        assertTrue(s.setPinned(old.id, true))

        val outcome = s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
        assertTrue("应为 Added（钉住的不许被取代）", outcome is AddOutcome.Added)
        assertEquals(
            "回执要指出撞上的是哪条钉住的记忆",
            old.id,
            (outcome as AddOutcome.Added).pinnedConflict?.id
        )
        assertTrue("钉住的仍然生效", s.snapshot().first { it.id == old.id }.isActive)
    }

    @Test
    fun `没有冲突时 pinnedConflict 为空`() {
        val s = MemoryStore(newDir())
        val old = s.add("住在北京市朝阳区", kind = "fact")
        s.setPinned(old.id, true)

        val outcome = s.addDetailed("我的邮箱是 work@example.com", kind = "fact")
        assertTrue(outcome is AddOutcome.Added)
        assertNull("无关内容不该报冲突", (outcome as AddOutcome.Added).pinnedConflict)
    }

    @Test
    fun `解钉之后不再报钉住冲突`() {
        val s = MemoryStore(newDir())
        val old = s.add("住在北京市朝阳区", kind = "fact")
        s.setPinned(old.id, true)
        s.setPinned(old.id, false)

        val outcome = s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
        assertTrue(outcome is AddOutcome.Superseded)
        assertNull("已经解钉，不该再报钉住冲突", (outcome as AddOutcome.Superseded).pinnedConflict)
    }

    @Test
    fun `钉住的是细化版、新写的是粗说法也能识别`() {
        val s = MemoryStore(newDir())
        val old = s.add("工作日七点起床，周末八点起床", kind = "fact")
        s.setPinned(old.id, true)

        val outcome = s.addDetailed("每天七点起床", kind = "fact")
        assertTrue(outcome is AddOutcome.Added)
        assertEquals(
            "反向（细化的旧条被粗新说法撞上）也要提醒",
            old.id,
            (outcome as AddOutcome.Added).pinnedConflict?.id
        )
    }

    @Test
    fun `conflictsOfPinned 列出冲突条目，解钉后清空`() {
        val s = MemoryStore(newDir())
        val old = s.add("住在北京市朝阳区", kind = "fact")
        s.setPinned(old.id, true)
        val outcome = s.addDetailed("住在北京市朝阳区望京街道", kind = "fact") as AddOutcome.Added
        val fresh = outcome.item

        assertEquals(
            "详情卡要能看到冲突的对方",
            listOf(fresh.id),
            s.conflictsOfPinned(old.id).map { it.id }
        )
        assertTrue("非钉住条目没有冲突提示", s.conflictsOfPinned(fresh.id).isEmpty())
        assertTrue("不存在的 id 返回空", s.conflictsOfPinned("no-such-id").isEmpty())

        s.setPinned(old.id, false)
        assertTrue("解钉后不该再有这条提示", s.conflictsOfPinned(old.id).isEmpty())
    }

    @Test
    fun `事件不参与钉住冲突提示`() {
        val s = MemoryStore(newDir())
        val old = s.add("用户请求：打开设置｜结果：已打开", kind = "event", pinned = true)
        val outcome = s.addDetailed("用户请求：打开设置｜结果：打开失败，重试后成功", kind = "event")
        assertTrue(outcome is AddOutcome.Added)
        assertNull("两次事件是两件事，不算冲突", outcome.pinnedConflict)
    }

    @Test
    fun `不同 kind 的同话不算钉住冲突`() {
        val s = MemoryStore(newDir())
        val old = s.add("每天早上七点起床", kind = "fact")
        s.setPinned(old.id, true)
        val outcome = s.addDetailed("每天早上七点起床开始学习", kind = "preference")
        assertTrue(outcome is AddOutcome.Added)
        assertNull("跨 kind 是分类调整，不是同一事实的冲突", outcome.pinnedConflict)
        assertTrue("详情卡也不该把跨 kind 的那条列为冲突", s.conflictsOfPinned(old.id).isEmpty())
    }

    // ---- §11.21.6 未做项：批量钉住 / 解钉 ----------------------------------------

    @Test
    fun `批量钉住一次落盘，重开仍钉着且同批时间戳一致`() {
        val dir = newDir()
        val s = MemoryStore(dir)
        val a = s.add("每天七点起床", kind = "fact")
        val b = s.add("喜欢喝美式", kind = "preference")
        val c = s.add("身份证在书房抽屉", kind = "fact")

        val r = s.setPinnedBulk(listOf(a.id, b.id, c.id), true)
        assertEquals("三条都该改", 3, r.changed)
        assertEquals("没有已是目标的", 0, r.unchanged)
        assertEquals("没有缺失的", 0, r.missing)

        val after = s.snapshot().filter { it.id in setOf(a.id, b.id, c.id) }
        assertTrue("内存里都钉上", after.all { it.pinned })
        assertEquals("同一次批量必须共用一个时间戳", 1, after.map { it.updatedAt }.toSet().size)

        val reopened = MemoryStore(dir)
        val back = reopened.snapshot().filter { it.id in setOf(a.id, b.id, c.id) }
        assertEquals("重开之后三条都在", 3, back.size)
        assertTrue("落盘后重开仍全钉着", back.all { it.pinned })
    }

    @Test
    fun `批量钉住去重并如实报缺失`() {
        val s = MemoryStore(newDir())
        val a = s.add("每天七点起床", kind = "fact")
        val b = s.add("喜欢喝美式", kind = "preference")

        val r = s.setPinnedBulk(listOf(a.id, a.id, b.id, "no-such-id"), true)
        assertEquals("重复 id 不该算两条", 2, r.changed)
        assertEquals("缺失的照实报", 1, r.missing)
        assertEquals("未变的为零", 0, r.unchanged)
        assertTrue("库里不存在的不能装成功", s.snapshot().none { it.id == "no-such-id" })
    }

    @Test
    fun `批量钉住已钉着的不改更新时间`() {
        val s = MemoryStore(newDir())
        val a = s.add("每天七点起床", kind = "fact")
        val b = s.add("喜欢喝美式", kind = "preference")
        assertTrue(s.setPinned(a.id, true))
        val before = s.snapshot().first { it.id == a.id }.updatedAt
        Thread.sleep(5)

        val r = s.setPinnedBulk(listOf(a.id, b.id), true)
        assertEquals("只改真正没钉的那条", 1, r.changed)
        assertEquals("已经钉着的不算改动", 1, r.unchanged)
        assertEquals(
            "已钉着的不能因为批量操作跳到列表最前",
            before,
            s.snapshot().first { it.id == a.id }.updatedAt
        )
        assertTrue("b 应该钉上", s.snapshot().first { it.id == b.id }.pinned)
    }

    @Test
    fun `批量解钉把条目恢复成普通记忆`() {
        val dir = newDir()
        val s = MemoryStore(dir)
        val a = s.add("每天七点起床", kind = "fact")
        val b = s.add("喜欢喝美式", kind = "preference")
        s.setPinnedBulk(listOf(a.id, b.id), true)

        val r = s.setPinnedBulk(listOf(a.id, b.id), false)
        assertEquals("两条都解钉", 2, r.changed)
        val reopened = MemoryStore(dir)
        assertTrue("落盘后重开都是未钉", reopened.snapshot().filter { it.id in setOf(a.id, b.id) }.none { it.pinned })
    }

    @Test
    fun `批量操作空集合不改动也不出错`() {
        val s = MemoryStore(newDir())
        val a = s.add("每天七点起床", kind = "fact")
        val r = s.setPinnedBulk(emptyList(), true)
        assertEquals(0, r.changed)
        assertEquals(0, r.unchanged)
        assertEquals(0, r.missing)
        assertFalse("库里的条目没被动过", s.snapshot().first { it.id == a.id }.pinned)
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
