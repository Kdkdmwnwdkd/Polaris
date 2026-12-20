package com.beichen.polaris.core.undo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨会话撤销的判定（§11.21.3 未做项 ③）。
 *
 * 这一层的坏法全是「不报错、只是把按钮画错」：重启后续了 15 秒、过期了还能按、
 * 备份被清还显示、改系统时间能复活旧窗口。每一条都对着一个具体断言。
 */
class PendingUndoTest {

    private val span = UndoWindow.DEFAULT_SPAN_MS
    private val t0 = 1_700_000_000_000L

    private fun rec(
        id: String = "1700000000000_1_a.txt",
        label: String = "写入 a.txt",
        opened: Long = t0,
        expires: Long = t0 + span,
        conv: String = "c1",
        path: String = ""
    ) = UndoRecord(id, label, opened, expires, conv, path)

    private fun judge(
        r: UndoRecord?,
        now: Long = t0 + 1_000L,
        conv: String? = "c1",
        exists: (String) -> Boolean = { true }
    ) = PendingUndo.judge(r, now, span, conv, exists)

    // —— 编码 ——

    @Test
    fun `往返之后五个字段一个不差`() {
        val r = rec(label = "改动 notes/周报.md")
        assertEquals(r, PendingUndo.decode(PendingUndo.encode(r)))
    }

    @Test
    fun `标签里的换行与反斜杠不会把记录拆成两行`() {
        // 反斜杠必须先转义：否则 "\\n" 会被还原成换行，记录从一行变两行，
        // decode 之后 label 只剩半截，按钮上写着半句话。
        val r = rec(label = "写入 dir\\name\n第二行=带等号")
        val back = PendingUndo.decode(PendingUndo.encode(r))
        assertEquals("写入 dir\\name\n第二行=带等号", back?.label)
    }

    @Test
    fun `path 跟着记录往返`() {
        val r = rec(path = "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt")
        val back = PendingUndo.decode(PendingUndo.encode(r))
        assertEquals(r, back)
        assertEquals(
            "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt",
            back?.path
        )
    }

    @Test
    fun `path 里的换行与反斜杠不会被拆成两行`() {
        val r = rec(path = "/tmp/dir\\name/a\nb.txt")
        assertEquals(r, PendingUndo.decode(PendingUndo.encode(r)))
    }

    @Test
    fun `旧记录没有 path 行也能读 路径为空`() {
        // 升级前写下的记录（15 秒窗口内重启）：仍要能恢复成按钮，只是不知道路径、不补问。
        val text = "v=1\nbackupId=b1\nlabel=写入 a.txt\nopenedAtMs=$t0\nexpiresAtMs=${t0 + span}\nconversationId=c1\n"
        val r = PendingUndo.decode(text)
        assertEquals("b1", r?.backupId)
        assertEquals("", r?.path)
    }

    @Test
    fun `空文本与坏版本都当没有`() {
        assertNull(PendingUndo.decode(""))
        assertNull(PendingUndo.decode("   "))
        assertNull(PendingUndo.decode("v=2\nbackupId=a\nlabel=b\nopenedAtMs=1\nexpiresAtMs=2\n"))
    }

    @Test
    fun `缺字段当没有`() {
        val text = "v=1\nbackupId=a\nlabel=b\nopenedAtMs=1\n"
        assertNull(PendingUndo.decode(text))
    }

    @Test
    fun `空 id 或空文案的记录不算数`() {
        val text = "v=1\nbackupId=\nlabel=b\nopenedAtMs=1\nexpiresAtMs=2\n"
        assertNull(PendingUndo.decode(text))
        val text2 = "v=1\nbackupId=a\nlabel=\nopenedAtMs=1\nexpiresAtMs=2\n"
        assertNull(PendingUndo.decode(text2))
    }

    // —— 窗口长度 ——

    @Test
    fun `记录不能把窗口改长`() {
        // 15 秒变 1 小时：手改一行记录就能让三天前那一版重新可撤。
        val r = rec(expires = t0 + 3_600_000L)
        assertEquals(UndoResume.Invalid, judge(r, now = t0 + 60_000L))
    }

    @Test
    fun `窗口为 0 或负数也不认`() {
        assertEquals(UndoResume.Invalid, judge(rec(expires = t0), now = t0))
        assertEquals(UndoResume.Invalid, judge(rec(expires = t0 - 1), now = t0))
    }

    // —— 时间 ——

    @Test
    fun `正好到截止时刻就算过期`() {
        assertEquals(UndoResume.Expired, judge(rec(), now = t0 + span))
    }

    @Test
    fun `差一毫秒仍然可撤`() {
        val v = judge(rec(), now = t0 + span - 1)
        assertTrue(v is UndoResume.Live)
    }

    @Test
    fun `恢复出来的 offer 用原来的时刻 不续十五秒`() {
        // 这一格的命门：恢复若按 now + span 重开，每次重启都白送一个完整窗口，
        // 三天前的写入会在某次启动后重新变成按钮。
        val now = t0 + 9_000L
        val v = judge(rec(), now = now)
        assertTrue(v is UndoResume.Live)
        val o = (v as UndoResume.Live).offer
        assertEquals(t0, o.openedAtMs)
        assertEquals(t0 + span, o.expiresAtMs)
        assertEquals(6_000L, o.remainingMs(now))
    }

    @Test
    fun `时钟回拨超过抖动就不信任`() {
        // 把系统时间往回拨几分钟，已过期的窗口会「复活」，而它指向的版本早已被覆盖。
        assertEquals(UndoResume.Untrusted, judge(rec(), now = t0 - 10_000L))
    }

    @Test
    fun `正常抖动仍然可撤`() {
        val v = judge(rec(), now = t0 - 1_000L)
        assertTrue(v is UndoResume.Live)
    }

    // —— 会话 ——

    @Test
    fun `别的会话只收起 不清记录`() {
        val r = rec(conv = "c1")
        assertEquals(UndoResume.OtherConversation, judge(r, conv = "c2"))
    }

    @Test
    fun `切到别的会话时不查备份`() {
        // 顺序即判据：会话不匹配先返回，避免切来切去时白跑一次磁盘 stat。
        var queried = false
        val v = judge(rec(conv = "c1"), conv = "c2", exists = { queried = true; true })
        assertEquals(UndoResume.OtherConversation, v)
        assertTrue(!queried)
    }

    @Test
    fun `过期优先于换会话`() {
        // 已过期的记录切回来也没用，先清掉，不留一条永远不再变成按钮的噪音。
        assertEquals(UndoResume.Expired, judge(rec(conv = "c1"), now = t0 + span, conv = "c2"))
    }

    // —— 备份 ——

    @Test
    fun `备份被清理就不显示`() {
        assertEquals(UndoResume.MissingBackup, judge(rec(), exists = { false }))
    }

    @Test
    fun `没有记录返回 None`() {
        assertEquals(UndoResume.None, judge(null))
    }

    @Test
    fun `空 id 的记录直接无效`() {
        assertEquals(UndoResume.Invalid, judge(rec(id = " ")))
    }
}
