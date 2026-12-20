/**
 * §11.17.6 (1) harness：过热保护（ThermalGuard + 执行器接线 + 系统监听）。
 *
 * 单测钉每条规则的口径；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：三档映射与升温立即生效 / 降温迟滞 60 秒 / 冷却计时 /
 *    脏值夹紧与人话 / 限速等待与停档拦截；
 *  - 接线（读源码）：执行器先拦截再限速等待（排审批前、等待在计时前、等人工具不等待）、
 *    app 层 ThermalWatcher 注册系统监听（API 29 守卫 + 启动先读一次）、
 *    BootSequence 有 THERMAL_WATCH 步、AppGraph 登记、回合入口不清它、零 Android。
 */
import com.beichen.polaris.core.agent.ThermalGuard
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

private fun read(path: String): String = File(path).readText()

fun main() {
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("T-01 三档映射与升温立即生效：3 只限速、4 才停") {
        ThermalGuard.reset()
        assertEquals(ThermalGuard.Tier.NORMAL, ThermalGuard.tierOf(0))
        assertEquals(ThermalGuard.Tier.NORMAL, ThermalGuard.tierOf(1))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tierOf(2))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tierOf(3))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tierOf(4))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tierOf(6))

        assertEquals(3, ThermalGuard.observe(3, 1_000L))
        assertEquals("严重过热只限速不停", ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
        assertNull("3 档不该拦", ThermalGuard.intercept())
        assertEquals(4, ThermalGuard.observe(4, 2_000L))
        assertEquals(ThermalGuard.Tier.STOP, ThermalGuard.tier())
    }

    check("T-02 降温迟滞：差 1 毫秒不降、满 60 秒才降") {
        ThermalGuard.reset()
        ThermalGuard.observe(4, 0L)
        assertEquals("开始冷却计时，生效仍 4", 4, ThermalGuard.observe(2, 10_000L))
        assertEquals(4, ThermalGuard.observe(2, 10_000L + 59_999L))
        assertNotNull("冷却期间继续拦", ThermalGuard.intercept())
        assertEquals("满 60 秒降到 2", 2, ThermalGuard.observe(2, 10_000L + 60_000L))
        assertEquals(ThermalGuard.Tier.THROTTLE, ThermalGuard.tier())
        assertNull("降到限速后放行", ThermalGuard.intercept())
        assertEquals(400L, ThermalGuard.paceMs())
    }

    check("T-03 冷却计时：回升到原档清零、同低档重复上报不重置") {
        ThermalGuard.reset()
        ThermalGuard.observe(4, 0L)
        ThermalGuard.observe(2, 1_000L)
        ThermalGuard.observe(4, 30_000L) // 回升 → 计时清零
        ThermalGuard.observe(2, 31_000L)
        assertEquals(4, ThermalGuard.observe(2, 31_000L + 59_999L))
        assertEquals(2, ThermalGuard.observe(2, 31_000L + 60_000L))

        ThermalGuard.reset()
        ThermalGuard.observe(4, 0L)
        ThermalGuard.observe(2, 1_000L)
        ThermalGuard.observe(2, 31_000L) // 同一低档重复上报：不重置
        assertEquals("按第一次低档的时刻算", 2, ThermalGuard.observe(2, 61_000L))
    }

    check("T-04 脏值夹到 0–6，人话每档一个说法") {
        ThermalGuard.reset()
        assertEquals(0, ThermalGuard.clampStatus(-5))
        assertEquals(6, ThermalGuard.clampStatus(42))
        assertEquals(0, ThermalGuard.observe(-1, 1_000L))
        assertEquals("正常", ThermalGuard.describeStatus(-1))
        assertEquals(6, ThermalGuard.observe(42, 2_000L))
        assertEquals("关机临界高温", ThermalGuard.describeStatus(42))
        val labels = (0..6).map { ThermalGuard.describeStatus(it) }
        assertEquals("每档说法互不相同", 7, labels.toSet().size)
        assertEquals("轻微发热", labels[1])
        assertEquals("危急高温", labels[4])
    }

    check("T-05 限速等待 400/1500 与停档拦截：只拦停档、文案说清不是模型不行") {
        ThermalGuard.reset()
        assertEquals("正常不等", 0L, ThermalGuard.paceMs())
        ThermalGuard.observe(2, 1_000L)
        assertEquals(400L, ThermalGuard.paceMs())
        ThermalGuard.observe(3, 2_000L)
        assertEquals(1_500L, ThermalGuard.paceMs())
        assertNull("限速档不拦", ThermalGuard.intercept())
        ThermalGuard.observe(4, 3_000L)
        assertEquals("停档不靠等待", 0L, ThermalGuard.paceMs())
        val block = ThermalGuard.intercept()
        assertNotNull("危急档必须拦", block)
        assertEquals("thermal_too_hot", block!!.code)
        assertTrue("文案说清温度过高", "温度过高" in block.message)
        assertTrue("文案说清没执行", "没有执行" in block.message)
        assertTrue("提示说清不是模型不行", "不是模型不行" in block.hint)
        assertTrue("提示说清不要重试、不要换工具", "不要重试" in block.hint && "不要换工具" in block.hint)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("T-06 执行器接线：先过热拦截（在审批与时间窗前），执行前再热限速等待（等人工具不等、等待在计时前）") {
        val exec = read("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt")
        assertTrue("缺过热拦截", "ThermalGuard.intercept()?.let { block ->" in exec)
        assertTrue("拦截要翻成 ToolResult.fail 并带 block.code", "ToolResult.fail(block.code, block.message, block.hint)" in exec)
        assertTrue("拦截分支要回传 code", "code = block.code" in exec)
        assertTrue("缺热限速等待", "ThermalGuard.paceMs()" in exec)
        assertTrue("等待必须真的挂起 delay（不许忙等）", "import kotlinx.coroutines.delay" in exec && "delay(paceMs)" in exec)
        assertTrue("等人工具不热限速", "!ToolBudget.awaitsUserOf(tool)" in exec)

        val thermalAt = exec.indexOf("ThermalGuard.intercept()")
        val approvalAt = exec.indexOf("if (tool.needsApprovalFor(call.arguments))")
        val windowAt = exec.indexOf("ActionWindow.intercept(")
        assertTrue("过热拦截要排在审批之前（不白弹卡）", thermalAt in 1 until approvalAt)
        assertTrue("过热拦截要排在动作时间窗之前", thermalAt in 1 until windowAt)
        val paceAt = exec.indexOf("ThermalGuard.paceMs()")
        val startAt = exec.indexOf("val start = System.currentTimeMillis()")
        assertTrue("限速等待要排在计时之前（等待不算进工具耗时）", paceAt in 1 until startAt)
    }

    check("T-07 app 层 ThermalWatcher：API 29 守卫、注册系统监听、启动先读一次、失败留痕不挡启动") {
        val w = read("app/src/main/java/com/beichen/polaris/automation/ThermalWatcher.kt")
        assertTrue("缺 API 29 守卫（低于 Android 10 没有热状态接口）", "Build.VERSION.SDK_INT < Build.VERSION_CODES.Q" in w)
        assertTrue("必须注册系统热状态监听", "addThermalStatusListener" in w)
        assertTrue("启动当下要先读一次当前状态（别等下一次变化）", "currentThermalStatus" in w)
        assertTrue("必须把状态喂给 ThermalGuard.observe", "ThermalGuard.observe(" in w)
        assertTrue("时间源要用 Monotonic", "Monotonic.nowMs()" in w)
        assertTrue("注册失败要兜住（不挡启动）", "runCatching" in w && "onFailure" in w)
    }

    check("T-08 启动接线：BootSequence 有 THERMAL_WATCH 步，装在 AUTO_BACKUP 之后、DEVICE_PROBE 之前") {
        val boot = read("app/src/main/java/com/beichen/polaris/startup/BootSequence.kt")
        assertTrue("枚举缺 THERMAL_WATCH", "THERMAL_WATCH(\"过热监听\")" in boot)
        assertTrue("when 缺分支", "Step.THERMAL_WATCH -> ThermalWatcher.install(app)" in boot)
        assertTrue("缺 import", "import com.beichen.polaris.automation.ThermalWatcher" in boot)
        val autoAt = boot.indexOf("Step.AUTO_BACKUP ->")
        val thermalAt = boot.indexOf("Step.THERMAL_WATCH ->")
        val probeAt = boot.indexOf("Step.DEVICE_PROBE ->")
        assertTrue("THERMAL_WATCH 要排在 AUTO_BACKUP 之后", autoAt in 1 until thermalAt)
        assertTrue("THERMAL_WATCH 要排在 DEVICE_PROBE 之前（异步画像不能挡它）", thermalAt in 1 until probeAt)
    }

    check("T-09 AppGraph 登记 ThermalGuard（可清场），热状态不随回合清场，reset KDoc 交代用途") {
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 没登记 ThermalGuard", "name = \"ThermalGuard\"" in graph)
        assertTrue("登记没指向 ThermalGuard.reset()", "reset = { ThermalGuard.reset() }" in graph)
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/ThermalGuard.kt")
        assertTrue("reset 的 KDoc 要交代 AppGraph.resetAll 的用途", "AppGraph.resetAll" in core)
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue("热是设备状态，不该在回合入口清掉", "ThermalGuard" !in loop)
    }

    check("T-10 边界：ThermalGuard 零 Android/零依赖、不落盘、不加工具、不改审批") {
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/ThermalGuard.kt")
        assertTrue("ThermalGuard 不许引 android", "import android" !in core)
        assertTrue("ThermalGuard 不许引 kotlinx", "import kotlinx" !in core)
        assertTrue("ThermalGuard 不许写盘", "File(" !in core && "SharedPreferences" !in core)
        val catalog = read("core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt")
        assertTrue("热保护不该往工具面加工具", "thermal" !in catalog.lowercase())
    }

    println("\nTHERMAL-GUARD: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
