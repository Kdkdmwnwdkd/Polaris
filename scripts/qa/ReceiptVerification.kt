import com.beichen.polaris.core.agent.RunReceipt

/**
 * 成本小票 harness（总表 §11.21.5，2026-12-10）。
 *
 * 验的不是「会不会算」，而是**念出来像不像人话、有没有把不确定说成确定**。
 * 单测已经把每个分支钉过一遍；这里再跑一遍的理由是端到端：真实模型名、真实用量、
 * 真实流量，从 `RunReceipt.of` 一路到那句要显示在屏幕上的字符串。中间只要有人
 * 改了单位的换算方向（元→美元、MB→KB），单测可能各自还对，整句已经错了。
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

/** 典型一轮：3 步、41 秒、2 万入 2 千出、一张 2.1MB 截图。 */
private fun typical() = RunReceipt.of(
    steps = 3,
    elapsedMs = 41_000,
    promptTokens = 20_000,
    completionTokens = 2_000,
    modelId = "deepseek-chat",
    trafficBytes = 2_200_000
)

fun main() {
    println("[receipt] 成本小票的诚实性")

    check("R-1 典型一轮整句读得通") {
        assertEquals(
            "整句",
            "这轮 3 步 · 41 秒 · 约 0.05 元 · 2.1 MB",
            typical()
        )
    }

    check("R-2 闲聊不弹小票") {
        // 1 步、3 秒、两百 tokens：用户不需要知道这轮花了 3 厘钱。
        assertEquals(
            "不该出现",
            null,
            RunReceipt.of(1, 3_000, 120, 80, "deepseek-chat")
        )
    }

    check("R-3 没牌价的模型说未知，不说免费") {
        val line = RunReceipt.of(3, 5_000, 9_000, 900, "acme-private-1")
        assertTrue("要说未知", line != null && "费用未知" in line)
        val text = line!!
        assertTrue("要带模型名", "acme-private-1" in text)
        assertTrue("不许说免费", "免费" !in text)
    }

    check("R-4 没牌价又没用量，不出现") {
        assertEquals("无可说", null, RunReceipt.of(1, 2_000, 0, 0, "acme-private-1"))
    }

    check("R-5 三厘钱不写成 0.00 元") {
        val line = RunReceipt.of(3, 2_000, 5_000, 0, "deepseek-chat")!!
        assertTrue("要有说法", "不到 1 分钱" in line)
        assertTrue("不许 0.00", "0.00" !in line)
    }

    check("R-6 耗时没记到就不提秒数") {
        val line = RunReceipt.of(3, 0, 20_000, 2_000, "deepseek-chat")!!
        assertTrue("不许出现秒", "秒" !in line)
    }

    check("R-7 超过一分钟按分秒说") {
        val line = RunReceipt.of(3, 130_000, 20_000, 2_000, "deepseek-chat")!!
        assertTrue("2 分 10 秒", "2 分 10 秒" in line)
    }

    check("R-8 没有工具步数说没有执行动作") {
        val line = RunReceipt.of(0, 30_000, 20_000, 2_000, "deepseek-chat")!!
        assertTrue("不许写 0 步", "0 步" !in line)
        assertTrue("要说没有执行动作", "没有执行动作" in line)
    }

    check("R-9 没有流量就不提流量") {
        val line = RunReceipt.of(3, 41_000, 20_000, 2_000, "deepseek-chat", 0)!!
        assertTrue("不许出现字节单位", " B" !in line && "KB" !in line && "MB" !in line)
    }

    check("R-10 流量按量级换单位") {
        assertTrue("800 B", "800 B" in RunReceipt.of(3, 1_000, 20_000, 2_000, "deepseek-chat", 800)!!)
        assertTrue("5 KB", "5 KB" in RunReceipt.of(3, 1_000, 20_000, 2_000, "deepseek-chat", 5_120)!!)
        assertTrue(
            "3.0 MB",
            "3.0 MB" in RunReceipt.of(3, 1_000, 20_000, 2_000, "deepseek-chat", 3_145_728)!!
        )
    }

    check("R-11 美元不许当元写") {
        // 100 万输入 tokens：0.27 美元 ≈ 1.94 元。若忘了乘汇率会写 0.3 元（差七倍）。
        val line = RunReceipt.of(3, 1_000, 1_000_000, 0, "deepseek-chat")!!
        assertTrue("要按 7.2 折算", "约 1.9 元" in line)
        assertTrue("不许直接写美元数字", "0.27 元" !in line)
    }

    check("R-12 二十秒是打扰的门槛，差一毫秒不说") {
        assertTrue("正好 20 秒要说", RunReceipt.shouldShow(1, 20_000, 0.0, 100))
        assertTrue("19.999 秒不说", !RunReceipt.shouldShow(1, 19_999, 0.0, 100))
    }

    check("R-13 两步是打扰的门槛，一步不说") {
        assertTrue("两步要说", RunReceipt.shouldShow(2, 1_000, 0.0, 100))
        assertTrue("一步不说", !RunReceipt.shouldShow(1, 1_000, 0.0, 100))
    }

    check("R-14 未知价格但用了 tokens，必须说") {
        // 「算不出钱」不等于「没花钱」：把它伪装成免费是最坏的一种沉默。
        assertTrue("要出现", RunReceipt.shouldShow(1, 1_000, null, 1))
        assertTrue("零用量才不出现", !RunReceipt.shouldShow(1, 1_000, null, 0))
    }

    check("R-15 重来一轮：流量只算这次发的截图") {
        // 屏幕上还挂着上一版尝试的两张卡（c1、c2），这次只发了 c9。
        val cards = listOf("c1" to 2_000_000L, "c2" to 1_500_000L, "c9" to 2_200_000L)
        val traffic = RunReceipt.traffic(cards, setOf("c9"))
        assertEquals("只算本轮", 2_200_000L, traffic)
        val line = RunReceipt.of(3, 41_000, 20_000, 2_000, "deepseek-chat", traffic)!!
        assertTrue("读作 2.1 MB", "2.1 MB" in line)
        assertTrue("不许把上一次的 5.6 MB 算进来", "5.6 MB" !in line)
    }

    check("R-16 重来但这次没发截图：不提流量，也不写 0 B") {
        val traffic = RunReceipt.traffic(listOf("old1" to 900_000L), setOf("t1"))
        assertEquals("上一版的卡不算", 0L, traffic)
        val line = RunReceipt.of(3, 41_000, 20_000, 2_000, "deepseek-chat", traffic)!!
        assertTrue("不许出现字节单位", " B" !in line && "KB" !in line && "MB" !in line)
    }

    println("[receipt] PASS=$pass FAIL=$fail")
    if (fail > 0) System.exit(1)
}
