/**
 * §11.17.6 (2) harness：长跑内存看门（MemoryGuard + 执行器/预算/看门接线）。
 *
 * 单测钉每条规则的口径；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：水位分档与边界 / 升档立即生效与告急拦截文案 / 降档连续两次确认 /
 *    曲线环形上限与峰值、自净化节拍、告急回调只一次 / 低内存预算收敛；
 *  - 接线（读源码）：执行器每步采样且告急拦截排在审批前、RealAgentLoop 传堆上限
 *    触发低内存收敛、app 层 MemoryWatcher 60 秒底拍并把告急/自净化接到
 *    LeaseRegistry.releaseIdleNow()、BootSequence 有 MEMORY_WATCH 步、AppGraph 登记、
 *    不随回合清场、零 Android / 零依赖 / 不加工具。
 */
import com.beichen.polaris.core.agent.MemoryGuard
import java.io.File

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("期望 $expected，实际 $actual")
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun assertNull(msg: String, v: Any?) {
    if (v != null) throw AssertionError("$msg：期望 null，实际 $v")
}

private fun assertNotNull(msg: String, v: Any?) {
    if (v == null) throw AssertionError(msg)
}

private fun read(path: String): String {
    val f = File(path)
    if (!f.isFile) throw AssertionError("找不到 $path —— 文件改名了？本 harness 失效")
    return f.readText()
}

private fun countOf(src: String, needle: String): Int {
    var n = 0
    var from = 0
    while (true) {
        val at = src.indexOf(needle, from)
        if (at < 0) return n
        n++
        from = at + needle.length
    }
}

