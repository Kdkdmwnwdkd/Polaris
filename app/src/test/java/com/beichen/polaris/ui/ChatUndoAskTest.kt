package com.beichen.polaris.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * §11.21.3 未做项 ④ 的接线层：撤销失败之后，下一次写同一个文件要「退化成事前问」。
 *
 * 判定在 `core/undo/UndoAsk`（那边有自己的测试）；这里守的是**facade 有没有把
 * 「哪个文件没退回去」记下来、问过有没有收口**。两条都不报错，只表现为
 * 「从来不多问一句」或「每步都问」——后者会让选了完全放权的用户以为档位坏了。
 */
class ChatUndoAskTest {

    private var now = 1_000_000L

    private fun facade(ok: Boolean) = ChatUndoFacade(restore = { ok }, now = { now })

    @Test
    fun `撤销失败之后，同一个文件会被问到`() {
        val f = facade(ok = false)
        f.record("write_file", "notes/a.txt", "b1")
        assertNull("失败之前没什么好问的", f.askNote("write_file", "notes/a.txt"))
        f.take()
        assertNotNull("现在欠用户一句", f.askNote("write_file", "notes/a.txt"))
        assertNull("别的文件不欠", f.askNote("write_file", "notes/b.txt"))
    }

    @Test
    fun `问过一次就收口`() {
        val f = facade(ok = false)
        f.record("write_file", "notes/a.txt", "b1")
        f.take()
        assertNotNull(f.askNote("write_file", "notes/a.txt"))
        f.acknowledgeFailed()
        assertNull("用户已经看到了，不能再问——否则完全放权变成每步都问", f.askNote("write_file", "notes/a.txt"))
    }

    @Test
    fun `撤销成功不欠这一句`() {
        val f = facade(ok = true)
        f.record("write_file", "notes/a.txt", "b1")
        f.take()
        assertNull("文件已经退回去了", f.askNote("write_file", "notes/a.txt"))
    }

    @Test
    fun `没留到副本的写入不留待办`() {
        val f = facade(ok = false)
        // 备份失败：窗口都没开，按不了撤销，也就不存在「撤销失败」。
        f.record("write_file", "notes/a.txt", null)
        f.take()
        assertNull(f.askNote("write_file", "notes/a.txt"))
    }

    @Test
    fun `路径归一后才配对`() {
        val f = facade(ok = false)
        f.record("write_file", "notes/a.txt", "b1")
        f.take()
        assertNotNull(
            "同一个文件换个写法仍是同一个",
            f.askNote("edit_file", "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt")
        )
        assertNull("不认识的工具不问", f.askNote("ui_tap", "notes/a.txt"))
    }

    @Test
    fun `新回合不清这条待办`() {
        val f = facade(ok = false)
        f.record("write_file", "notes/a.txt", "b1")
        f.take()
        // 撤销失败 → 用户回了句「那你继续」→ 新回合。他仍不知道文件是改过之后的版本。
        f.beginTurn()
        assertNotNull("跨回合仍要问一次", f.askNote("write_file", "notes/a.txt"))
    }
}
