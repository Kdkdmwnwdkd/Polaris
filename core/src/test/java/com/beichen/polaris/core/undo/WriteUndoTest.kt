package com.beichen.polaris.core.undo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话页撤销气泡的判定与措辞（总表 §11.21.3 未做项 ①）。
 *
 * 这一组守的是**气泡会不会把人带错**，不是「有没有气泡」：
 *
 * - 没副本还给按钮 → 按下去撤不回来，比不给更坏；
 * - 不认识的工具也开窗 → 撤的可能不是文件，用户以为撤了；
 * - 多文件只说「可撤」不说「只这一份」→ 用户以为三个文件全回去了；
 * - 失败说「撤销失败」→ 等于没说，用户还得自己去翻文件确认是哪一版。
 */
class WriteUndoTest {

    // ---- 认不认这个工具 ---------------------------------------------------

    @Test
    fun `只认两个写工具`() {
        assertEquals(WriteUndo.ACTION_WRITE, WriteUndo.action("write_file"))
        assertEquals(WriteUndo.ACTION_EDIT, WriteUndo.action("edit_file"))
        assertNull("ui_tap 不写文件，不该给撤销气泡", WriteUndo.action("ui_tap"))
        assertNull("shell_run 可能写文件，但它不在这一格的射程内", WriteUndo.action("shell_run"))
    }

    @Test
    fun `不认识的工具即使有副本也不给气泡`() {
        assertFalse(
            "猜错的代价是按了撤销却撤错对象",
            WriteUndo.canOffer("future_writer", "b1")
        )
    }

    @Test
    fun `没留到副本不给气泡`() {
        assertFalse(WriteUndo.canOffer("write_file", null))
        assertFalse("空白 id 与 null 同义", WriteUndo.canOffer("write_file", "   "))
    }

    @Test
    fun `留到副本就给`() {
        assertTrue(WriteUndo.canOffer("write_file", "b1"))
        assertTrue(WriteUndo.canOffer("edit_file", "b9"))
    }

    // ---- 文案 -------------------------------------------------------------

    @Test
    fun `写入与改动说不同的动词`() {
        assertEquals("写入 notes/a.txt", WriteUndo.label("write_file", "notes/a.txt"))
        assertEquals("改动 notes/a.txt", WriteUndo.label("edit_file", "notes/a.txt"))
    }

    @Test
    fun `路径为空时只给动词，不留悬空空格`() {
        assertEquals("写入", WriteUndo.label("write_file", ""))
        assertEquals("写入", WriteUndo.label("write_file", "   "))
        assertFalse(
            "「写入 」读起来像被截断了，用户会以为是显示 bug",
            WriteUndo.label("write_file", "").endsWith(" ")
        )
    }

    @Test
    fun `反斜杠与重复斜杠归一`() {
        assertEquals("写入 notes/a.txt", WriteUndo.label("write_file", "notes\\a.txt"))
        assertEquals("写入 notes/a.txt", WriteUndo.label("write_file", "notes//a.txt"))
    }

    @Test
    fun `当前目录前缀去掉`() {
        assertEquals("写入 a.txt", WriteUndo.label("write_file", "./a.txt"))
        assertEquals("写入 a.txt", WriteUndo.label("write_file", "././a.txt"))
    }

    @Test
    fun `绝对路径只留末两段`() {
        val shown = WriteUndo.shortPath("/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt")
        assertEquals(
            "工作区真实路径会把文件名挤出屏幕，也把内部目录摊给用户看",
            "…/notes/a.txt",
            shown
        )
    }

    @Test
    fun `盘符式绝对路径同样处理`() {
        assertEquals("…/notes/a.txt", WriteUndo.shortPath("C:/Users/me/notes/a.txt"))
    }

    @Test
    fun `超长路径保留尾部`() {
        val long = "verylongdirectoryname/" + "x".repeat(60) + "/final-report.md"
        val shown = WriteUndo.shortPath(long)
        assertTrue("要以省略号开头", shown.startsWith("…"))
        assertTrue("文件名必须留着", shown.endsWith("final-report.md"))
        assertTrue("长度受控", shown.length <= 49)
    }

    // ---- 多文件与失败 -----------------------------------------------------

    @Test
    fun `只有一份时不多话`() {
        assertNull(WriteUndo.note(0))
        assertNull(WriteUndo.note(1))
    }

    @Test
    fun `多于一份必须说只撤这一份`() {
        val two = WriteUndo.note(2)
        assertTrue("要报还剩几个", two!!.contains("1 个文件"))
        assertTrue("要说清只撤一份", two.contains("只撤这一份"))
        assertTrue("要指出剩下的去哪儿退", two.contains("自动备份"))
        assertTrue("三份时数字要跟着变", WriteUndo.note(3)!!.contains("2 个文件"))
    }

    @Test
    fun `失败要说现在是什么状态`() {
        val msg = WriteUndo.failure("写入 a.txt")
        assertTrue("要点名是哪个文件", msg.contains("写入 a.txt"))
        assertTrue("要说清新状态", msg.contains("仍是改过之后的样子"))
        assertFalse("「撤销失败」四个字等于没说", msg.contains("撤销失败"))
    }

    @Test
    fun `路径里的敏感词不影响判定`() {
        // 判定只看工具与副本，不看路径——文件叫「支付记录.txt」不该被黑名单误伤。
        assertTrue(WriteUndo.canOffer("write_file", "b1"))
        assertEquals("写入 支付记录.txt", WriteUndo.label("write_file", "支付记录.txt"))
    }
}
