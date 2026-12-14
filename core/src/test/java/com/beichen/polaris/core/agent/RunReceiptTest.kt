package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.5 小票的判据。
 *
 * 这一层最容易的错法不是崩，是**说错**：把未知当免费、把 3 厘钱显示成 0.00 元、
 * 把 0 秒写成「瞬间完成」。每一条都在这里钉住。
 */
class RunReceiptTest {

    // deepseek-chat：0.27 / 1.10 美元每百万 tokens（ModelPricing 表内）
    private val model = "deepseek-chat"

    @Test
    fun `多步又慢又花钱的回合，四样都说`() {
        val line = RunReceipt.of(
            steps = 3,
            elapsedMs = 41_000,
            promptTokens = 20_000,
            completionTokens = 2_000,
            modelId = model,
            trafficBytes = 2_200_000
        )
        assertEquals(
            "这轮 3 步 · 41 秒 · 约 0.05 元 · 2.1 MB",
            line
        )
    }

    @Test
    fun `一句话就答完的回合不打扰`() {
        // 1 步、3 秒、几百 tokens：不值得占一行。返回 null 而不是空串。
        assertNull(
            RunReceipt.of(1, 3_000, promptTokens = 120, completionTokens = 80, modelId = model)
        )
    }

    @Test
    fun `价格未知但有用量，要如实说未知并带上模型名`() {
        val line = RunReceipt.of(
            steps = 3,
            elapsedMs = 5_000,
            promptTokens = 9_000,
            completionTokens = 900,
            modelId = "some-private-model"
        )
        assertTrue(line != null)
        assertTrue("没牌价不能说成免费", "费用未知" in line!!)
        assertTrue("要说清是哪个模型没牌价", "some-private-model" in line)
    }

    @Test
    fun `价格未知且一个 token 都没用，不出现`() {
        // 没牌价 + 没用量 = 没什么可说的，不能因为「未知」就强行弹一条。
        assertNull(RunReceipt.of(1, 2_000, 0, 0, "some-private-model"))
    }

    @Test
    fun `三厘钱不说成 0 点 00 元`() {
        // 5000 输入 tokens × 0.27/1M ≈ 0.00135 美元 ≈ 0.0097 元
        val line = RunReceipt.of(3, 2_000, 5_000, 0, model)!!
        assertTrue("极低金额要有自己的说法", "不到 1 分钱" in line)
        assertFalse("不许显示 0.00 元", "0.00" in line)
    }

    @Test
    fun `耗时没记到就不提秒数`() {
        val line = RunReceipt.of(3, 0, 20_000, 2_000, model)!!
        assertFalse("0 秒会被读成瞬间完成", "秒" in line)
    }

    @Test
    fun `超过一分钟按分秒说`() {
        val line = RunReceipt.of(3, 130_000, 20_000, 2_000, model)!!
        assertTrue("2 分 10 秒", "2 分 10 秒" in line)
    }

    @Test
    fun `没有工具步数时说没有执行动作`() {
        val line = RunReceipt.of(0, 30_000, 20_000, 2_000, model)!!
        assertTrue("没有执行动作" in line)
        assertFalse("不许写 0 步", "0 步" in line)
    }

    @Test
    fun `没有流量就不提流量`() {
        val line = RunReceipt.of(3, 41_000, 20_000, 2_000, model, trafficBytes = 0)!!
        assertFalse("0 B 是噪音", "B" in line)
    }

    @Test
    fun `流量按量级换单位`() {
        assertTrue("800 B" in RunReceipt.of(3, 1_000, 20_000, 2_000, model, 800)!!)
        assertTrue("5 KB" in RunReceipt.of(3, 1_000, 20_000, 2_000, model, 5_120)!!)
        assertTrue("3.0 MB" in RunReceipt.of(3, 1_000, 20_000, 2_000, model, 3_145_728)!!)
    }

