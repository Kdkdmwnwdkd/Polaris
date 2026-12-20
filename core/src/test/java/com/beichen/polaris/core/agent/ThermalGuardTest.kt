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
 * §11.17.6 (1) 过热保护（ThermalGuard）的纯口径。
 *
 * 每条都对着一种「不报错、只是把保护做歪」的坏法：
 *  - 档位边界错（3 当停止 / 4 当限速）→ 要么过热还在烧，要么稍热就停工；
 *  - 降温没有迟滞 → 刚离开危急就放行，下一秒又冲回去，来回翻；
 *  - 冷却计时被重复上报/回升重置错 → 该降不降（永远停工）或提前降（刚缓过来就又烧）；
 *  - 脏状态不夹紧 → 负值/超限值拼出错误说法；
 *  - 停档拦不拦、文案没点明「不是模型不行」→ 模型当成普通失败换工具再试；
 *  - reset 没清计时 → 上一个用例的冷却计时漏到下一个。
 */
class ThermalGuardTest {

    @Before
    fun setUp() = ThermalGuard.reset()

    @After
    fun tearDown() = ThermalGuard.reset()

    @Test
    fun `受热立即升档：0–1 正常、2–3 限速、4–6 停止`() {
        assertEquals(ThermalGuard.Tier.NORMAL, ThermalGuard.tierOf(0))
        assertEquals(ThermalGuard.Tier.NORMAL, ThermalGuard.tierOf(1))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tierOf(2))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tierOf(3))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tierOf(4))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tierOf(5))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tierOf(6))

        // 升温立即生效：第一次上报就生效，不等冷却。
        assertEquals(2, ThermalGuard.observe(2, 1_000L))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
        assertEquals(4, ThermalGuard.observe(4, 2_000L))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tier())
    }

    @Test
    fun `降档要等冷却期满：差 1 毫秒不降、满 60 秒才降`() {
        ThermalGuard.observe(4, 0L)
        // 跌到中度过热：还在冷却计时里，生效档仍是危急（停止）。
        assertEquals(4, ThermalGuard.observe(2, 10_000L))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tier())
        assertNotNull("冷却期间必须继续拦", ThermalGuard.intercept())

        // 差 1 毫秒不算满。
        assertEquals(4, ThermalGuard.observe(2, 10_000L + ThermalGuard.COOL_MS - 1))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tier())

        // 满 60 秒才真的降到中度（限速）。
        assertEquals(2, ThermalGuard.observe(2, 10_000L + ThermalGuard.COOL_MS))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
        assertNull("降到限速后不再拦截", ThermalGuard.intercept())
        assertEquals(ThermalGuard.PACE_MODERATE_MS, ThermalGuard.paceMs())
    }

    @Test
    fun `冷却期间回升到原档会重置计时`() {
        ThermalGuard.observe(4, 0L)
        // 第一次看到低档：开始计时。
        assertEquals(4, ThermalGuard.observe(2, 1_000L))
        // 中间又冲回危急档：计时清零（温度又上去了，不能接着刚才算）。
        assertEquals(4, ThermalGuard.observe(4, 30_000L))
        // 再次回落：从头算 60 秒，而不是接着刚才的 29 秒。
        assertEquals(4, ThermalGuard.observe(2, 31_000L))
        assertEquals(4, ThermalGuard.observe(2, 31_000L + ThermalGuard.COOL_MS - 1))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tier())
        assertEquals(2, ThermalGuard.observe(2, 31_000L + ThermalGuard.COOL_MS))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
    }

    @Test
    fun `同一低档重复上报不重置冷却计时`() {
        ThermalGuard.observe(4, 0L)
        assertEquals(4, ThermalGuard.observe(2, 1_000L))
        // 中间又收到同样的「2」：这不是回升，不该把计时重新开始。
        assertEquals(4, ThermalGuard.observe(2, 31_000L))
        assertEquals(4, ThermalGuard.observe(2, 1_000L + ThermalGuard.COOL_MS - 1))
        assertEquals(2, ThermalGuard.observe(2, 1_000L + ThermalGuard.COOL_MS))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
    }

    @Test
    fun `脏状态被夹到 0–6：负值当正常、超 6 当关机临界`() {
        assertEquals(0, ThermalGuard.clampStatus(-9))
        assertEquals(0, ThermalGuard.clampStatus(-1))
        assertEquals(ThermalGuard.MAX_STATUS, ThermalGuard.clampStatus(99))
        assertEquals(6, ThermalGuard.clampStatus(6))

        assertEquals(0, ThermalGuard.observe(-3, 1_000L))
        assertEquals(ThermalGuard.Tier.NORMAL, ThermalGuard.tier())
        assertEquals("正常", ThermalGuard.describeStatus(-3))

        assertEquals(6, ThermalGuard.observe(99, 2_000L))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tier())
        assertEquals("关机临界高温", ThermalGuard.describeStatus(99))
    }

    @Test
    fun `限速等待只给限速档：中等 400ms、严重 1500ms、正常与停止档 0`() {
        assertEquals(0L, ThermalGuard.paceMs())

        ThermalGuard.observe(2, 1_000L)
        assertEquals(ThermalGuard.PACE_MODERATE_MS, ThermalGuard.paceMs())
        assertEquals(400L, ThermalGuard.paceMs())

        ThermalGuard.observe(3, 2_000L)
        assertEquals(ThermalGuard.PACE_SEVERE_MS, ThermalGuard.paceMs())
        assertEquals(1_500L, ThermalGuard.paceMs())

        // 停止档由 intercept 拦下，不靠「等待」——pace 必须是 0（别把拦截拖成慢放）。
        ThermalGuard.observe(4, 3_000L)
        assertEquals(0L, ThermalGuard.paceMs())
        assertNotNull(ThermalGuard.intercept())

        ThermalGuard.reset()
        ThermalGuard.observe(1, 4_000L)
        assertEquals("轻微发热不限速", 0L, ThermalGuard.paceMs())
        assertNull(ThermalGuard.intercept())
    }

    @Test
    fun `停止档拦截一切调用：读写都拦、文案说清不是模型不行`() {
        ThermalGuard.observe(3, 1_000L)
        assertNull("严重过热只限速，不停", ThermalGuard.intercept())

        ThermalGuard.observe(4, 2_000L)
        val block = ThermalGuard.intercept()
        assertNotNull("危急必须拦", block)
        assertEquals("thermal_too_hot", block!!.code)
        assertTrue("文案要说清温度过高", "温度过高" in block.message)
        assertTrue("文案要说清没执行", "没有执行" in block.message)
        assertTrue("文案要带上档位人话", "危急高温" in block.message)
        assertTrue("提示必须说不要重试、不要换工具", "不要重试" in block.hint && "不要换工具" in block.hint)
        assertTrue("提示必须说不是模型不行", "不是模型不行" in block.hint)
        assertFalse("不能写成模型/能力错误", "能力不可用" in block.hint)

        // 紧急与关机临界同样拦，且说法各不一样。
        ThermalGuard.observe(5, 3_000L)
        assertTrue("紧急高温" in ThermalGuard.intercept()!!.message)
        ThermalGuard.observe(6, 4_000L)
        assertTrue("关机临界高温" in ThermalGuard.intercept()!!.message)
    }

    @Test
    fun `状态人话：每一档各有说法`() {
        val labels = (0..6).map { ThermalGuard.describeStatus(it) }
        assertEquals(labels.size, labels.toSet().size)
        assertTrue(labels.none { it.isBlank() })
        assertEquals("正常", labels[0])
        assertEquals("轻微发热", labels[1])
        assertEquals("中度过热", labels[2])
        assertEquals("严重过热", labels[3])
        assertEquals("危急高温", labels[4])
        assertEquals("紧急高温", labels[5])
        assertEquals("关机临界高温", labels[6])
    }

    @Test
    fun `reset 清干净生效状态与冷却计时`() {
        ThermalGuard.observe(4, 0L)
        assertEquals(4, ThermalGuard.observe(2, 100L)) // 冷却计时已开始
        ThermalGuard.reset()
        assertEquals(0, ThermalGuard.effectiveStatus())
        assertEquals(ThermalGuard.Tier.NORMAL, ThermalGuard.tier())
        assertNull(ThermalGuard.intercept())
        assertEquals(0L, ThermalGuard.paceMs())

        // 计时也必须清掉：reset 后再看到 2 应当立即生效，而不是接着旧的冷却。
        assertEquals(2, ThermalGuard.observe(2, 200L))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
    }

    @Test
    fun `冷却只降一档：危急跌到严重仍要等，降后按新档限速`() {
        ThermalGuard.observe(4, 0L)
        assertEquals(4, ThermalGuard.observe(3, 5_000L))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tier())
        assertEquals(3, ThermalGuard.observe(3, 5_000L + ThermalGuard.COOL_MS))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
        assertEquals(ThermalGuard.PACE_SEVERE_MS, ThermalGuard.paceMs())
    }
}
