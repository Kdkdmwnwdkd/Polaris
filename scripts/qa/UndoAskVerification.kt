/**
 * §11.21.3 未做项 ④：撤销失败之后「退化成事前问」（纯 JVM，不加载 Android）。
 *
 * 单测（`UndoAskTest` / `ChatUndoAskTest`）钉判定与配对；这里钉两件事：
 *
 *  1. **整句**：用户最终看到的那一行是什么（不是「返回 true」就算数）；
 *  2. **线接没接**：审批链有没有真的读这条待办。
 *
 * 这一格的坏法全是「代码在、线不在」：
 *  - `ChatViewModel` 不调 `askNote` → 判定再准也不会问，完全放权档照样静默覆盖；
 *  - 跳过判定不带 `undoNote == null` → 算了不用，等于没算；
 *  - 弹卡后不收口 → 每步都问，用户以为档位坏了；
 *  - 卡片与跨应用浮层正文不同源 → 用户在两处看到两张不一样的卡。
 *
 * 全都不崩、不报错，只能靠读源码钉。
 */
import com.beichen.polaris.core.undo.UndoAsk
import com.beichen.polaris.core.undo.UndoTake
import com.beichen.polaris.core.undo.UndoWindow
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

private fun read(rel: String): String = File(rel).also {
    assertTrue("找不到 $rel", it.exists())
}.readText()

private fun codeLines(src: String): List<String> = src.lines().filterNot { l ->
    val t = l.trim()
    t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") || t.endsWith("*/")
}

/** 从 `marker` 起取一段（到 `stopAt` 为止），只用于读源码。 */
private fun bodyAfter(src: String, marker: String, stopAt: String): String {
    val i = src.indexOf(marker)
    assertTrue("源码里找不到 $marker", i >= 0)
    val rest = src.substring(i + marker.length)
    val j = rest.indexOf(stopAt)
    assertTrue("在 $marker 之后找不到 $stopAt", j >= 0)
    return rest.substring(0, j)
}

/** 模拟 facade 的两行接线：record 记路径、take 失败才留待办。 */
private class FakeFacade(private val ok: Boolean, private val path: String) {
    private val w = UndoWindow()
    private var offeredPath: String? = null
    var failedPath: String? = null
        private set

    fun record() {
        offeredPath = path
        w.offer("b1", WriteUndo.label("write_file", path), 0L)
    }

    fun take() {
        val r = w.take(1_000L) { ok }
        if (r is UndoTake.Failed) failedPath = offeredPath
        if (r is UndoTake.Undone) failedPath = null
        offeredPath = null
    }

    fun askNote(tool: String, target: String?): String? {
        val f = failedPath ?: return null
        return if (UndoAsk.shouldAsk(tool, target, f)) UndoAsk.note(target.orEmpty()) else null
    }
}

