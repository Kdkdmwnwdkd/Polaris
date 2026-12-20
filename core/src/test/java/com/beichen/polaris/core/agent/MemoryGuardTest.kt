package com.beichen.polaris.core.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * §11.17.6 (2) 长跑内存看门（MemoryGuard）的纯口径。
 *
 * 每条都对着一种「不报错、只是把保护做歪」的坏法：
 *  - 边界差一个百分点 / 拿四舍五入后的百分比比较 → 84.6% 被当 85% 报「告急」；
 *  - 不见迟滞或迟滞不按「连续」算 → 一次 GC 后立刻放行，下一步又冲回告急；
 *  - 脏值当成「很宽裕」→ 一次读不到就把告急档清掉；
 *  - 告急不拦 / 不告急也拦 / 回执没说「不要重试、先收尾」→ 模型换工具继续把堆打满；
 *  - 环形缓冲不封顶 / 峰值随旧点一起丢 → 保护自己变成泄漏源；
 *  - 低内存不收敛或把预算算成 0 → 低内存机先 OOM，或模型什么都看不到；
 *  - reset 没清干净或顺手清了回调 → 上一个用例漏状态，或把保护接线断开。
 */
class MemoryGuardTest {

    private val mb: Long = 1024L * 1024L

    @Before
    fun setUp() {
        MemoryGuard.reset()
        MemoryGuard.onCritical = null
        MemoryGuard.onTrim = null
    }

    @After
    fun tearDown() {
        MemoryGuard.reset()
        MemoryGuard.onCritical = null
        MemoryGuard.onTrim = null
    }

