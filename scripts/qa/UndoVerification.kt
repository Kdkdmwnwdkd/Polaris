import com.beichen.polaris.core.undo.UndoEligible
import com.beichen.polaris.core.undo.UndoTake
import com.beichen.polaris.core.undo.UndoWindow
import com.beichen.polaris.core.workspace.FileBackupStore
import java.io.File

/**
 * 事后撤 harness（总表 §11.21.3 后半，2026-12-10）。
 *
 * 这一组验的是**「撤销」这两个字在真文件上成不成立**，不是窗口状态机本身
 * （那部分在 `UndoWindowTest` 里已经逐条断言过）。所以这里每条都走真实临时目录：
 *
 *   备份 → 写 → 开窗 → 按撤销 → 读文件
 *
 * 单测能证明「take 返回 Undone」，但证明不了「文件真的回去了」——中间隔着一层
 * `restoreDetailed`，而那一层恰恰是历史上最爱「装成功」的地方（见 RestoreVerification）。
 */

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body(); pass++; println("  PASS  $name")
    } catch (t: Throwable) {
        fail++; println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun tmpDir(block: (File) -> Unit) {
    val dir = File(System.getProperty("java.io.tmpdir"), "polaris-undo-${System.nanoTime()}")
    dir.mkdirs()
    try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

private fun ws(dir: File): File = File(dir, "ws").apply { mkdirs() }
private fun store(dir: File): FileBackupStore = FileBackupStore(File(dir, "bak"), ws(dir))

/** 模拟「编辑器保存」：先备份，再写，再开窗。 */
private fun save(
    s: FileBackupStore,
    w: UndoWindow,
    dir: File,
    rel: String,
    text: String,
    nowMs: Long
): String? {
    val id = s.backupBeforeWrite(rel)
    File(ws(dir), rel).apply { parentFile?.mkdirs() }.writeText(text)
    w.offer(id, "保存 $rel", nowMs)
    return id
}

fun main() {
    println("[undo] 事后撤：不问，但按下去必须真的撤回来")

    check("U-1 保存后按撤销，文件真的回到旧内容") {
        tmpDir { dir ->
            val s = store(dir)
            val w = UndoWindow()
            val f = File(ws(dir), "a.txt")
            f.writeText("v1")
            val t0 = 1_000L
            save(s, w, dir, "a.txt", "v2", t0)
            assertEquals("保存后应是新内容", "v2", f.readText())

            val r = w.take(t0 + 1_000L) { s.restoreDetailed(it).ok }

            assertTrue("应撤回来：$r", r is UndoTake.Undone)
            assertEquals("文件应回到 v1", "v1", f.readText())
        }
    }

    check("U-2 超时后按撤销：文件一点都不动") {
        tmpDir { dir ->
            val s = store(dir)
            val w = UndoWindow()
            val f = File(ws(dir), "a.txt")
            f.writeText("v1")
            val t0 = 1_000L
            save(s, w, dir, "a.txt", "v2", t0)

            var calls = 0
            val r = w.take(t0 + 15_000L) { calls++; s.restoreDetailed(it).ok }

            assertEquals("超时后应返回 TooLate", UndoTake.TooLate, r)
            assertEquals("过期后不许再碰文件", 0, calls)
            assertEquals("内容保持新版本", "v2", f.readText())
        }
    }

    check("U-3 撤销失败：文件仍是新内容，并且下一次要先问") {
        tmpDir { dir ->
            val s = store(dir)
            val w = UndoWindow()
            val f = File(ws(dir), "a.txt")
            f.writeText("v1")
            val t0 = 1_000L
            save(s, w, dir, "a.txt", "v2", t0)

            // 备份记录被删（相当于备份目录被清理）→ 回滚必然失败
            s.list().forEach { File(File(dir, "bak"), "${it.id}.meta").delete() }

            val r = w.take(t0 + 1_000L) { s.restoreDetailed(it).ok }

            assertTrue("应报失败而不是假装成功：$r", r is UndoTake.Failed)
            assertEquals("内容不能变", "v2", f.readText())
            assertTrue("失败后下一次同类动作要事前问", w.needsAsk)
        }
    }

    check("U-4 连存两次，按撤销只撤第二次") {
        tmpDir { dir ->
            val s = store(dir)
            val w = UndoWindow()
            val f = File(ws(dir), "a.txt")
            f.writeText("v0")
            val t0 = 1_000L
            save(s, w, dir, "a.txt", "v1", t0)
            save(s, w, dir, "a.txt", "v2", t0 + 2_000L)
            assertEquals("两次保存后是 v2", "v2", f.readText())

            w.take(t0 + 3_000L) { s.restoreDetailed(it).ok }

            assertEquals("撤销应回到上一次保存的 v1，而不是 v0", "v1", f.readText())
        }
    }

    check("U-5 删除文件后撤销，文件回来了") {
        tmpDir { dir ->
            val s = store(dir)
            val w = UndoWindow()
            val f = File(ws(dir), "a.txt")
            f.writeText("重要内容")
            val t0 = 1_000L
            val id = s.backupBeforeWrite("a.txt")
            assertTrue("删除应成功", f.delete())
            assertTrue("文件应已不在", !f.exists())
            w.offer(id, "删除 a.txt", t0)

            val r = w.take(t0 + 1_000L) { s.restoreDetailed(it).ok }

            assertTrue("应撤回来：$r", r is UndoTake.Undone)
            assertTrue("文件应回来", f.isFile)
            assertEquals("内容应完整", "重要内容", f.readText())
        }
    }

    check("U-6 没留到副本就不开窗") {
        tmpDir { _ ->
            val w = UndoWindow()
            assertEquals("没 id 时不能返回窗口", null, w.offer(null, "保存 a.txt", 0L))
            assertEquals("没有窗口就无从按撤销", UndoTake.Nothing, w.take(1_000L) { true })
        }
    }

    check("U-7 撤销本身还能再撤销（回到撤销前那一版）") {
        tmpDir { dir ->
            val s = store(dir)
            val w = UndoWindow()
            val f = File(ws(dir), "a.txt")
            f.writeText("v1")
            val t0 = 1_000L
            save(s, w, dir, "a.txt", "v2", t0)
            w.take(t0 + 1_000L) { s.restoreDetailed(it).ok }
            assertEquals("先回到 v1", "v1", f.readText())

            // 撤销过程中 FileBackupStore 会给「撤销前的 v2」留一条 undo 副本。
            val undoBackup = s.list().firstOrNull { it.kind == FileBackupStore.KIND_UNDO }
            assertTrue("撤销前应留过副本", undoBackup != null)

            val r = s.restoreDetailed(undoBackup!!.id)
            assertEquals("应能撤回 v2", FileBackupStore.RestoreResult.OK, r)
            assertEquals("内容回到 v2", "v2", f.readText())
        }
    }

    check("U-8 付款即便留到副本也不给撤销窗口") {
        assertTrue(
            "出界动作不能事后撤",
            !UndoEligible.canOffer("确认支付", outbound = false, localReversible = true, hasBackup = true)
        )
        assertTrue(
            "保存文件可以",
            UndoEligible.canOffer("保存 a.txt", outbound = false, localReversible = true, hasBackup = true)
        )
    }

    check("U-9 倒计时不会显示负数") {
        val w = UndoWindow()
        val t0 = 10_000L
        val o = w.offer("b1", "保存 a.txt", t0)!!
        assertEquals("过期后剩余应为 0", 0L, o.remainingMs(t0 + 99_999L))
    }

    println()
    println("[undo] PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
