/**
 * §11.21.3 未做项 ③：跨会话撤销（纯 JVM，不加载 Android）。
 *
 * 单测（`PendingUndoTest` / `PendingUndoBookTest` / `ChatUndoResumeTest`）钉每个边界；
 * 这里钉**整条线接没接上**。这一格的坏法与「代码写错」无关，全是「线没接」：
 *
 *  - `ChatViewModel` 没把 `PendingUndoBooks` 传进 facade → 判定再准也没有记录，重启即失忆；
 *  - 没传当前会话 → 记录永远属于空会话，切会话时要么乱显示要么永远不显示；
 *  - `ChatUndoHost` 没有常驻 sync → 只有「恰好有窗口」时才对得上，切回来仍是空的；
 *  - `record` 先落盘后开窗 / 只开窗不落盘 → 内存里有按钮、磁盘上没有，重启后消失；
 *  - `take` / `dismiss` / `beginTurn` 漏清 → 已经撤过的那一版会在下次启动复活成按钮。
 *
 * 全都不崩、不报错，只能读源码钉。
 */
import com.beichen.polaris.core.undo.FileUndoPersistence
import com.beichen.polaris.core.undo.PendingUndo
import com.beichen.polaris.core.undo.PendingUndoBook
import com.beichen.polaris.core.undo.PendingUndoBooks
import com.beichen.polaris.core.undo.UndoRecord
import com.beichen.polaris.core.undo.UndoResume
import com.beichen.polaris.core.undo.UndoWindow
import java.io.File
import java.nio.file.Files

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

/** 从 `marker` 那行起，到下一个同名结构之前的一段。只用于读源码。 */
private fun bodyAfter(src: String, marker: String, stopAt: String): String {
    val i = src.indexOf(marker)
    assertTrue("源码里找不到 $marker", i >= 0)
    val rest = src.substring(i + marker.length)
    val j = rest.indexOf(stopAt)
    return if (j < 0) rest else rest.substring(0, j)
}

private val t0 = 1_700_000_000_000L
private val span = UndoWindow.DEFAULT_SPAN_MS

private fun tmpDir(): File =
    Files.createTempDirectory("qa-undo-resume").toFile().also { it.deleteOnExit() }