    @Test
    fun `小数点固定用点号，不随系统语言变`() {
        // 把默认 locale 切到德语再跑：String.format 不带 Locale 时会输出 `0,06`。
        // 这不是理论问题——德语手机上同一句话会变成「约 0,06 元」，看着像另一个数。
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val line = RunReceipt.of(3, 41_000, 25_000, 2_000, model)!!
            assertTrue("小数点是点号", "约 0.06 元" in line)
            assertFalse("不许出现逗号小数", "0,06" in line)
        } finally {
            java.util.Locale.setDefault(old)
        }
    }

    @Test
    fun `美元换成元，不把美元当元写`() {
        // 0.27 美元/百万：100 万输入 tokens 应约 1.94 元，而不是 0.27 元。
        val line = RunReceipt.of(3, 1_000, 1_000_000, 0, model)!!
        assertTrue("按 7.2 折算", "约 1.9 元" in line)
        assertFalse("不许直接写美元数字", "0.27 元" in line)
    }

    @Test
    fun `二十秒是打扰的门槛，差一毫秒不说`() {
        assertTrue(RunReceipt.shouldShow(1, 20_000, 0.0, 100))
        assertFalse(RunReceipt.shouldShow(1, 19_999, 0.0, 100))
    }

    @Test
    fun `两步是打扰的门槛，一步不说`() {
        assertTrue(RunReceipt.shouldShow(2, 1_000, 0.0, 100))
        assertFalse(RunReceipt.shouldShow(1, 1_000, 0.0, 100))
    }

    @Test
    fun `一分钱正好是显示与不显示的边界`() {
        // 恰好 1 分钱：显示出来（用户看到的是「1 分钱」，不是「不到」）。
        val exactly = 0.01 / RunReceipt.USD_TO_CNY
        assertTrue(RunReceipt.shouldShow(1, 1_000, exactly, 100))
    }

    @Test
    fun `流量只算本回合的截图，不把上一版尝试算进来`() {
        // 点「重来」时上一版工具卡还挂在同一轮里。turnToolIds 只含本回合，
        // 老卡（c1、c2）必须被丢掉，否则刚点重来流量就翻倍。
        val cards = listOf("c1" to 300L, "c9" to 500L, "c2" to 200L)
        assertEquals(500L, RunReceipt.traffic(cards, setOf("c9")))
    }

    @Test
    fun `本回合没有工具调用时流量为零`() {
        // 纯问答回合：tail 里若还留着上一轮的卡也不能算。
        val cards = listOf("old" to 9_000L)
        assertEquals(0L, RunReceipt.traffic(cards, emptySet()))
    }

    // ---- §11.21.5 未做项：失败 / 被停止的回合也记账 -------------------------------

    @Test
    fun `被打断的回合开头就说没跑完`() {
        val line = RunReceipt.ofInterrupted(
            steps = 3,
            elapsedMs = 41_000,
            promptTokens = 20_000,
            completionTokens = 2_000,
            modelId = model,
            end = RunReceipt.End.STOPPED
        )!!
        assertTrue("开头要明说没跑完", line.startsWith("这轮没跑完（已停止）："))
        assertTrue("后面的量与完整回合同格式", "3 步 · 41 秒 · 约 0.05 元" in line)
        // 不许与完整回合长得一样（否则用户会把半截任务当完成）。
        assertFalse("不能读成完整回合", line.startsWith("这轮 3 步"))
    }

    @Test
    fun `失败和停止各有各的前缀`() {
        val failed = RunReceipt.ofInterrupted(2, 5_000, 20_000, 2_000, model, RunReceipt.End.FAILED)!!
        assertTrue("失败说清楚是出错了", failed.startsWith("这轮没跑完（出错了）："))
        assertFalse("不能混成停止", "已停止" in failed)
    }

    @Test
    fun `用量没回传不说不到一分钱也不说免费`() {
        val line = RunReceipt.of(
            steps = 3,
            elapsedMs = 10_000,
            promptTokens = 0,
            completionTokens = 0,
            modelId = model,
            usageReported = false
        )!!
        assertTrue("要说清是没回传", "费用未知（用量未回传）" in line)
        assertFalse("0 tokens 不等于不到 1 分钱", "不到 1 分钱" in line)
        assertFalse("更不等于免费", "免费" in line)
    }

    @Test
    fun `用量没回传时没干活就不打扰`() {
        // 1 步、1 秒、无用量：快步失败 / 立刻停止不该多占一行（错误气泡已经说了）。
        assertNull(
            RunReceipt.ofInterrupted(
                1, 1_000, 0, 0, model, RunReceipt.End.FAILED, usageReported = false
            )
        )
    }

    @Test
    fun `用量没回传但跑了两步以上照样要说`() {
        val line = RunReceipt.ofInterrupted(
            2, 1_000, 0, 0, model, RunReceipt.End.STOPPED, usageReported = false
        )
        assertTrue("两步以上要出现", line != null && "用量未回传" in line)
    }

    @Test
    fun `用量没回传时没牌价的模型也按步数门槛说`() {
        // 没牌价 + 没用量，但确实跑了两步：不能因为算不出钱就整条吞掉。
        val line = RunReceipt.of(2, 1_000, 0, 0, "some-private-model", usageReported = false)
        assertTrue("要出现并说未知", line != null && "用量未回传" in line)
    }

    @Test
    fun `被打断但已回传用量照常算钱`() {
        val line = RunReceipt.ofInterrupted(
            2, 5_000, 9_000, 900, "acme-private-1", RunReceipt.End.FAILED
        )!!
        assertTrue("没牌价仍说未知并带模型名", "费用未知（acme-private-1 没有牌价）" in line)
    }
}
