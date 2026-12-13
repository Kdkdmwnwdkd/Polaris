package com.beichen.polaris.core.workspace

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回滚的诚实性（[FileBackupStore.restoreDetailed]）。
 *
 * 这些断言守的是同一件事：**「撤销」这两个字一旦说出口，就必须真的能做到，
 * 而且失败了要说失败。**
 *
 * 原来的实现有两处「装成功」：删除不看返回值（文件还在，界面说「已回滚」）、
 * 写回后不校验（写半截，界面说「已回滚」）。还有一处更隐蔽的：**撤销本身不可撤销**
 * ——回滚前不给当前内容留副本，点错一次那版内容就永久没了。
 *
 * 第三种坏法最难发现：它不报错、不崩溃，只是「用户的改动没了，而他以为还在」。
 */
class RestoreHonestyTest {

    private val dirs = mutableListOf<File>()

    private fun tmp(): File =
        Files.createTempDirectory("restore-honesty").toFile().also { dirs += it }

    private fun store(dir: File): FileBackupStore =
        FileBackupStore(File(dir, "bak"), File(dir, "ws").apply { mkdirs() })

    private fun workspace(dir: File): File = File(dir, "ws").apply { mkdirs() }

    @After
    fun cleanup() {
        dirs.forEach { runCatching { it.deleteRecursively() } }
    }

    @Test
    fun `回滚本身也能被撤回——回滚前先留副本`() {
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        val f = File(ws, "a.txt")
        f.writeText("v1")
        val id = s.backupBeforeWrite("a.txt")!!
        f.writeText("v2")

        assertEquals(FileBackupStore.RestoreResult.OK, s.restoreDetailed(id))
        assertEquals("先回滚到 v1", "v1", f.readText())

        // 回滚之前那份「v2」必须还在——否则用户点错了就永久丢掉自己刚写的版本。
        val undo = s.list().firstOrNull { it.kind == FileBackupStore.KIND_UNDO }
        assertTrue("回滚前应留一条撤销副本", undo != null)
        assertEquals(FileBackupStore.RestoreResult.OK, s.restoreDetailed(undo!!.id))
        assertEquals("再撤一次应回到回滚前的 v2", "v2", f.readText())
    }

    @Test
    fun `撤销副本不参与整组回滚——它不是历史落点`() {
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        val f = File(ws, "x.txt")
        f.writeText("v0")
        s.backupBeforeWrite("x.txt")   // 备份 v0
        f.writeText("v1")
        s.backupBeforeWrite("x.txt")   // 备份 v1
        f.writeText("v2")

        // 单条回滚一次 → 多出一条 undo 副本
        s.restoreDetailed(s.list().first().id)
        val before = s.list().count { it.kind == FileBackupStore.KIND_UNDO }
        assertTrue("这时应有一条撤销副本", before >= 1)

        // 整组回滚：只该退那两条写前备份，撤销副本不被当成第三个落点
        assertEquals("整组回滚应只算两条写前备份", 2, s.restoreFile("x.txt"))
        assertEquals("整组回滚应退到最初的 v0", "v0", f.readText())
    }

    @Test
    fun `删除失败要报失败——文件还在就不能说已回滚`() {
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        // 备份时「原本不存在」
        val id = s.backupBeforeWrite("weird")!!
        // 之后那里出现了一个**目录**（不是文件）：delete() 删不掉非空目录
        val target = File(ws, "weird").apply { mkdirs() }
        File(target, "child.txt").writeText("占用")

        assertEquals(
            "删不掉就该报 DELETE_FAILED，而不是装成功",
            FileBackupStore.RestoreResult.DELETE_FAILED,
            s.restoreDetailed(id, keepCurrent = false)
        )
        assertTrue("文件（目录）确实还在", target.exists())
    }

    @Test
    fun `备份不在了要报 NO_BACKUP`() {
        val dir = tmp()
        val s = store(dir)
        assertEquals(
            FileBackupStore.RestoreResult.NO_BACKUP,
            s.restoreDetailed("1700000000000_1_a.txt")
        )
        assertFalse("不存在的备份不能算成功", s.restore("1700000000000_1_a.txt"))
    }