fun main() {
    println("== 1. 重启之后还能不能撤 ==")

    check("同一份磁盘、新的记录簿：按钮回来且剩余秒数不重置") {
        val f = File(tmpDir(), "pending.tab")
        PendingUndoBooks.file(f, { true }, { "c1" }).open("b1", "写入 a.txt", t0)

        val now = t0 + 4_000L
        val b = PendingUndoBook(FileUndoPersistence(f), span, { now }, { "c1" }, { true })
        val v = b.resume()
        assertTrue("重启后应仍可撤", v is UndoResume.Live)
        assertEquals("剩余 11 秒，不是又给 15 秒", 11_000L, (v as UndoResume.Live).offer.remainingMs(now))
    }

    check("过期之后恢复为空，并把磁盘记录清掉") {
        val f = File(tmpDir(), "pending.tab")
        PendingUndoBooks.file(f, { true }, { "c1" }).open("b1", "写入 a.txt", t0)
        val p = FileUndoPersistence(f)
        val b = PendingUndoBook(p, span, { t0 + span }, { "c1" }, { true })
        assertEquals("过期就是过期", UndoResume.Expired, b.resume())
        assertTrue("过期记录必须从盘上清掉", p.load() == null)
    }

    check("备份被清之后不恢复") {
        val f = File(tmpDir(), "pending.tab")
        PendingUndoBooks.file(f, { true }, { "c1" }).open("b1", "写入 a.txt", t0)
        val fresh = PendingUndoBook(FileUndoPersistence(f), span, { t0 + 1_000L }, { "c1" }, { false })
        assertEquals("按下去必然失败，就不该给按钮", UndoResume.MissingBackup, fresh.resume())
    }

    check("半个文件当没有") {
        val f = File(tmpDir(), "pending.tab")
        f.writeText("v=1\nbackupId=b1\nlabel=写入")
        assertEquals("进程被杀最可能的形态", UndoResume.None,
            PendingUndoBook(FileUndoPersistence(f), span, { t0 }, { "c1" }, { true }).resume())
    }

    check("路径写进记录 重启后读得回来") {
        val f = File(tmpDir(), "pending.tab")
        val full = "/data/user/0/com.beichen.polaris/files/agent_workspace/notes/a.txt"
        PendingUndoBooks.file(f, { true }, { "c1" }).open("b1", "写入 notes/a.txt", t0, full)
        val b = PendingUndoBook(FileUndoPersistence(f), span, { t0 + 1_000L }, { "c1" }, { true })
        assertTrue("重启后应仍可撤", b.resume() is UndoResume.Live)
        assertEquals("恢复出来的窗口要知道它写的是哪个文件", full, b.current()?.path)
    }

    check("升级前的旧记录仍能恢复 但路径为空") {
        val f = File(tmpDir(), "pending.tab")
        f.writeText("v=1\nbackupId=b1\nlabel=写入 notes/a.txt\nopenedAtMs=$t0\nexpiresAtMs=${t0 + span}\nconversationId=c1\n")
        val b = PendingUndoBook(FileUndoPersistence(f), span, { t0 + 1_000L }, { "c1" }, { true })
        assertTrue("旧记录也要给出按钮", b.resume() is UndoResume.Live)
        assertEquals("旧记录没有路径：空串，不是从文案猜", "", b.current()?.path)
    }

    println("== 2. 切会话 ==")

    check("别的会话收起，但不许清记录") {
        val f = File(tmpDir(), "pending.tab")
        val p = FileUndoPersistence(f)
        PendingUndoBooks.file(f, { true }, { "c1" }).open("b1", "写入 a.txt", t0)

        var conv = "c2"
        val b = PendingUndoBook(p, span, { t0 + 1_000L }, { conv }, { true })
        assertEquals("别的会话只能收起", UndoResume.OtherConversation, b.resume())
        assertTrue("记录必须留着，用户切回来还要用", p.load() != null)

        conv = "c1"
        assertTrue("切回来还剩 14 秒", b.resume() is UndoResume.Live)
    }

    println("== 3. 记录本身能不能骗过判定 ==")

    check("把窗口改长一秒都算坏记录") {
        val r = UndoRecord("b1", "写入 a.txt", t0, t0 + span + 1, "c1")
        assertEquals("窗口被改长就是坏记录", UndoResume.Invalid, PendingUndo.judge(r, t0 + 1_000L, span, "c1", { true }))
    }

    check("时钟回拨不信任") {
        val r = UndoRecord("b1", "写入 a.txt", t0, t0 + span, "c1")
        assertEquals("回拨不信任", UndoResume.Untrusted, PendingUndo.judge(r, t0 - 60_000L, span, "c1", { true }))
    }

    println("== 4. 线接没接上（读源码） ==")

    val vm = codeLines(read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")).joinToString("\n")
    check("ChatViewModel 必须给 facade 装上磁盘存根") {
        assertTrue("没有 PendingUndoBooks.file(...)，记录永远不会落盘，重启即失忆",
            vm.contains("PendingUndoBooks.file("))
        assertTrue("存根必须指向 filesDir 下的 undo/",
            vm.contains("\"undo/pending.tab\""))
    }

    check("存根必须知道当前会话") {
        val line = vm.lines().firstOrNull { it.contains("PendingUndoBooks.file(") } ?: ""
        assertTrue("没传 _activeConversationId：记录永远属于空会话，切会话时要么乱显示要么永不显示",
            line.contains("_activeConversationId"))
    }

    val bar = codeLines(read("app/src/main/java/com/beichen/polaris/ui/ChatUndoBar.kt")).joinToString("\n")
    check("对话页必须常驻对齐，而不是等有窗口才对齐") {
        assertTrue("ChatUndoHost 里没有 LaunchedEffect(Unit) 的常驻 sync：切回来仍是空的",
            bar.contains("LaunchedEffect(Unit)"))
        val loop = bodyAfter(bar, "LaunchedEffect(Unit) {", "}")
        assertTrue("常驻循环里必须调 facade.sync()", loop.contains("facade.sync()"))
    }

    val facade = codeLines(read("app/src/main/java/com/beichen/polaris/ui/ChatUndoFacade.kt")).joinToString("\n")
    check("先开窗后落盘，且用的是同一个时刻") {
        val rec = bodyAfter(facade, "fun record(", "@Synchronized")
        val offerAt = rec.indexOf("window.offer(")
        val openAt = rec.indexOf("book?.open(")
        assertTrue("record 里必须有 window.offer", offerAt >= 0)
        assertTrue("没有 book?.open：内存有按钮、磁盘没记录，重启就没了", openAt >= 0)
        assertTrue("落盘必须在开窗之后，且沿用 o.openedAtMs", openAt > offerAt)
        assertTrue("落盘不能自己再取一次时间", rec.contains("o.openedAtMs"))
    }

    check("记录落盘要带上路径") {
        val rec = bodyAfter(facade, "fun record(", "@Synchronized")
        assertTrue("book?.open 必须收到 path：否则恢复窗口失败时没据可查",
            "o.openedAtMs, path)" in rec)
    }

    check("恢复窗口时把路径装回 offeredPath 不拿文案反推") {
        val sy = bodyAfter(facade, "fun sync(", "fun peek(")
        assertTrue("恢复分支必须从记录取 path", "book?.current()?.path" in sy)
        val live = bodyAfter(sy, "if (v is UndoResume.Live)", "return")
        assertTrue("恢复时不能从 label / 文案反推路径", "label" !in live)
    }

    check("窗口一结束，磁盘记录也要清") {
        assertTrue("take 漏清：已经撤过的那一版下次启动会复活",
            bodyAfter(facade, "fun take(", "@Synchronized").contains("book?.clear()"))
        assertTrue("dismiss 漏清：用户点「不用」后记录还在，重启又弹一次",
            bodyAfter(facade, "fun dismiss(", "@Synchronized").contains("book?.clear()"))
        assertTrue("beginTurn 漏清：上一回合的窗口会在新任务里复活",
            bodyAfter(facade, "fun beginTurn(", "@Synchronized").contains("book?.clear()"))
    }

    val window = codeLines(read("core/src/main/java/com/beichen/polaris/core/undo/UndoWindow.kt")).joinToString("\n")
    check("恢复路径不许重新计算窗口") {
        val restore = bodyAfter(window, "fun restore(", "/**")
        assertTrue("restore 里出现了 offer(：这就是「每次重启白送 15 秒」的写法",
            !restore.contains("offer("))
        assertTrue("恢复必须沿用记录里的截止时刻", restore.contains("restored.expiresAtMs"))
    }

    val store = codeLines(read("core/src/main/java/com/beichen/polaris/core/workspace/FileBackupStore.kt")).joinToString("\n")
    check("备份「存在」必须同时看记录与内容") {
        val has = bodyAfter(store, "fun has(", "/**")
        assertTrue("只判 meta：内容被清后仍报「可撤」，按下去必然失败",
            has.contains(".meta") && has.contains("isDirectory"))
        assertTrue("id 来自磁盘，必须挡路径分隔符", has.contains(".."))
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
