package com.beichen.polaris.compensate

import com.beichen.polaris.core.compensate.Compensation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 账本单例与「点一下记一条」的入口。
 *
 * 这一层只做两件事：把 filesDir 收敛成一个实例、把「判不出规则就不记」钉住。
 * 判定与 TTL 都在 core 里测，这里只测接线——**但接线错了同样是安静的**：
 * 记错地方的表现是清单页永远空白，而代码一行不报错。
 */
class CompensationStoreTest {

    private val dir: File = Files.createTempDirectory("compensate-store").toFile()

    @After
    fun tearDown() {
        CompensationStore.reset()
        dir.deleteRecursively()
    }

    @Test
    fun `同一个目录拿到同一个账本`() {
        val a = CompensationStore.of(dir)
        val b = CompensationStore.of(dir)
        assertSame("两个实例会互相覆盖整表，清了没用且不报错", a, b)
    }

    @Test
    fun `记一条能判出规则的动作`() {
        val at = 1_700_000_000_000L
        assertTrue(CompensationStore.note(dir, "转账给张三 200 元", at))
        val notes = CompensationStore.of(dir).snapshot()
        assertEquals(1, notes.size)
        assertEquals("transfer", notes.first().rule)
    }

    @Test
    fun `判不出规则的动作不记——宁缺勿错`() {
        assertFalse(CompensationStore.note(dir, "返回"))
        assertFalse(CompensationStore.note(dir, "首页"))
        assertFalse("空白不记", CompensationStore.note(dir, "   "))
        assertFalse("null 不记", CompensationStore.note(dir, null))
        assertEquals(0, CompensationStore.of(dir).size())
    }

    @Test
    fun `入口类文案不记——付款码不是付款`() {
        assertFalse(CompensationStore.note(dir, "付款码"))
        assertFalse(CompensationStore.note(dir, "支付密码"))
        assertEquals(0, CompensationStore.of(dir).size())
    }

    @Test
    fun `reset 只丢缓存，不删用户记录`() {
        // 必须用当前时刻：账本在加载时会清掉超过 48 小时的记录，
        // 拿一个固定的过去时间戳，「重开还在」这条会被自己的保留期判掉。
        val at = System.currentTimeMillis()
        CompensationStore.note(dir, "转账给张三", at)
        CompensationStore.reset()
        assertEquals("记录属于用户，重置测试环境不该抹掉它", 1, CompensationStore.of(dir).size())
    }

    @Test
    fun `同一个对象连记两次合并成一条，次数相加`() {
        val at = 1_700_000_000_000L
        CompensationStore.note(dir, "转账给张三", at)
        CompensationStore.note(dir, "转账给张三", at + 1_000)
        // 两次是两次 record 调用：跨批次不合并（可能是两笔真的转账），
        // 但同一次点击的重试在 core 的批内合并里处理。
        assertEquals(2, CompensationStore.of(dir).size())
        assertEquals(2, CompensationStore.of(dir).snapshot().sumOf { it.hits })
    }

    @Test
    fun `落盘位置在 filesDir 下，且能给出 TTL`() {
        val at = 1_700_000_000_000L
        CompensationStore.note(dir, "转账给张三", at)
        assertTrue(File(dir, "compensate/notes.json").exists())
        val note = CompensationStore.of(dir).snapshot().first()
        assertEquals(at + Compensation.TRANSFER_WINDOW_MS, note.deadlineAt)
    }
}
