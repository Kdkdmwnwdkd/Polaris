package com.beichen.polaris.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 记忆库的四条数据安全判据。
 *
 * 为什么单独一份：这 7 天记忆层改过 10 次，其中一次提交叫「别让『更新记忆』
 * 变成删记忆」——真的丢过数据。功能测试（写得进、搜得到）全绿也挡不住这类事故，
 * 因为丢数据的那一刻，剩下的条目看起来一切正常。
 *
 * 四条对应四种丢法：
 *  1. 更新时先删后写 → 总条数变少；
 *  2. 更新非法输入时写了一半 → 原文没了、新文也没进去；
 *  3. 并发写互相覆盖 → 条数比调用次数少；
 *  4. 封顶时淘汰错人 → 该留的被删、最旧的反而活着。
 */
class MemoryStoreSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 同一个目录既给 store 用，也给「重开一次读盘」用。 */
    private fun newDir(): File = tmp.newFolder()

    // —— 1. 更新不删：原地替换，总条数不变 ——

    @Test
    fun `更新是原地替换 总条数不增不减`() {
        val s = MemoryStore(newDir())
        val a = s.add("喜欢喝美式咖啡", kind = "preference")
        val b = s.add("住在北京市朝阳区", kind = "fact")
        val c = s.add("每天七点起床", kind = "fact")
        assertEquals(3, s.totalSize())

        val ok = s.update(b.id, "住在北京市朝阳区望京街道", salience = 8, tags = listOf("住址"))
        assertTrue("更新应成功", ok)

        assertEquals("更新不能改变条数", 3, s.totalSize())
        assertEquals("有效条数也不能变", 3, s.size())
        val after = s.snapshot().first { it.id == b.id }
        assertEquals("内容要换成新的", "住在北京市朝阳区望京街道", after.content)
        assertEquals("id 不能换", b.id, after.id)
        assertEquals("createdAt 不能丢", b.createdAt, after.createdAt)
        assertEquals("重要度要写进去", 8, after.salience)
        // 其余两条原封不动
        assertNotNull(s.snapshot().firstOrNull { it.id == a.id })
        assertNotNull(s.snapshot().firstOrNull { it.id == c.id })
    }

    // —— 2. 更新失败不半途：拒收就是拒收，内存和磁盘都不许动 ——

    @Test
    fun `空白内容被拒收 原文与条数都不动`() {
        val dir = newDir()
        val s = MemoryStore(dir)
        val item = s.add("护照放在书房第二个抽屉", kind = "fact")
        val before = s.totalSize()

        assertFalse("空白内容必须拒收", s.update(item.id, "   \n  ", salience = 9, tags = emptyList()))

        assertEquals("条数不能变", before, s.totalSize())
        val after = s.snapshot().first { it.id == item.id }
        assertEquals("原文必须还在", "护照放在书房第二个抽屉", after.content)
        assertEquals("重要度不能被改", item.salience, after.salience)

        // 磁盘上也不能是半截：重开一个 store 读同一个目录
        val reread = MemoryStore(dir)
        assertEquals("落盘内容必须是原文", "护照放在书房第二个抽屉",
            reread.snapshot().first { it.id == item.id }.content)
    }

    @Test
    fun `不存在的 id 更新返回 false 且不新增`() {
        val s = MemoryStore(newDir())
        s.add("一条真实的记忆", kind = "note")
        val before = s.totalSize()
        assertFalse(s.update("no-such-id", "无中生有", salience = 5, tags = emptyList()))
        assertEquals("不能因为更新失败反而多出一条", before, s.totalSize())
    }

    // —— 3. 并发写不丢：8 线程各写各的，一条都不能少 ——

    @Test
    fun `并发写入不丢条目`() {
        val dir = newDir()
        val s = MemoryStore(dir)
        val threads = 8
        val perThread = 25
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) { t ->
            pool.execute {
                start.await()
                repeat(perThread) { i ->
                    // 内容互不包含、互不相似：只考并发，不考去重
                    s.add("并发写入·线程$t·序号${i.toString().padStart(2, '0')}·独立内容", kind = "note")
                }
                done.countDown()
            }
        }
        start.countDown()
        assertTrue("8 个线程 10 秒内应跑完", done.await(10, TimeUnit.SECONDS))
        pool.shutdown()

        assertEquals("写多少条就该有多少条", threads * perThread, s.totalSize())
        assertEquals("全部有效", threads * perThread, s.size())
        // 落盘也必须是完整的：并发下 persist 用的是同一份快照，不能出现半截数组
        val reread = MemoryStore(dir)
        assertEquals("重读条数一致", threads * perThread, reread.totalSize())
    }

    // —— 4. 封顶淘汰最旧：先牺牲最不痛的，留下的必须是最新的 ——

    @Test
    fun `超过上限淘汰最旧 且钉住的不动`() {
        val s = MemoryStore(newDir())
        val pinned = s.add("钉住：我对花生过敏", kind = "fact", pinned = true, salience = 3)
        val total = MemoryStore.MAX_ITEMS + 20
        // 每条间隔 1ms：createdAt 不同，淘汰顺序才是确定的「最旧」
        repeat(total) { i ->
            s.add("第${(i + 1).toString().padStart(4, '0')}条记忆·互不相同的内容", kind = "note")
            Thread.sleep(1)
        }

        assertEquals("封顶后就是上限条数（钉住那条也在里面）", MemoryStore.MAX_ITEMS, s.totalSize())
        val contents = s.activeContents()
        assertTrue("钉住的那条不能被淘汰", contents.contains(pinned.content))
        assertTrue("最新的要在", contents.contains("第${total.toString().padStart(4, '0')}条记忆·互不相同的内容"))
        assertFalse("最旧的要被淘汰", contents.contains("第0001条记忆·互不相同的内容"))
        assertFalse("次旧的也要被淘汰", contents.contains("第0002条记忆·互不相同的内容"))
    }
}
