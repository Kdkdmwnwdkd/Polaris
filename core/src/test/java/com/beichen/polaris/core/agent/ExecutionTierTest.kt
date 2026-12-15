package com.beichen.polaris.core.agent

import com.beichen.polaris.core.llm.ModelPricing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.5 ① 两档执行取向的判据。
 *
 * 每条都对着一种「看起来正常、其实说错了」：档位映射写反（稳档其实没开计划模式）、
 * 未知价格按 0 报「不到 1 分钱」、没有上轮用量照算、把不可估的时间编出来。
 */
class ExecutionTierTest {

    // deepseek-chat：输入 0.27 美元 / 百万 tokens（ModelPricing 表内）
    private val price = ModelPricing.priceFor("deepseek-chat")!!

    @Test
    fun `计划模式开就是稳档、关就是快档`() {
        assertEquals(ExecutionTier.STEADY, ExecutionTier.fromPlanMode(true))
        assertEquals(ExecutionTier.FAST, ExecutionTier.fromPlanMode(false))
        assertTrue(ExecutionTier.planModeOf(ExecutionTier.STEADY))
        assertFalse(ExecutionTier.planModeOf(ExecutionTier.FAST))
    }

    @Test
    fun `标签与一句话说明成对`() {
        assertEquals("稳", ExecutionTier.labelOf(true))
        assertEquals("快", ExecutionTier.labelOf(false))
        assertTrue(ExecutionTier.summaryOf(true).contains("计划"))
        assertTrue(ExecutionTier.summaryOf(false).contains("直接开始"))
    }

    @Test
    fun `有牌价有上轮用量时按输入侧算估算`() {
        // 10 万输入 tokens × 0.27 美元/百万 × 7.2 = 0.1944 元 → 约 0.19 元
        val q = ExecutionTier.extraRoundQuote(100_000, price)
        assertTrue("要带金额：$q", q.contains("约 0.19 元"))
        assertTrue("要说清是估算：$q", q.contains("估算"))
        assertTrue("要说清不含输出：$q", q.contains("不含输出"))
        assertTrue("要带上参考的输入量：$q", q.contains("100000 tokens"))
    }

    @Test
    fun `不到一分钱不显示成 0 元`() {
        // 1000 tokens × 0.27/百万 × 7.2 ≈ 0.0019 元
        val q = ExecutionTier.extraRoundQuote(1_000, price)
        assertTrue("要说明不到一分钱：$q", q.contains("不到 1 分钱"))
        assertFalse("不能显示 0.00 元：$q", q.contains("0.00"))
    }

    @Test
    fun `没有上一轮用量时明说未知`() {
        val q = ExecutionTier.extraRoundQuote(0, price)
        assertTrue("未知要写未知：$q", q.contains("未知"))
        assertFalse("未知不能说成不到一分钱：$q", q.contains("不到 1 分钱"))
    }

    @Test
    fun `模型没有牌价时明说未知`() {
        val q = ExecutionTier.extraRoundQuote(50_000, null)
        assertTrue("未知要写未知：$q", q.contains("未知"))
        assertTrue("要说清没有牌价：$q", q.contains("牌价"))
        assertFalse("未知不能说成不到一分钱：$q", q.contains("不到 1 分钱"))
    }

    @Test
    fun `本地模型不按 token 计费`() {
        val local = ModelPricing.priceFor("local-llama")!!
        val q = ExecutionTier.extraRoundQuote(50_000, local)
        assertTrue("本地要说免费的原因：$q", q.contains("本地模型"))
        assertFalse("本地不该出现金额：$q", q.contains("元"))
    }

    @Test
    fun `两档报价不编时间`() {
        val q = ExecutionTier.extraRoundQuote(50_000, price)
        assertFalse("不能编秒数：$q", q.contains("秒"))
        assertFalse("不能编分钟：$q", q.contains("分钟"))
        assertFalse("不能编时长：$q", q.contains("耗时"))
    }
}