fun main() {
    val t0 = 0L
    println("== §11.21.3 ④ 撤销失败后的「事前问」 ==")

    // ---------- 整句与配对 ----------

    check("失败之后，同一文件会被问，整句说清是哪一份没退回去") {
        val f = FakeFacade(ok = false, path = "notes/a.txt")
        f.record()
        assertEquals("还没失败时不该问", null, f.askNote("write_file", "notes/a.txt"))
        f.take()
        val note = f.askNote("write_file", "notes/a.txt")
        assertTrue("必须问", note != null)
        assertTrue("整句要带文件名", note!!.contains("notes/a.txt"))
        assertTrue("整句要说明没退回去", note.contains("没退回去"))
        assertTrue("整句要说明这一步会直接改它", note.contains("会直接改它"))
        assertEquals("改别的文件不该问", null, f.askNote("write_file", "notes/b.txt"))
    }

    check("撤销成功之后不欠这一句") {
        val f = FakeFacade(ok = true, path = "notes/a.txt")
        f.record()
        f.take()
        assertEquals("文件已经退回去了", null, f.askNote("write_file", "notes/a.txt"))
    }

    check("路径换个写法仍是同一个文件") {
        val f = FakeFacade(ok = false, path = "notes\\a.txt")
        f.record()
        f.take()
        assertTrue(
            "反斜杠与绝对路径都该配得上",
            f.askNote("edit_file", "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt") != null
        )
    }

    check("显示上一样、结构上不同，不许配错") {
        // shortPath 把两者都压成 `…/x/notes.txt`；拿显示值配对会把提醒指到另一个文件上。
        val deep = "/data/user/0/com.beichen.polaris/files/agent_workspace/x/notes.txt"
        val shallow = "/sdcard/x/notes.txt"
        assertEquals("前提：显示确实一样", WriteUndo.shortPath(deep), WriteUndo.shortPath(shallow))
        assertTrue("结构不同就不是同一份", !UndoAsk.sameFile(deep, shallow))
    }

    check("只认写工具，读与命令不打扰") {
        assertTrue("read_file 不覆盖文件", !UndoAsk.shouldAsk("read_file", "notes/a.txt", "notes/a.txt"))
        assertTrue("shell_run 与撤销失败无关", !UndoAsk.shouldAsk("shell_run", "notes/a.txt", "notes/a.txt"))
        assertTrue("认不出的工具不猜", !UndoAsk.shouldAsk("unknown_tool", "notes/a.txt", "notes/a.txt"))
    }

    check("空路径不猜") {
        assertTrue("空路径不猜", !UndoAsk.shouldAsk("write_file", "", "notes/a.txt"))
        assertTrue("null 路径不猜", !UndoAsk.shouldAsk("write_file", null, "notes/a.txt"))
        assertTrue("没有失败记录就不问", !UndoAsk.shouldAsk("write_file", "notes/a.txt", null))
    }

    // ---------- 线接没接（读源码） ----------

    val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
    val facade = read("app/src/main/java/com/beichen/polaris/ui/ChatUndoFacade.kt")

    check("审批链真的读了这条待办（askNote + path 参数）") {
        val hit = codeLines(vm).any {
            it.contains("chatUndo.askNote(") && it.contains("args[\"path\"]") && it.contains("contentOrNull")
        }
        assertTrue("ChatViewModel 没接：判定再准也不会问，完全放权档照样静默覆盖", hit)
    }

    check("跳过判定必须带 undoNote == null") {
        // 条件跨两行：`!egressNow && undoNote == null &&` 之后才是 shouldSkipDialog。
        val cond = vm.indexOf("undoNote == null &&")
        val skip = vm.indexOf("ApprovalTier.shouldSkipDialog(mode, group, grant.memorizable")
        assertTrue("条件里没有 undoNote", cond >= 0)
        assertTrue("条件不在跳过判定之前：算了不用，静默放行照旧", skip > cond && skip - cond < 200)
    }

    check("弹卡之后必须收口") {
        val hit = codeLines(vm).any {
            it.contains("if (undoNote != null)") && it.contains("acknowledgeFailed()")
        }
        assertTrue("不收口会让完全放权变成每步都问", hit)
    }

    check("卡片与跨应用浮层必须同一份正文") {
        val body = codeLines(vm).any { it.contains("val body = listOf(roles, holders, undoNote.orEmpty(), lastTime, preview)") }
        val pub = codeLines(vm).any { it.contains("ApprovalBridge.publish(toolName, body,") }
        assertTrue("卡片正文没统一到 body", body)
        assertTrue("浮层没跟卡片同源：两处会出现两张不一样的卡", pub)
    }

    check("record 必须记下窗口对应的文件") {
        val b = bodyAfter(facade, "fun record(", "fun sync(")
        assertTrue("不记路径，撤销失败时就无从回答「哪个文件没退回去」", b.contains("offeredPath ="))
        assertTrue("没副本时必须清空，避免挂在上一个文件上", b.contains("offeredPath = null"))
    }

    check("take 只在失败时留待办、成功时清掉") {
        val b = bodyAfter(facade, "fun take(): UndoTake {", "fun dismiss(")
        assertTrue("失败必须留待办", b.contains("is UndoTake.Failed -> failedPath = offeredPath"))
        assertTrue("成功必须清掉", b.contains("is UndoTake.Undone -> failedPath = null"))
    }

    println()
    // run-all 认的是「N 通过 / 0 失败」这一种汇总行（裸 `FAIL 0` 不算通过标记）。
    println("=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
