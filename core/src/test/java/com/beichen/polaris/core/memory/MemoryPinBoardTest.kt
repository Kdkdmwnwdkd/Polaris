package com.beichen.polaris.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.6 未做项：按钉住状态筛选 + 批量多选（纯函数）。
 *
 * 守的是四件「不报错、只是改错对象或读成空白」的事：
 *  1. 没钉住的条目时仍给出「永远别忘」chip → 点进去一片空白，用户以为记忆丢了；
 *  2. 刚解钉最后一条后筛选值不收敛 → 同上，列表空成一片；
 *  3. 选择集里留着不可见的 id → 批量解钉连屏幕外那条一起改了；
 *  4. 一条都没变 / 有已不在的条目时不出声 → 用户以为点了没反应，反复点。
 */
class MemoryPinBoardTest {

    private data class Row(val id: String, val pinned: Boolean)

    private val rows = listOf(
        Row("a", pinned = true),
        Row("b", pinned = false),
        Row("c", pinned = true)
    )

    private val isPinned: (Row) -> Boolean = { it.pinned }

    @Test
    fun `全部筛选原样返回，不动列表`() {
        val kept = MemoryPinBoard.keep(rows, MemoryPinBoard.Filter.ALL, isPinned)
        assertTrue("ALL 应原样返回同一个列表", kept === rows)
    }

    @Test
    fun `已钉筛选只留钉住，未钉筛选只留未钉`() {
        assertEquals(
            listOf("a", "c"),
            MemoryPinBoard.keep(rows, MemoryPinBoard.Filter.PINNED, isPinned).map { it.id }
        )
        assertEquals(
            listOf("b"),
            MemoryPinBoard.keep(rows, MemoryPinBoard.Filter.UNPINNED, isPinned).map { it.id }
        )
    }

    @Test
    fun `没有钉住条目时不提供已钉筛选，未钉筛选仍提供`() {
        val none = listOf(Row("x", pinned = false), Row("y", pinned = false))
        assertTrue("全部永远可用", MemoryPinBoard.offers(MemoryPinBoard.Filter.ALL, none, isPinned))
        assertFalse("一条都没钉着不给「永远别忘」", MemoryPinBoard.offers(MemoryPinBoard.Filter.PINNED, none, isPinned))
        assertTrue("有未钉着的就提供「未钉住」", MemoryPinBoard.offers(MemoryPinBoard.Filter.UNPINNED, none, isPinned))
    }

    @Test
    fun `全部钉着时不提供未钉筛选`() {
        val all = listOf(Row("x", pinned = true))
        assertTrue(MemoryPinBoard.offers(MemoryPinBoard.Filter.PINNED, all, isPinned))
        assertFalse("全钉着时点「未钉住」是空页", MemoryPinBoard.offers(MemoryPinBoard.Filter.UNPINNED, all, isPinned))
    }

    @Test
    fun `空列表只有全部可用`() {
        assertTrue(MemoryPinBoard.offers(MemoryPinBoard.Filter.ALL, emptyList<Row>(), isPinned))
        assertFalse(MemoryPinBoard.offers(MemoryPinBoard.Filter.PINNED, emptyList<Row>(), isPinned))
        assertFalse(MemoryPinBoard.offers(MemoryPinBoard.Filter.UNPINNED, emptyList<Row>(), isPinned))
    }

    @Test
    fun `筛选失效时收敛回全部`() {
        // 用户停在「永远别忘」，把最后一条解钉了：不收敛就是一片空白
        val afterUnpin = listOf(Row("a", pinned = false))
        assertEquals(
            "没有钉住条目了，筛选必须回全部",
            MemoryPinBoard.Filter.ALL,
            MemoryPinBoard.resolve(MemoryPinBoard.Filter.PINNED, afterUnpin, isPinned)
        )
        // 筛选仍成立时保持原值
        assertEquals(
            MemoryPinBoard.Filter.PINNED,
            MemoryPinBoard.resolve(MemoryPinBoard.Filter.PINNED, rows, isPinned)
        )
        assertEquals(
            "空库也回全部",
            MemoryPinBoard.Filter.ALL,
            MemoryPinBoard.resolve(MemoryPinBoard.Filter.UNPINNED, emptyList<Row>(), isPinned)
        )
    }

    @Test
    fun `toggle 勾选与取消勾选`() {
        val one = MemoryPinBoard.toggle(emptySet(), "a")
        assertEquals(setOf("a"), one)
        val two = MemoryPinBoard.toggle(one, "b")
        assertEquals(setOf("a", "b"), two)
        assertEquals("再点一次取消", setOf("b"), MemoryPinBoard.toggle(two, "a"))
    }

    @Test
    fun `prune 去掉当前看不见的 id`() {
        val selected = setOf("a", "gone", "c")
        assertEquals(
            "屏幕外的 gone 不能被批量操作改到",
            setOf("a", "c"),
            MemoryPinBoard.prune(selected, listOf("a", "b", "c"))
        )
        assertTrue("空选择保持空", MemoryPinBoard.prune(emptySet(), listOf("a")).isEmpty())
    }

    @Test
    fun `selectAll 选中当前可见全部`() {
        assertEquals(setOf("a", "b", "c"), MemoryPinBoard.selectAll(listOf("a", "b", "c")))
        assertTrue("空列表全选为空", MemoryPinBoard.selectAll(emptyList()).isEmpty())
    }

    @Test
    fun `note 说清改了几条与本来就那样的`() {
        assertEquals("已钉住 2 条", MemoryPinBoard.note(true, 2, 0, 0))
        assertEquals("已钉住 2 条（另有 1 条本来就钉着）", MemoryPinBoard.note(true, 2, 1, 0))
        assertEquals("已钉住 2 条；另有 1 条已经不在了", MemoryPinBoard.note(true, 2, 0, 1))
        assertEquals(
            "已钉住 2 条（另有 1 条本来就钉着）；另有 1 条已经不在了",
            MemoryPinBoard.note(true, 2, 1, 1)
        )
    }

    @Test
    fun `一条都没变时也出声`() {
        val msg = MemoryPinBoard.note(true, 0, 3, 0)
        assertEquals("这 3 条本来就钉着", msg)
        assertEquals("不能返回空串（用户会以为点了没反应）", true, msg.isNotEmpty())
    }

    @Test
    fun `取消钉住用另一套措辞`() {
        assertEquals("已取消钉住 2 条", MemoryPinBoard.note(false, 2, 0, 0))
        assertEquals("这 2 条本来就没钉住", MemoryPinBoard.note(false, 0, 2, 0))
        assertEquals(
            "已取消钉住 2 条（另有 1 条本来就没钉住）",
            MemoryPinBoard.note(false, 2, 1, 0)
        )
    }

    @Test
    fun `无事可说返回空串`() {
        assertEquals("", MemoryPinBoard.note(true, 0, 0, 0))
        assertEquals("", MemoryPinBoard.note(false, 0, 0, 0))
    }
}
