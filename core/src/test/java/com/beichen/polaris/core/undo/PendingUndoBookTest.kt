package com.beichen.polaris.core.undo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨会话撤销的记录簿（§11.21.3 未做项 ③）。
 *
 * 与 [PendingUndoTest] 分工：那边验「一条记录该怎么判」，这边验「什么时候落盘、
 * 什么时候清、重启后还能不能读到同一份」。后者才是跨会话这件事的本体——
 * 判定再准，记录没写下去等于零；清理漏一处，已撤的窗口会在下次启动复活。
 */
class PendingUndoBookTest {

    private val span = UndoWindow.DEFAULT_SPAN_MS
    private val t0 = 1_700_000_000_000L

    private class MemStore : UndoPersistence {
        var record: UndoRecord? = null
        var loads = 0
        var clears = 0
        override fun load(): UndoRecord? {
            loads++
            return record
        }

        override fun save(record: UndoRecord) {
            this.record = record
        }

        override fun clear() {
            record = null
            clears++
        }
    }

    private fun book(
        store: UndoPersistence?,
        now: () -> Long = { t0 + 1_000L },
        conv: () -> String? = { "c1" },
        exists: (String) -> Boolean = { true }
    ) = PendingUndoBook(store, span, now, conv, exists)

    @Test
    fun `open 落盘 且窗口长度就是十五秒`() {
        val s = MemStore()
        val b = book(s)
        val r = b.open("b1", "写入 a.txt", t0)
        assertEquals(t0, r.openedAtMs)
        assertEquals(t0 + span, r.expiresAtMs)
        assertEquals("c1", r.conversationId)
        assertEquals(r, s.record)
    }

    @Test
    fun `open 用调用方给的时刻 不自己再取一次`() {
        // 两处各自取 now：跨一毫秒，内存窗口与磁盘记录就差 1ms。写法一旦松，
        // 后面每加一个字段都会再错一次。
        var calls = 0
        val b = book(MemStore(), now = { calls++; t0 + calls })
        val r = b.open("b1", "写入 a.txt", t0)
        assertEquals(t0, r.openedAtMs)
        assertEquals(0, calls)
    }

    @Test
    fun `clear 之后记录与磁盘一起清`() {
        val s = MemStore()
        val b = book(s)
        b.open("b1", "写入 a.txt", t0)
        b.clear()
        assertNull(b.current())
        assertNull(s.record)
    }

    @Test
    fun `进程重启后还能恢复 且时间不是新的`() {
        val s = MemStore()
        book(s).open("b1", "写入 a.txt", t0)

        // 新进程：同一个磁盘、新的记录簿
        val again = book(s, now = { t0 + 5_000L })
        val v = again.resume()
        assertTrue(v is UndoResume.Live)
        val o = (v as UndoResume.Live).offer
        assertEquals(t0, o.openedAtMs)
        assertEquals(t0 + span, o.expiresAtMs)
        assertEquals(10_000L, o.remainingMs(t0 + 5_000L))
    }

    @Test
    fun `过期之后恢复为空 并把记录清掉`() {
        val s = MemStore()
        book(s).open("b1", "写入 a.txt", t0)
        val again = book(s, now = { t0 + span })
        assertEquals(UndoResume.Expired, again.resume())
        assertNull(s.record)
        assertNull(again.current())
    }

    @Test
    fun `备份被清之后不恢复 也不留记录`() {
        val s = MemStore()
        book(s).open("b1", "写入 a.txt", t0)
        val again = book(s, now = { t0 + 1_000L }, exists = { false })
        assertEquals(UndoResume.MissingBackup, again.resume())
        assertNull(s.record)
    }

    @Test
    fun `别的会话不恢复 但记录留着`() {
        val s = MemStore()
        book(s).open("b1", "写入 a.txt", t0)
        var conv = "c2"
        val again = book(s, now = { t0 + 1_000L }, conv = { conv })
        assertEquals(UndoResume.OtherConversation, again.resume())
        assertEquals("b1", s.record?.backupId)

        // 切回来：还剩 14 秒，按钮必须回来
        conv = "c1"
        assertTrue(again.resume() is UndoResume.Live)
    }

    @Test
    fun `进程启动只读一次盘`() {
        val s = MemStore()
        book(s).open("b1", "写入 a.txt", t0)
        val again = book(s, now = { t0 + 1_000L })
        again.resume()
        again.resume()
        again.resume()
        assertEquals(1, s.loads)
    }

    @Test
    fun `清掉之后不会从磁盘复活`() {
        val s = MemStore()
        val b = book(s)
        b.open("b1", "写入 a.txt", t0)
        b.clear()
        // clear 把 store 也清空了；同一实例再 resume 不能把刚清掉的读回来
        assertEquals(UndoResume.None, b.resume())
        assertNull(s.record)
    }

    @Test
    fun `磁盘上的坏记录当没有 并且清掉`() {
        val s = MemStore()
        // 窗口被改成 1 小时
        s.record = UndoRecord("b1", "写入 a.txt", t0, t0 + 3_600_000L, "c1")
        val b = book(s, now = { t0 + 60_000L })
        assertEquals(UndoResume.Invalid, b.resume())
        assertNull(s.record)
    }

    @Test
    fun `open 把路径写进记录 重启后读得回来`() {
        val s = MemStore()
        val full = "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt"
        book(s).open("b1", "写入 notes/a.txt", t0, full)
        assertEquals(full, s.record?.path)

        val again = book(s, now = { t0 + 1_000L })
        assertTrue(again.resume() is UndoResume.Live)
        assertEquals("恢复窗口后要知道它写的是哪个文件", full, again.current()?.path)
    }

    @Test
    fun `不传路径时记录里的路径为空`() {
        val s = MemStore()
        book(s).open("b1", "写入 a.txt", t0)
        assertEquals("", s.record?.path)
    }

    @Test
    fun `没有存根时一切照旧`() {
        val b = book(null)
        assertEquals(UndoResume.None, b.resume())
        b.open("b1", "写入 a.txt", t0)
        assertEquals("b1", b.current()?.backupId)
        b.clear()
        assertNull(b.current())
    }
}
