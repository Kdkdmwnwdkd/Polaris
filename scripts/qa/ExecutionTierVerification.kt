import com.beichen.polaris.core.agent.ExecutionTier
import com.beichen.polaris.core.llm.ModelPricing

/**
 * 执行取向两档 harness（总表 §11.21.5 ①，2026-12-15）。
 *
 * 验的是「两档」不是编出来的：档位与计划模式同一个真源；报价只报能算的输入侧估算，
 * 没牌价/没上轮用量时明说未知，绝不把未知说成 0 分钱，也绝不编时间。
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

fun main() {
    val price = ModelPricing.priceFor("deepseek-chat")!!

    check("T-1 计划模式开=稳档、关=快档（同一个真源）") {
        assertEquals("开", ExecutionTier.STEADY, ExecutionTier.fromPlanMode(true))
        assertEquals("关", ExecutionTier.FAST, ExecutionTier.fromPlanMode(false))
        assertTrue("稳档应开计划模式", ExecutionTier.planModeOf(ExecutionTier.STEADY))
        assertTrue("快档不应开计划模式", !ExecutionTier.planModeOf(ExecutionTier.FAST))
    }

    check("T-2 两枚标签与档位说明") {
        assertEquals("稳", "稳", ExecutionTier.labelOf(true))
        assertEquals("快", "快", ExecutionTier.labelOf(false))
        assertTrue("稳档说明要提到计划", "计划" in ExecutionTier.summaryOf(true))
        assertTrue("快档说明要提到直接开始", "直接开始" in ExecutionTier.summaryOf(false))
    }

    check("T-3 有牌价有上轮用量时按输入侧估算（10 万 tokens ≈ 0.19 元）") {
        val q = ExecutionTier.extraRoundQuote(100_000, price)
        assertTrue("要带金额：$q", "约 0.19 元" in q)
        assertTrue("要说明估算：$q", "估算" in q)
        assertTrue("要说明不含输出：$q", "不含输出" in q)
        assertTrue("要带参考的输入量：$q", "100000 tokens" in q)
    }

    check("T-4 不到一分钱不显示成 0.00 元") {
        val q = ExecutionTier.extraRoundQuote(1_000, price)
        assertTrue("应说不到一分钱：$q", "不到 1 分钱" in q)
        assertTrue("不能出现 0.00：$q", "0.00" !in q)
    }

    check("T-5 没有上一轮用量时明说未知") {
        val q = ExecutionTier.extraRoundQuote(0, price)
        assertTrue("应写未知：$q", "未知" in q)
        assertTrue("不能当免费：$q", "不到 1 分钱" !in q)
        assertTrue("不能当 0 元：$q", "约 0.00" !in q)
    }

    check("T-6 模型没有牌价时明说未知") {
        val q = ExecutionTier.extraRoundQuote(50_000, null)
        assertTrue("应写未知：$q", "未知" in q)
        assertTrue("要提牌价：$q", "牌价" in q)
        assertTrue("不能当免费：$q", "不到 1 分钱" !in q)
    }

    check("T-7 本地模型不按 token 计费") {
        val local = ModelPricing.priceFor("local-llama")!!
        val q = ExecutionTier.extraRoundQuote(50_000, local)
        assertTrue("要说本地模型：$q", "本地模型" in q)
        assertTrue("不应出现金额：$q", "元" !in q)
    }

    check("T-8 报价不编时间") {
        val q = ExecutionTier.extraRoundQuote(50_000, price)
        assertTrue("不能编秒：$q", "秒" !in q)
        assertTrue("不能编分钟：$q", "分钟" !in q)
        assertTrue("不能编耗时：$q", "耗时" !in q)
    }

    println()
    println("TOTAL: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