fun main() {
    MemoryGuard.reset()
    MemoryGuard.onCritical = null
    MemoryGuard.onTrim = null

    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("M-01 水位分档边界：69 正常、70 偏紧、84 偏紧、85 告急，脏值不误判") {
        MemoryGuard.reset()
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.classify(699, 1_000))
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.classify(700, 1_000))
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.classify(849, 1_000))
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.classify(850, 1_000))
        // 84.6% 不能被四舍五入成「85% 告急」。
        assertEquals("84.6% 仍偏紧", MemoryGuard.Pressure.TIGHT, MemoryGuard.classify(846, 1_000))
        assertEquals(84, MemoryGuard.percentOf(846, 1_000))
        // 脏值：不抛、兜底正常。
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.classify(500, 0))
        assertEquals(MemoryGuard.Pressure.NORMAL, MemoryGuard.classify(-1, 1_000))
        assertEquals(0, MemoryGuard.percentOf(500, -10))
    }

    check("M-02 升档立即生效：告急就拦、偏紧不拦，文案说清不要重试先收尾") {
        MemoryGuard.reset()
        assertEquals(MemoryGuard.Pressure.TIGHT, MemoryGuard.observe(750, 1_000, 1L))
        assertNull("偏紧不拦", MemoryGuard.intercept())
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(900, 1_000, 2L))
        val block = MemoryGuard.intercept()
        assertNotNull("告急必须拦", block)
        assertEquals("memory_too_low", block!!.code)
        assertTrue("说清内存告急", "内存告急" in block.message)
        assertTrue("带上百分比", "90%" in block.message)
        assertTrue("说清没执行", "没有执行" in block.message)
        assertTrue("提示不要重试、不要换工具", "不要重试" in block.hint && "不要换工具" in block.hint)
        assertTrue("提示先收尾并把已完成部分交给用户", "已完成" in block.hint && "用户" in block.hint)
    }

    check("M-03 降档要连续两次确认：GC 后一次回落仍拦、第二次才放，回升会重算") {
        MemoryGuard.reset()
        MemoryGuard.observe(900, 1_000, 1L)
        assertEquals("第一次回落仍告急", MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, 1_000, 2L))
        assertNotNull("一次回落不解除拦截", MemoryGuard.intercept())
        // 回升到告急：确认次数清零。
        MemoryGuard.observe(900, 1_000, 3L)
        assertEquals("回升后重新计数（第 1 次低）", MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, 1_000, 4L))
        assertEquals("连续第 2 次低才放行", MemoryGuard.Pressure.NORMAL, MemoryGuard.observe(500, 1_000, 5L))
        assertNull("连续两次低档才放行", MemoryGuard.intercept())
        // 脏值不改档、不记采样。
        MemoryGuard.observe(900, 1_000, 6L)
        val count = MemoryGuard.sampleCount()
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(-1, 1_000, 7L))
        assertEquals(MemoryGuard.Pressure.CRITICAL, MemoryGuard.observe(500, 0, 8L))
        assertEquals("脏值不计采样", count, MemoryGuard.sampleCount())
        assertNotNull("脏值不能清掉告急档", MemoryGuard.intercept())
    }

    check("M-04 曲线环形上限 240、峰值不丢、每 120 次自净化、告急回调只一次") {
        MemoryGuard.reset()
        MemoryGuard.onCritical = null
        MemoryGuard.onTrim = null
        var criticals = 0
        var trims = 0
        MemoryGuard.onCritical = { criticals++ }
        MemoryGuard.onTrim = { trims++ }
        for (i in 1..250) {
            // 第 200 次最高 98%，其余 10%（第 1 次先进告急再回落也有独立语义，这里用 50% 起）。
            val used = when {
                i == 1 -> 900L  // 进告急
                i == 200 || i == 201 -> 980L
                else -> 500L
            }
            MemoryGuard.observe(used, 1_000, i.toLong())
        }
        assertEquals("曲线自身必须有上限", MemoryGuard.HISTORY_CAP, MemoryGuard.curve().size)
        assertEquals("最旧是第 11 次", 11L, MemoryGuard.curve().first().atMonoMs)
        assertEquals("最新是第 250 次", 250L, MemoryGuard.curve().last().atMonoMs)
        assertEquals("峰值不随旧点被顶掉", 98, MemoryGuard.peakPercent())
        assertEquals("250 次采样触发两次自净化", 2, trims)
        assertTrue("第 1 次进告急 + 第 200 次再进，各一次（第 200/201 持续告急不重复）", criticals == 2)
        assertTrue("summary 带采样次数", "采样 250 次" in MemoryGuard.summary())
    }

    check("M-05 低内存自动收敛：256MB 以内取 3/5、其余原样、下限 1；sample 现场计数") {
        MemoryGuard.reset()
        val mb = 1024L * 1024L
        assertTrue("256MB 算低内存", MemoryGuard.isLowRam(256 * mb))
        assertTrue("超过 256MB 不算低内存", !MemoryGuard.isLowRam(256 * mb + 1))
        assertTrue("读不到不算低内存", !MemoryGuard.isLowRam(0))
        assertEquals(14_400, MemoryGuard.convergeBudget(24_000, 256 * mb))
        assertEquals("超过阈值不收敛", 24_000, MemoryGuard.convergeBudget(24_000, 257 * mb))
        assertEquals("读不到不砍", 24_000, MemoryGuard.convergeBudget(24_000, 0))
        assertEquals("极小预算不能算成 0", 1, MemoryGuard.convergeBudget(1, 100 * mb))
        assertEquals(0, MemoryGuard.convergeBudget(0, 100 * mb))

        val p = MemoryGuard.sample(123L)
        assertNotNull("sample 应返回档位", p)
        assertEquals(1L, MemoryGuard.sampleCount())
        val last = MemoryGuard.curve().last()
        assertEquals(123L, last.atMonoMs)
        assertTrue("堆上限应为正", last.maxBytes > 0L)
        assertTrue("百分比在 0..100", last.percent in 0..100)
        // reset 清状态但保留回调：清了回调等于把保护接线断开。
        var kept = 0
        MemoryGuard.onCritical = { kept++ }
        MemoryGuard.reset()
        assertEquals("尚未采样", MemoryGuard.summary())
        assertNull("reset 后不拦", MemoryGuard.intercept())
        MemoryGuard.observe(900, 1_000, 1L)
        assertEquals("reset 不动回调", 1, kept)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("M-06 执行器接线：每步先采样，告急拦截排在审批与过热拦截之前，回执带 block.code") {
        val exec = read("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt")
        assertTrue("缺每步采样", "MemoryGuard.sample()" in exec)
        assertTrue("缺告急拦截", "MemoryGuard.intercept()?.let { block ->" in exec)
        assertTrue("拦截要翻成 ToolResult.fail 并带 block.code", "ToolResult.fail(block.code, block.message, block.hint)" in exec)
        assertTrue("拦截分支要回传 code", "code = block.code" in exec)
        val sampleAt = exec.indexOf("MemoryGuard.sample()")
        val interceptAt = exec.indexOf("MemoryGuard.intercept()")
        val approvalAt = exec.indexOf("if (tool.needsApprovalFor(call.arguments))")
        val thermalAt = exec.indexOf("ThermalGuard.intercept()")
        assertTrue("采样必须在拦截之前", sampleAt in 1 until interceptAt)
        assertTrue("拦截必须排在审批之前（不白弹卡）", interceptAt in 1 until approvalAt)
        assertTrue("拦截排在过热拦截之前（内存告急先停手）", interceptAt in 1 until thermalAt)
    }

    check("M-07 低内存收敛接线：ContextBudget 走 convergeBudget，loop 两处都传 Runtime.maxMemory()") {
        val budget = read("core/src/main/java/com/beichen/polaris/core/agent/ContextBudget.kt")
        assertTrue("budgetForProvider 缺 maxHeapBytes 参数", "maxHeapBytes: Long = 0L" in budget)
        assertTrue("缺 convergeBudget 调用", "MemoryGuard.convergeBudget(configured, maxHeapBytes)" in budget)
        assertTrue("toolResultLimitChars 必须把堆上限传下去", "budgetForProvider(providerId, budgetTokens, 0, maxHeapBytes)" in budget)
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertEquals("loop 两处预算调用都要传堆上限", 2, countOf(loop, "Runtime.getRuntime().maxMemory()"))
        assertTrue("结果上限处要传堆上限",
            "ContextBudget.toolResultLimitChars(llmProvider().providerId, contextBudgetTokens, Runtime.getRuntime().maxMemory())" in loop)
    }

    check("M-08 app 层 MemoryWatcher：60 秒底拍、告急/自净化接 LeaseRegistry.releaseIdleNow()、reset 清回调") {
        val w = read("app/src/main/java/com/beichen/polaris/automation/MemoryWatcher.kt")
        assertTrue("缺 60 秒底拍常量", "SAMPLE_INTERVAL_MS = 60_000L" in w)
        assertTrue("底拍要真的 delay", "delay(SAMPLE_INTERVAL_MS)" in w)
        assertTrue("底拍要调 MemoryGuard.sample()", "MemoryGuard.sample()" in w)
        assertTrue("缺告急回调", "MemoryGuard.onCritical =" in w)
        assertTrue("缺自净化回调", "MemoryGuard.onTrim =" in w)
        assertEquals("告急与自净化都要提前卸载空闲租约", 2, countOf(w, "runCatching { LeaseRegistry.releaseIdleNow() }"))
        assertTrue("reset 要断开两个回调", "MemoryGuard.onCritical = null" in w && "MemoryGuard.onTrim = null" in w)

        val reg = read("app/src/main/java/com/beichen/polaris/runtime/lease/LeaseRegistry.kt")
        assertTrue("缺 releaseIdleNow", "fun releaseIdleNow(): Int" in reg)
        assertTrue("必须尊重用户的禁用设置", "if (timeout < 0L) continue" in reg)
        assertTrue("读不出引用数按有人用处理（不抢）", "getOrDefault(1) > 0" in reg)
        assertTrue("必须尊重安全闸门", "getOrDefault(false)" in reg)
        assertTrue("没注册释放器的跳过", "idleReleasers[lease.id] ?: continue" in reg)
        assertTrue("只统计成功的释放", ".onSuccess { released++ }" in reg)
    }

    check("M-09 启动与清场接线：BootSequence 有 MEMORY_WATCH 步，AppGraph 登记，不随回合清场") {
        val boot = read("app/src/main/java/com/beichen/polaris/startup/BootSequence.kt")
        assertTrue("枚举缺 MEMORY_WATCH", "MEMORY_WATCH(\"内存看门\")" in boot)
        assertTrue("when 缺分支", "Step.MEMORY_WATCH -> MemoryWatcher.install()" in boot)
        assertTrue("缺 import", "import com.beichen.polaris.automation.MemoryWatcher" in boot)
        val leaseAt = boot.indexOf("LEASE(\"租约回收节拍\")")
        val memoryAt = boot.indexOf("MEMORY_WATCH(\"内存看门\")")
        val probeAt = boot.indexOf("DEVICE_PROBE(\"设备画像\")")
        assertTrue("MEMORY_WATCH 要在 LEASE 之后（租约已登记）", leaseAt in 1 until memoryAt)
        assertTrue("MEMORY_WATCH 要在 DEVICE_PROBE 之前", memoryAt in 1 until probeAt)

        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 没登记 MemoryGuard", "name = \"MemoryGuard\"" in graph)
        assertTrue("没指向 MemoryGuard.reset()", "reset = { MemoryGuard.reset() }" in graph)
        assertTrue("AppGraph 没登记 MemoryWatcher", "name = \"MemoryWatcher\"" in graph)
        assertTrue("没指向 MemoryWatcher.reset()", "reset = { MemoryWatcher.reset() }" in graph)

        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue("内存是设备状态，不该在回合入口清场", "MemoryGuard" !in loop)
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/MemoryGuard.kt")
        assertTrue("reset 的 KDoc 要交代 AppGraph.resetAll 的用途", "AppGraph.resetAll" in core)
    }

    check("M-10 边界：MemoryGuard 零 Android / 零依赖、不落盘、不加工具") {
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/MemoryGuard.kt")
        assertTrue("MemoryGuard 不许引 android", "import android" !in core)
        assertTrue("MemoryGuard 不许引 kotlinx", "import kotlinx" !in core)
        assertTrue("MemoryGuard 必须零 import（独立可编译）", "import " !in core)
        assertTrue("MemoryGuard 不许写盘", "File(" !in core && "SharedPreferences" !in core)
        val catalog = read("core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt")
        assertTrue("内存看门不该往工具面加工具", "memory_too_low" !in catalog.lowercase() && "set_memory_limit" !in catalog.lowercase())
    }

    MemoryGuard.reset()
    MemoryGuard.onCritical = null
    MemoryGuard.onTrim = null
    println("\nMEMORY-GUARD: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
