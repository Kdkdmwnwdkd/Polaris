/**
 * §11.21.3 未做项 ①：对话页撤销气泡（纯 JVM，不加载 Android）。
 *
 * 单测（`WriteUndoTest` / `ChatUndoFacadeTest`）钉每个边界；这里钉**整条线接没接上**。
 * 本项目最常见的坏法是「代码在、线不在」——判定函数写好了，但：
 *
 *  - 写钩子没把工具名送出去 → 气泡永远不出现（`onWriteBackup` 只传 path 不传 tool，
 *    判定拿到的工具名是空串，`action()` 返回 null，静默不开窗）；
 *  - 对话页没挂 `ChatUndoHost` → 窗口开了但界面上什么都没有；
 *  - 回合开始没清 → 新对话里点「撤销」，撤的是上一段对话写的文件，而且不报错。
 *
 * 三条都不崩、不报错，只能读源码钉。
 */
import com.beichen.polaris.core.undo.WriteUndo
import java.io.File

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun assertNull(msg: String, v: Any?) {
    if (v != null) throw AssertionError("$msg：期望 null，实际 $v")
}

private fun read(rel: String): String = File(rel).also {
    assertTrue("找不到 $rel", it.exists())
}.readText()

fun main() {
    println("== 1. 认哪些工具 ==")

    check("只认 write_file / edit_file") {
        assertEquals("write", WriteUndo.ACTION_WRITE, WriteUndo.action("write_file"))
        assertEquals("edit", WriteUndo.ACTION_EDIT, WriteUndo.action("edit_file"))
        assertNull("ui_tap 不写文件", WriteUndo.action("ui_tap"))
        assertNull("shell_run 不在这一格射程内", WriteUndo.action("shell_run"))
    }

    check("不认识的工具即使有副本也不给气泡") {
        assertTrue("猜错会撤错对象", !WriteUndo.canOffer("future_writer", "b1"))
    }

    check("没副本不给，有副本给") {
        assertTrue("null 副本", !WriteUndo.canOffer("write_file", null))
        assertTrue("空白副本与 null 同义", !WriteUndo.canOffer("write_file", "  "))
        assertTrue("有副本才给", WriteUndo.canOffer("write_file", "b1"))
    }

    println("== 2. 文案 ==")

    check("写入与改动说不同的动词") {
        assertEquals("write", "写入 notes/a.txt", WriteUndo.label("write_file", "notes/a.txt"))
        assertEquals("edit", "改动 notes/a.txt", WriteUndo.label("edit_file", "notes/a.txt"))
    }

    check("空路径不留悬空空格") {
        assertEquals("空串", "写入", WriteUndo.label("write_file", ""))
        assertEquals("空白", "写入", WriteUndo.label("write_file", "   "))
    }

    check("路径归一：反斜杠 / 重复斜杠 / current 前缀") {
        assertEquals("反斜杠", "写入 notes/a.txt", WriteUndo.label("write_file", "notes\\a.txt"))
        assertEquals("双斜杠", "写入 notes/a.txt", WriteUndo.label("write_file", "notes//a.txt"))
        assertEquals("点前缀", "写入 a.txt", WriteUndo.label("write_file", "./a.txt"))
    }

    check("绝对路径只留末两段") {
        assertEquals(
            "工作区真实路径会把文件名挤出屏幕",
            "…/notes/a.txt",
            WriteUndo.shortPath("/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt")
        )
        assertEquals("盘符", "…/notes/a.txt", WriteUndo.shortPath("C:/Users/me/notes/a.txt"))
    }

    check("超长路径保留尾部，文件名不丢") {
        val shown = WriteUndo.shortPath("d/" + "x".repeat(80) + "/report.md")
        assertTrue("省略号开头", shown.startsWith("…"))
        assertTrue("文件名留着", shown.endsWith("report.md"))
        assertTrue("长度受控", shown.length <= 49)
    }

    println("== 3. 多文件与失败 ==")

    check("只有一份不啰嗦，多于一份要说只撤这一份") {
        assertNull("0 份", WriteUndo.note(0))
        assertNull("1 份", WriteUndo.note(1))
        val two = WriteUndo.note(2)
        assertTrue("要报还剩几个", two != null && "1 个文件" in two)
        assertTrue("要说清只撤这一份", two != null && "只撤这一份" in two)
        assertTrue("要指路", two != null && "自动备份" in two)
    }

    check("失败要说现在是什么状态") {
        val msg = WriteUndo.failure("写入 a.txt")
        assertTrue("点名文件", "写入 a.txt" in msg)
        assertTrue("说清新状态", "仍是改过之后的样子" in msg)
        assertTrue("「撤销失败」等于没说", "撤销失败" !in msg)
    }

    println("== 4. 接线（读源码） ==")

    check("写钩子必须把工具名送出去") {
        val s = read("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt")
        assertTrue(
            "只传 path 不传 tool，判定拿到空工具名，气泡永远不出现",
            "onWriteBackup(tool, path, it)" in s
        )
        assertTrue(
            "两个写工具必须是具名注册，不能再用匿名 hook",
            "writeHook(deps, \"write_file\")" in s && "writeHook(deps, \"edit_file\")" in s
        )
    }

    check("对话页必须挂 ChatUndoHost") {
        val s = read("app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt")
        assertTrue("窗口开了但界面没有，用户看不到", "ChatUndoHost(vm.chatUndo)" in s)
    }

    check("回合开始必须清掉上一回合的气泡") {
        val s = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue(
            "不清的话新对话里点撤销，撤的是上一段对话的文件",
            "chatUndo.beginTurn()" in s
        )
    }

    check("撤销必须走 restoreDetailed，不是整组回滚") {
        val s = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue(
            "整组回滚会把同一文件的多次历史一起退掉，与「只撤这一份」不符",
            "restoreDetailed" in s
        )
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
