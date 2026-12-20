package com.beichen.polaris.ui

import com.beichen.polaris.core.undo.PendingUndoBook
import com.beichen.polaris.core.undo.UndoPersistence
import com.beichen.polaris.core.undo.UndoRecord
import com.beichen.polaris.core.undo.UndoTake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨会话撤销的接线层（§11.21.3 未做项 ③）：记录簿 → 窗口 → 界面。
 *
 * 判定在 `core/undo/PendingUndo`，存根在 `PendingUndoBook`，都有各自的测试。这里只守
 * 「接得对不对」：重启后按钮真的回来没有、切会话真的收起没有、撤完之后磁盘上的记录
 * 真的清干净没有。三条错了都不报错——只是下一次启动多一颗按不出结果的按钮。
 */
class ChatUndoResumeTest {

    private var now = 1_700_000_000_000L
    private var conv = "c1"
    private val restored = ArrayList<String>()

    private class MemStore : UndoPersistence {
        var record: UndoRecord? = null
        var clears = 0
        override fun load(): UndoRecord? = record
        override fun save(record: UndoRecord) {
            this.record = record
        }

        override fun clear() {
            record = null
            clears++
        }
    }

    private fun facade(store: UndoPersistence, ok: Boolean = true) = ChatUndoFacade(
        restore = { id -> restored += id; ok },
        now = { now },
        book = PendingUndoBook(
            store = store,
            now = { now },
            conversation = { conv },
            backupExists = { true }
        )
    )

    @Test
    fun `进程重启后气泡回来 且剩余秒数没重置`() {
        val s = MemStore()
        facade(s).record("write_file", "notes/a.txt", "b1")
        assertEquals("b1", s.record?.backupId)

        now += 3_000
        val again = facade(s) // 新实例 = 新进程
        again.sync()

        val o = again.offer.value
        assertNotNull("重启之后那颗按钮必须回来", o)
        assertEquals("写入 notes/a.txt", o!!.label)
        assertEquals("剩余 12 秒，不是又给 15 秒", 12_000L, o.remainingMs(now))
    }

    @Test
    fun `恢复之后按下撤销 真的回滚并清掉磁盘记录`() {
        val s = MemStore()
        facade(s).record("write_file", "notes/a.txt", "b1")
        now += 2_000
        val again = facade(s)
        again.sync()

        assertEquals(UndoTake.Undone("写入 notes/a.txt"), again.take())
        assertEquals(listOf("b1"), restored)
        assertNull("撤完还留着记录，下次启动会复活一颗按钮", s.record)
        assertNull(again.offer.value)
    }

    @Test
    fun `恢复之后点不用 也清掉磁盘记录`() {
        val s = MemStore()
        facade(s).record("write_file", "a.txt", "b1")
        val again = facade(s)
        again.sync()
        again.dismiss()
        assertNull(s.record)
    }

    @Test
    fun `新回合开始清掉跨会话记录`() {
        val s = MemStore()
        facade(s).record("write_file", "a.txt", "b1")
        val again = facade(s)
        again.sync()
        again.beginTurn()
        assertNull("上一回合的窗口不许在新任务里复活", s.record)
        assertNull(again.offer.value)
    }

    @Test
    fun `过期之后不再显示 并把记录清掉`() {
        val s = MemStore()
        facade(s).record("write_file", "a.txt", "b1")
        now += 15_000
        val again = facade(s)
        again.sync()
        assertNull(again.offer.value)
        assertNull(s.record)
    }

    @Test
    fun `切到别的会话时收起 切回来还剩几秒就还能撤几秒`() {
        val s = MemStore()
        facade(s).record("write_file", "a.txt", "b1")
        now += 4_000

        conv = "c2"
        val other = facade(s)
        other.sync()
        assertNull("不属于当前会话的按钮不能显示", other.offer.value)
        assertNotNull("但记录要留着，切回来还能用", s.record)

        conv = "c1"
        other.sync()
        assertNotNull(other.offer.value)
        assertEquals(11_000L, other.offer.value!!.remainingMs(now))
    }

    @Test
    fun `已有气泡时切会话也收起`() {
        val f = facade(MemStore())
        f.record("write_file", "a.txt", "b1")
        assertNotNull(f.offer.value)

        conv = "c2"
        f.sync()
        assertNull(f.offer.value)

        conv = "c1"
        f.sync()
        assertNotNull(f.offer.value)
    }

    @Test
    fun `恢复之后又写一次 补充说明不许说成本回合的`() {
        val s = MemStore()
        facade(s).record("write_file", "a.txt", "b1")
        now += 2_000
        val again = facade(s)
        again.sync()

        again.record("edit_file", "b.txt", "b2")
        val extra = again.extra.value
        assertNotNull(extra)
        assertTrue("要说清之前还有一份没撤：$extra", extra!!.contains("之前"))
        assertFalse("恢复的那份不是本回合的，不能说成「本回合还改了」", extra.contains("本回合"))
    }

    @Test
    fun `恢复的窗口过期之后再写 不许再提「之前还有一次」`() {
        // 过期 = 用户默认接受。这时再写一次，补充说明里提「之前的 1 次未撤」只是噪音，
        // 而用户会去找一个他早就认可了的改动。
        val s = MemStore()
        facade(s).record("write_file", "a.txt", "b1")
        val again = facade(s)
        again.sync()
        assertNotNull(again.offer.value)

        now += 15_000
        again.record("edit_file", "b.txt", "b2")
        assertNull("过期的那一份不该再被提起", again.extra.value)
    }

    @Test
    fun `恢复出来的窗口撤销失败 同一个文件下次仍会补问`() {
        val s = MemStore()
        facade(s).record("write_file", "notes/a.txt", "b1")
        now += 2_000

        // 新进程：从磁盘恢复出那颗按钮，用户按下去却失败（备份/内容对不上）
        val again = facade(s, ok = false)
        again.sync()
        assertTrue(again.take() is UndoTake.Failed)
        assertNotNull(
            "恢复窗口的失败也要留下「哪个文件没退回去」——路径在记录里",
            again.askNote("write_file", "notes/a.txt")
        )
        assertNull("别的文件不补问", again.askNote("write_file", "notes/b.txt"))
    }

    @Test
    fun `旧记录没有路径 恢复窗口失败也不补问 不拿文案反推`() {
        val s = MemStore()
        // 升级前写下的记录：有 label「写入 notes/a.txt」，但没有 path 行
        s.record = UndoRecord("b1", "写入 notes/a.txt", now, now + 15_000L, "c1")
        val again = facade(s, ok = false)
        again.sync()
        assertTrue(again.take() is UndoTake.Failed)
        assertNull(
            "只有一句给人看的话，不能拿它当路径去补问",
            again.askNote("write_file", "notes/a.txt")
        )
    }

    @Test
    fun `没有存根时行为与以前一致`() {
        val f = ChatUndoFacade(restore = { true }, now = { now })
        f.record("write_file", "a.txt", "b1")
        assertNotNull(f.offer.value)
        f.sync()
        assertNotNull(f.offer.value)
    }
}
