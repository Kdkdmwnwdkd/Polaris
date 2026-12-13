package com.beichen.polaris.core.undo

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 磁盘上的那一条记录（§11.21.3 未做项 ③）。
 *
 * 走真实临时文件，验的是「换一个进程还能读到刚才那条」，而不是「内存里赋值成功了」——
 * 后者证明不了前者，而这个功能的全部意义就在前者。
 */
class FileUndoPersistenceTest {

    private val t0 = 1_700_000_000_000L

    private fun temp(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "polaris-undo-${System.nanoTime()}")
        dir.mkdirs()
        return File(dir, "pending.tab")
    }

    @Test
    fun `写下去再读回来是同一份`() {
        val f = temp()
        val p = FileUndoPersistence(f)
        val r = UndoRecord("b1", "写入 a.txt", t0, t0 + 15_000L, "c1")
        p.save(r)
        assertEquals(r, p.load())
        // 换一个实例 = 换一个进程的视角
        assertEquals(r, FileUndoPersistence(f).load())
    }

    @Test
    fun `clear 之后读不到`() {
        val f = temp()
        val p = FileUndoPersistence(f)
        p.save(UndoRecord("b1", "写入 a.txt", t0, t0 + 15_000L, "c1"))
        p.clear()
        assertNull(p.load())
        assertNull(FileUndoPersistence(f).load())
    }

    @Test
    fun `没有文件时读不到 也不崩`() {
        assertNull(FileUndoPersistence(File(temp().parentFile, "never.tab")).load())
    }

    @Test
    fun `半截文件当没有`() {
        // 进程被杀时最可能的形态就是半截。判不出来就等于恢复出一个空按钮。
        val f = temp()
        f.writeText("v=1\nbackupId=b1\nlabel=写入")
        assertNull(FileUndoPersistence(f).load())
    }

    @Test
    fun `空文件当没有`() {
        val f = temp()
        f.writeText("")
        assertNull(FileUndoPersistence(f).load())
    }
}
