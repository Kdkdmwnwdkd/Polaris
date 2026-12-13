package com.beichen.polaris.core.undo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.3 未做项 ④：撤销失败之后的「退化成事前问」（判定层）。
 *
 * 这一格最贵的错不是「不问」，而是**问错文件**：用户按了撤销、文件没退回去，
 * 下一句 agent 改的是另一个文件，界面却弹一句「上次撤销没成功」——用户会以为
 * 那个文件也坏了，跑去核对一个没问题的文件。所以判据的重点在路径判定。
 */
class UndoAskTest {

    @Test
    fun `没失败过就不问`() {
        assertFalse(UndoAsk.shouldAsk("write_file", "notes/a.txt", null))
        assertFalse(UndoAsk.shouldAsk("write_file", "notes/a.txt", " "))
    }

    @Test
    fun `失败之后改同一个文件要问`() {
        assertTrue(UndoAsk.shouldAsk("write_file", "notes/a.txt", "notes/a.txt"))
        // edit_file 也是覆盖同一份内容，同样要问。
        assertTrue(UndoAsk.shouldAsk("edit_file", "notes/a.txt", "notes/a.txt"))
    }

    @Test
    fun `失败之后改别的文件不问`() {
        assertFalse("改 b 与 a 那次没退回去无关", UndoAsk.shouldAsk("write_file", "notes/b.txt", "notes/a.txt"))
    }

    @Test
    fun `读工具与命令不算`() {
        // 只读同一个文件不会覆盖它，问一句只是噪音。
        assertFalse(UndoAsk.shouldAsk("read_file", "notes/a.txt", "notes/a.txt"))
        assertFalse(UndoAsk.shouldAsk("shell_run", "notes/a.txt", "notes/a.txt"))
        // 不认识的一律不问：猜错的代价是把「读」当成「写」去问。
        assertFalse(UndoAsk.shouldAsk("http_request", "notes/a.txt", "notes/a.txt"))
    }

    @Test
    fun `反斜杠与重复斜杠归一`() {
        assertTrue(UndoAsk.shouldAsk("write_file", "notes\\a.txt", "notes/a.txt"))
        assertTrue(UndoAsk.shouldAsk("write_file", "notes//a.txt", "notes/a.txt"))
        assertTrue(UndoAsk.shouldAsk("write_file", "./notes/a.txt", "notes/a.txt"))
    }

    @Test
    fun `点段折叠之后比较`() {
        assertTrue(
            "notes/../notes/a.txt 与 notes/a.txt 是同一个文件",
            UndoAsk.shouldAsk("write_file", "notes/../notes/a.txt", "notes/a.txt")
        )
        assertTrue(UndoAsk.shouldAsk("write_file", "notes/./a.txt", "notes/a.txt"))
    }

    @Test
    fun `绝对路径按段边界匹配相对路径`() {
        assertTrue(
            "工作区真实路径的尾巴就是相对路径",
            UndoAsk.shouldAsk(
                "write_file",
                "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt",
                "notes/a.txt"
            )
        )
        // 反向也要成立：上次记的是绝对路径，这次传了相对路径。
        assertTrue(
            UndoAsk.shouldAsk(
                "write_file",
                "notes/a.txt",
                "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt"
            )
        )
    }

    @Test
    fun `后缀匹配必须落在段边界上`() {
        // `…/mynotes/a.txt` 的尾巴是 `notes/a.txt`，但它不是同一个文件：
        // 直接 endsWith 会把 `mynotes/` 的末尾当成目录边界。
        assertFalse(
            "mynotes 与 notes 是两个目录",
            UndoAsk.shouldAsk("write_file", "/data/w/mynotes/a.txt", "notes/a.txt")
        )
    }

    @Test
    fun `不同目录的同名文件不算同一个`() {
        assertFalse(UndoAsk.shouldAsk("write_file", "draft/notes.txt", "final/notes.txt"))
        assertFalse(UndoAsk.shouldAsk("write_file", "/a/b/report.md", "/c/d/report.md"))
    }

    @Test
    fun `显示格式不参与判定`() {
        // shortPath 会把两者都压成 `…/x/notes.txt`——用显示值比较会把它们当成同一份，
        // 于是用户按下撤销失败后，agent 改的是另一个目录的文件，界面却提醒他「上次没退回去」。
        val deep = "/data/user/0/com.beichen.polaris/files/agent_workspace/x/notes.txt"
        val shallow = "/sdcard/x/notes.txt"
        assertEquals("显示上确实一样", WriteUndo.shortPath(deep), WriteUndo.shortPath(shallow))
        assertFalse("结构上不是同一个", UndoAsk.sameFile(deep, shallow))
        // 必须走真实入口再断言一次：只钉 sameFile 不钉 shouldAsk，判据会在入口处被绕开
        // （变异门禁 UA2 就是这样活的——底层对了，入口比的是显示值）。
        assertFalse("入口也不许把它们当成同一份", UndoAsk.shouldAsk("write_file", deep, shallow))
    }

    @Test
    fun `大小写不归一`() {
        // Android 文件系统区分大小写：把 A.txt 与 a.txt 当成同一份，等于漏掉一次真实的覆盖。
        assertFalse(UndoAsk.sameFile("notes/A.txt", "notes/a.txt"))
    }

    @Test
    fun `空路径不猜`() {
        assertFalse(UndoAsk.shouldAsk("write_file", null, "notes/a.txt"))
        assertFalse(UndoAsk.shouldAsk("write_file", "  ", "notes/a.txt"))
        assertFalse(UndoAsk.shouldAsk("write_file", "notes/a.txt", ""))
    }

    @Test
    fun `提示语说清哪一句没退回去`() {
        val note = UndoAsk.note("notes/a.txt")
        assertTrue("必须让用户知道是哪个文件", note.contains("notes/a.txt"))
        assertTrue("必须说清是「没退回去」而不是「撤销失败」四个字", note.contains("没退回去"))
        assertTrue("必须说明接下来会发生什么", note.contains("会直接改它"))
        assertFalse("不许写成已撤销", note.contains("已撤销"))
    }

    @Test
    fun `没有路径时提示语不悬空`() {
        val note = UndoAsk.note("")
        assertTrue("空路径不能拼出一个空格", note.contains("这个文件"))
        assertFalse(note.contains("改它。 ") )
    }

    @Test
    fun `归一不把上级目录吞掉`() {
        // `a/../../x` = `../x`：能折叠的折叠，折叠不掉的 `..` 必须保留——
        // 把它吞掉等于把路径改写成另一个文件。
        assertEquals("../x", UndoAsk.norm("a/../../x"))
        assertEquals("../../x", UndoAsk.norm("../../x"))
        // 绝对路径不越过根。
        assertEquals("/x", UndoAsk.norm("/../x"))
    }
}