    @Test
    fun `备份内容丢了要报 COPY_FAILED——不能假装还原`() {
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        val f = File(ws, "b.txt")
        f.writeText("old")
        val id = s.backupBeforeWrite("b.txt")!!
        f.writeText("new")
        // 模拟备份目录被系统清理掉一半：meta 还在，内容被删
        File(File(dir, "bak"), "$id/b.txt").delete()

        assertEquals(
            FileBackupStore.RestoreResult.COPY_FAILED,
            s.restoreDetailed(id)
        )
        assertEquals("失败时不许动当前文件", "new", f.readText())
    }

    @Test
    fun `还原的是备份里的那份内容，逐字节一致`() {
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        val f = File(ws, "c.txt")
        val original = "第一行\n第二行\n\uD83D\uDE00 尾巴\n" + "x".repeat(4096)
        f.writeText(original)
        val id = s.backupBeforeWrite("c.txt")!!
        f.writeText("改坏了")
        assertEquals(FileBackupStore.RestoreResult.OK, s.restoreDetailed(id))
        assertEquals("逐字节还原（含多字节与 emoji）", original, f.readText())
    }

    @Test
    fun `写回后校验不通过要报 VERIFY_FAILED，不许说已还原`() {
        val dir = tmp()
        val ws = workspace(dir)
        // 注入一个恒 false 的比对器：模拟「写完了但内容不对」——磁盘满、写到一半被杀
        // 都是这个形态。正常文件系统上造不出来，所以这条必须靠注入才验得到。
        val s = FileBackupStore(File(dir, "bak"), ws, contentEquals = { _, _ -> false })
        val f = File(ws, "half.txt")
        f.writeText("old")
        val id = s.backupBeforeWrite("half.txt")!!
        f.writeText("new")

        assertEquals(
            "校验不过必须报 VERIFY_FAILED",
            FileBackupStore.RestoreResult.VERIFY_FAILED,
            s.restoreDetailed(id)
        )
        assertFalse("校验不过不能算成功", s.restore(id))
    }

    @Test
    fun `写回失败要报 COPY_FAILED——目标被非空目录占着`() {
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        val f = File(ws, "busy.txt")
        f.writeText("old")
        val id = s.backupBeforeWrite("busy.txt")!!
        // 备份之后，这个路径上换成了一个非空目录：copyTo(overwrite) 删不掉 → 抛异常
        f.delete()
        val target = File(ws, "busy.txt").apply { mkdirs() }
        File(target, "child.txt").writeText("占用")

        assertEquals(
            "写不进去要报 COPY_FAILED",
            FileBackupStore.RestoreResult.COPY_FAILED,
            s.restoreDetailed(id, keepCurrent = false)
        )
    }

    @Test
    fun `老记录没有 kind 字段时按写前备份算`() {
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        val f = File(ws, "old.txt")
        f.writeText("old")
        val id = s.backupBeforeWrite("old.txt")!!
        // 手工抹掉 kind 行，模拟 2026-12-09 之前落的记录
        val meta = File(File(dir, "bak"), "$id.meta")
        meta.writeText(meta.readLines().filterNot { it.startsWith("kind=") }.joinToString("\n"))

        assertEquals(
            "没有 kind 的老记录要当成 write",
            FileBackupStore.KIND_WRITE,
            s.list().first { it.id == id }.kind
        )
        f.writeText("new")
        assertEquals(FileBackupStore.RestoreResult.OK, s.restoreDetailed(id))
        assertEquals("老记录照样能回滚", "old", f.readText())
    }

    @Test
    fun `备份只剩 meta、内容目录没了时不算存在`() {
        // 跨会话撤销靠 has() 决定「按钮还画不画」。只判 meta 会把一条
        // restoreDetailed 必然 COPY_FAILED 的备份说成「可撤」。
        val dir = tmp()
        val ws = workspace(dir)
        val s = store(dir)
        File(ws, "a.txt").writeText("v1")
        val id = s.backupBeforeWrite("a.txt")!!
        assertTrue(s.has(id))

        File(File(dir, "bak"), id).deleteRecursively()
        assertFalse("内容没了，按钮就不该在", s.has(id))
    }

    @Test
    fun `带路径分隔符的备份 id 一律不认`() {
        val dir = tmp()
        val s = store(dir)
        assertFalse("不能让 ../ 逃出备份目录还被当成存在", s.has("../etc/passwd"))
        assertFalse(s.has("a/b"))
        assertFalse(s.has(""))
    }
}