    @Test
    fun `水位分档：69 正常、70 偏紧、84 偏紧、85 告急`() {
        assertEquals(69, MemoryGuard.percentOf(690, 1_000))
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.classify(699, 1_000))
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.classify(700, 1_000))
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.classify(849, 1_000))
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.classify(850, 1_000))
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.classify(1_000, 1_000))
        // 84.6% 不能被四舍五入成 85% 报告急：分类按精确比较，展示才取整。
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.classify(846, 1_000))
        assertEquals(84, MemoryGuard.percentOf(846, 1_000))
        assertEquals(100, MemoryGuard.percentOf(2_000, 1_000))
        // 脏值兜底：不抛、算正常。
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.classify(500, 0))
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.classify(-1, 1_000))
        assertEquals(0, MemoryGuard.percentOf(500, 0))
    }

    @Test
    fun `升档立即生效：告急就拦，偏紧不拦`() {
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.observe(750, 1_000, 1L))
        assertNull("偏紧只记录，不拦", MemoryGuard.intercept())

        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(900, 1_000, 2L))
        val block = MemoryGuard.intercept()
        assertNotNull("告急必须拦", block)
        assertEquals("memory_too_low", block!!.code)
        assertTrue("文案要说清内存告急", "内存告急" in block.message)
        assertTrue("文案要带上百分比", "90%" in block.message)
        assertTrue("文案要说清没执行", "没有执行" in block.message)
        assertTrue("提示必须说不要重试、不要换工具", "不要重试" in block.hint && "不要换工具" in block.hint)
        assertTrue("提示要说先收尾并交给用户已完成的部分", "已完成" in block.hint && "用户" in block.hint)
    }

    @Test
    fun `降档要连续两次确认：一次回落仍拦、第二次才放`() {
        MemoryGuard.observe(900, 1_000, 1L)
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.pressure())

        // 第一次回落（模拟 GC 后）：还在告急，不能立刻放行。
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, 1_000, 2L))
        assertNotNull("一次回落不能解除拦截", MemoryGuard.intercept())

        // 连续第二次仍低：才真的降下来。
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.observe(500, 1_000, 3L))
        assertNull("确认回落后不再拦", MemoryGuard.intercept())
    }

    @Test
    fun `降档期间回升会重置确认次数`() {
        MemoryGuard.observe(900, 1_000, 1L)
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, 1_000, 2L)) // 第 1 次低
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(900, 1_000, 3L)) // 回升 → 清零
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, 1_000, 4L)) // 重新第 1 次低
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.pressure())
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.observe(500, 1_000, 5L)) // 连续第 2 次
        assertNull(MemoryGuard.intercept())
    }

    @Test
    fun `告急降到偏紧也要两次确认，降后按偏紧不拦`() {
        MemoryGuard.observe(900, 1_000, 1L)
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(800, 1_000, 2L))
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.intercept()?.let { MemoryGuard.pressure() })
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.observe(800, 1_000, 3L))
        assertNull("降到偏紧即解除拦截", MemoryGuard.intercept())
    }

    @Test
    fun `脏值不改档也不记采样`() {
        MemoryGuard.observe(900, 1_000, 1L)
        val countBefore = MemoryGuard.sampleCount()
        val curveBefore = MemoryGuard.curve().size

        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(-1, 1_000, 2L))
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, 0, 3L))
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, -100, 4L))
        assertEquals("脏值不能把告急档清掉", MemoryGuard.Pressure.CRITICAL, MemoryGuard.pressure())
        assertNotNull(MemoryGuard.intercept())
        assertEquals("脏值不计数", countBefore, MemoryGuard.sampleCount())
        assertEquals("脏值不进曲线", curveBefore, MemoryGuard.curve().size)
    }

    @Test
    fun `进入告急只回调一次，离开再进入才再回调`() {
        var criticals = 0
        MemoryGuard.onCritical = { criticals++ }

        MemoryGuard.observe(900, 1_000, 1L)
        assertEquals("第一次进告急触发一次", 1, criticals)
        MemoryGuard.observe(950, 1_000, 2L)
        MemoryGuard.observe(1_000, 1_000, 3L)
        assertEquals("持续告急不重复触发", 1, criticals)

        // 连续两次回落到正常 → 离开告急。
        MemoryGuard.observe(400, 1_000, 4L)
        MemoryGuard.observe(400, 1_000, 5L)
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.pressure())
        MemoryGuard.observe(900, 1_000, 6L)
        assertEquals("再次进入告急再触发", 2, criticals)
    }

    @Test
    fun `曲线环形上限 240：旧的被顶掉，峰值不丢`() {
        for (i in 1..250) {
            // 第 200 次水位最高（98%），之后掉回 10%。
            val used = if (i == 200) 980L else 100L
            MemoryGuard.observe(used, 1_000, i.toLong())
        }
        assertEquals(250L, MemoryGuard.sampleCount())
        val curve = MemoryGuard.curve()
        assertEquals("曲线自身必须有上限", MemoryGuard.HISTORY_CAP, curve.size)
        assertEquals("最旧的是第 11 次", 11L, curve.first().atMonoMs)
        assertEquals("最新的是第 250 次", 250L, curve.last().atMonoMs)
        assertEquals("峰值不随旧点被顶掉", 98, MemoryGuard.peakPercent())
        assertEquals(10, MemoryGuard.lastPercent())
    }

    @Test
    fun `每 120 次采样触发一次长跑自净化`() {
        var trims = 0
        MemoryGuard.onTrim = { trims++ }
        for (i in 1..119) MemoryGuard.observe(100, 1_000, i.toLong())
        assertEquals("未满 120 次不触发", 0, trims)
        MemoryGuard.observe(100, 1_000, 120L)
        assertEquals("第 120 次触发一次", 1, trims)
        for (i in 121..239) MemoryGuard.observe(100, 1_000, i.toLong())
        assertEquals("两次之间不触发", 1, trims)
        MemoryGuard.observe(100, 1_000, 240L)
        assertEquals("第 240 次再触发一次", 2, trims)
    }

    @Test
    fun `summary 说人话，reset 清状态但保留回调`() {
        assertEquals("尚未采样", MemoryGuard.summary())

        MemoryGuard.observe(900, 1_000, 1L)
        val text = MemoryGuard.summary()
        assertTrue("要有当前百分比", "堆 90%" in text)
        assertTrue("要有峰值", "峰值 90%" in text)
        assertTrue("要有档位人话", "告急" in text)
        assertTrue("要有采样次数", "采样 1 次" in text)

        var criticals = 0
        MemoryGuard.onCritical = { criticals++ }
        MemoryGuard.reset()
        assertEquals("尚未采样", MemoryGuard.summary())
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.pressure())
        assertNull(MemoryGuard.intercept())
        assertTrue(MemoryGuard.curve().isEmpty())
        assertEquals(0L, MemoryGuard.sampleCount())
        assertEquals(0, MemoryGuard.peakPercent())

        // reset 不动接线：再进告急仍会回调。
        MemoryGuard.observe(900, 1_000, 2L)
        assertEquals("reset 后回调仍在", 1, criticals)
    }

    @Test
    fun `低内存机型自动收敛：堆上限 256MB 以内取 3 成，其余原样`() {
        assertTrue(MemoryGuard.isLowRam(256 * mb))
        assertTrue(MemoryGuard.isLowRam(192 * mb))
        assertFalse("超过 256MB 不算低内存", MemoryGuard.isLowRam(256 * mb + 1))
        assertFalse("读不到不算低内存", MemoryGuard.isLowRam(0))
        assertFalse(MemoryGuard.isLowRam(-1))

        assertEquals(14_400, MemoryGuard.convergeBudget(24_000, 256 * mb))
        assertEquals(24_000, MemoryGuard.convergeBudget(24_000, 257 * mb))
        assertEquals("未知堆上限不砍预算", 24_000, MemoryGuard.convergeBudget(24_000, 0))
        assertEquals("极小预算也不能算成 0", 1, MemoryGuard.convergeBudget(1, 100 * mb))
        assertEquals(0, MemoryGuard.convergeBudget(0, 100 * mb))
    }

    @Test
    fun `sample 现场采样：计数加一、曲线带时间戳`() {
        val p = MemoryGuard.sample(123L)
        assertNotNull(p)
        assertEquals(1L, MemoryGuard.sampleCount())
        val last = MemoryGuard.curve().last()
        assertEquals(123L, last.atMonoMs)
        assertTrue("堆上限应为正", last.maxBytes > 0L)
        assertTrue("百分比应在 0..100", last.percent in 0..100)
    }
}
