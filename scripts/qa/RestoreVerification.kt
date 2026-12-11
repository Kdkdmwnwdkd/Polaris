import com.beichen.polaris.core.workspace.FileBackupStore
import java.io.File

/**
 * 回滚诚实性 harness（总表 §11.21.3，2026-12-09）。
 *
 * 这一组验的不是「回滚能不能用」，而是**回滚会不会撒谎**。三种撒谎方式都真实存在过：
 *
 *  1. 删不掉也说「已回滚」（原实现不看 `delete()` 的返回值）；
 *  2. 写半截也说「已回滚」（原实现 `copyTo` 之后直接返回 true）；
 *  3. **撤销本身不可撤销**——回滚前不给当前内容留副本，用户点错一次，那一版永久没了。
 *
 * 第 3 种最贵：它不报错、不崩溃，只是把用户的改动吞掉，而用户以为还在。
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
    val dir = File(System.getProperty("java.io.tmpdir"), "polaris-restore-${System.nanoTime()}")
    dir.mkdirs()
    try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

private fun ws(dir: File): File = File(dir, "ws").apply { mkdirs() }
private fun store(dir: File): FileBackupStore = FileBackupStore(File(dir, "bak"), ws(dir))

fun main() {
    println("[restore] 回滚的诚实性")

    check("R-1 回滚前给当前内容留副本，且标成 undo") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "a.txt")
            f.writeText("v1")
            val id = s.backupBeforeWrite("a.txt")!!
            f.writeText("v2")
            assertEquals("应回滚成功", FileBackupStore.RestoreResult.OK, s.restoreDetailed(id))
            assertEquals("回滚后应是 v1", "v1", f.readText())
            val undo = s.list().firstOrNull { it.kind == FileBackupStore.KIND_UNDO }
            assertTrue("必须留一条撤销副本", undo != null)
            assertTrue("撤销副本要标 undo", undo!!.kind == FileBackupStore.KIND_UNDO)
        }
    }

    check("R-2 撤销副本能把文件带回回滚之前（撤销也可撤销）") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "a.txt")
            f.writeText("v1")
            val id = s.backupBeforeWrite("a.txt")!!
            f.writeText("v2")
            s.restoreDetailed(id)
            val undo = s.list().first { it.kind == FileBackupStore.KIND_UNDO }
            assertEquals("再撤一次应成功", FileBackupStore.RestoreResult.OK, s.restoreDetailed(undo.id))
            assertEquals("应回到回滚前的 v2", "v2", f.readText())
        }
    }

    check("R-3 整组回滚只算写前备份，撤销副本不算历史落点") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "x.txt")
            f.writeText("v0")
            s.backupBeforeWrite("x.txt")
            f.writeText("v1")
            s.backupBeforeWrite("x.txt")
            f.writeText("v2")
            assertEquals("应恢复 2 条", 2, s.restoreFile("x.txt"))
            assertEquals("应退到最初的 v0", "v0", f.readText())
        }
    }

    check("R-4 整组回滚只留一条撤销副本（不是每步一条）") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "y.txt")
            f.writeText("v0")
            s.backupBeforeWrite("y.txt")
            f.writeText("v1")
            s.backupBeforeWrite("y.txt")
            f.writeText("v2")
            s.backupBeforeWrite("y.txt")
            f.writeText("v3")
            s.restoreFile("y.txt")
            val undos = s.list().count { it.kind == FileBackupStore.KIND_UNDO }
            assertEquals("三次改动整组回滚只该留一条撤销副本", 1, undos)
        }
    }

    check("R-5 删不掉就报 DELETE_FAILED，不许装成功") {
        tmpDir { dir ->
            val s = store(dir)
            val id = s.backupBeforeWrite("weird")!!
            // 之后那里是个非空目录：delete() 删不掉
            val target = File(ws(dir), "weird").apply { mkdirs() }
            File(target, "child.txt").writeText("占用")
            val r = s.restoreDetailed(id, keepCurrent = false)
            assertEquals("应报删除失败", FileBackupStore.RestoreResult.DELETE_FAILED, r)
            assertTrue("目标必须还在", target.exists())
            assertTrue("布尔入口也必须为 false", !s.restore(id))
        }
    }

    check("R-6 备份记录不在了要报 NO_BACKUP") {
        tmpDir { dir ->
            val s = store(dir)
            assertEquals(
                "不存在的备份",
                FileBackupStore.RestoreResult.NO_BACKUP,
                s.restoreDetailed("1700000000000_1_ghost.txt")
            )
        }
    }

    check("R-7 备份内容丢了要报 COPY_FAILED，且不动当前文件") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "b.txt")
            f.writeText("old")
            val id = s.backupBeforeWrite("b.txt")!!
            f.writeText("new")
            File(File(dir, "bak"), "$id/b.txt").delete()
            assertEquals("应报写回失败", FileBackupStore.RestoreResult.COPY_FAILED, s.restoreDetailed(id))
            assertEquals("失败时不许改当前文件", "new", f.readText())
        }
    }

    check("R-8 还原逐字节一致（多字节 / emoji / 长行）") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "c.txt")
            val original = "第一行\n第二行\n\uD83D\uDE00 尾巴\n" + "x".repeat(8192)
            f.writeText(original)
            val id = s.backupBeforeWrite("c.txt")!!
            f.writeText("改坏了")
            s.restoreDetailed(id)
            assertEquals("应逐字节还原", original.length, f.readText().length)
            assertTrue("内容必须一致", original == f.readText())
        }
    }

    check("R-9 撤销「新建」要把文件真的删掉") {
        tmpDir { dir ->
            val s = store(dir)
            val id = s.backupBeforeWrite("new.txt")!!
            val f = File(ws(dir), "new.txt")
            f.writeText("hello")
            assertEquals("应回滚成功", FileBackupStore.RestoreResult.OK, s.restoreDetailed(id))
            assertTrue("文件应被删掉", !f.exists())
        }
    }

    check("R-10 老记录没有 kind 字段时按写前备份算，且照样能回滚") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "old.txt")
            f.writeText("old")
            val id = s.backupBeforeWrite("old.txt")!!
            val meta = File(File(dir, "bak"), "$id.meta")
            meta.writeText(meta.readLines().filterNot { it.startsWith("kind=") }.joinToString("\n"))
            assertEquals("老记录按 write 算", FileBackupStore.KIND_WRITE, s.list().first { it.id == id }.kind)
            f.writeText("new")
            assertEquals("回滚应成功", FileBackupStore.RestoreResult.OK, s.restoreDetailed(id))
            assertEquals("内容应还原", "old", f.readText())
        }
    }

    check("R-11 每一种失败都有中文人话，不许只吐枚举名") {
        FileBackupStore.RestoreResult.values().forEach { r ->
            val label = r.label()
            assertTrue("${r.name} 的文案不能为空", label.isNotEmpty())
            assertTrue("${r.name} 的文案不该是枚举名", label != r.name)
            assertTrue("${r.name} 的文案要像一句话", label.length >= 3)
        }
    }

    check("R-12 成功与失败的 ok 标志要分得开") {
        assertTrue("OK 必须是 ok", FileBackupStore.RestoreResult.OK.ok)
        listOf(
            FileBackupStore.RestoreResult.NO_BACKUP,
            FileBackupStore.RestoreResult.PATH_ESCAPE,
            FileBackupStore.RestoreResult.COPY_FAILED,
            FileBackupStore.RestoreResult.VERIFY_FAILED,
            FileBackupStore.RestoreResult.DELETE_FAILED
        ).forEach { assertTrue("${it.name} 不能算 ok", !it.ok) }
    }

    check("R-13 路径穿越的备份记录被拒（不写工作区外）") {
        tmpDir { dir ->
            val s = store(dir)
            val f = File(ws(dir), "keep.txt")
            f.writeText("safe")
            val id = s.backupBeforeWrite("keep.txt")!!
            // 手改 meta 指向工作区外
            val meta = File(File(dir, "bak"), "$id.meta")
            meta.writeText(
                meta.readLines().map { if (it.startsWith("relPath=")) "relPath=../escape.txt" else it }
                    .joinToString("\n")
            )
            assertEquals(
                "应拒绝写回",
                FileBackupStore.RestoreResult.PATH_ESCAPE,
                s.restoreDetailed(id)
            )
            assertEquals("工作区内文件不许被动", "safe", f.readText())
        }
    }

    check("R-14 编辑器走 restoreDetailed（失败要能说出原因，不能只弹「回滚失败」）") {
        val src = File("app/src/main/java/com/beichen/polaris/ui/EditorScreen.kt").readText()
        assertTrue("编辑器应调用 restoreDetailed", "restoreDetailed(" in src)
        assertTrue("失败文案要带原因", ".label()" in src)
    }

    println()
    if (fail > 0) {
        println("== 结果：$pass 通过 / $fail 失败 ==")
        kotlin.system.exitProcess(1)
    }
    println("== 结果：$pass 通过 / 0 失败 ==")
}
