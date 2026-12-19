/**
 * §11.19.5 时间资源第三格 harness：动作时间窗（ActionWindow + set_action_window 工具 + 执行器接线）。
 *
 * 单测钉每个函数的口径；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：夹紧 0–1800 与默认值 / 只缩不宽 / 过期不能续命 / 无效窗 / 窗边界 /
 *    只拦写动作与 intercept 回执 / reset 清场 / 目录登记与角色边界；
 *  - 接线（读源码）：ToolExecutor 在执行前调 ActionWindow.intercept 且先于审批与计划门、
 *    loop 回合入口清窗、装配器注册、工具字面量与失败码、AppGraph 登记、零 Android。
 */
import com.beichen.polaris.core.agent.ActionWindow
import com.beichen.polaris.core.agent.ApprovalGrouping
import com.beichen.polaris.core.agent.PermissionRole
import com.beichen.polaris.core.tool.Capability
import com.beichen.polaris.core.tool.ToolCatalog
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

    check("W-01 设窗：秒数夹到 0–1800、省略项取默认（最早 0 / 最晚 1800）") {
        ActionWindow.reset()
        assertEquals(0, ActionWindow.clampEarliest(-5))
        assertEquals(1800, ActionWindow.clampEarliest(9999))
        assertEquals(1, ActionWindow.clampLatest(0))
        assertEquals(1800, ActionWindow.clampLatest(9999))
        assertEquals(ActionWindow.Outcome.Set(0, 1800, 1_000L, 1_801_000L), ActionWindow.set(1_000L, null, null))
        ActionWindow.reset()
        assertEquals(ActionWindow.Outcome.Set(10, 60, 15_000L, 65_000L), ActionWindow.set(5_000L, 10, 60))
        ActionWindow.reset()
        assertEquals(ActionWindow.Outcome.Set(0, 1800, 2_000L, 1_802_000L), ActionWindow.set(2_000L, -100, 9999))
    }

    check("W-02 同一回合只缩不宽；收紧真的生效；过期的窗不能续命") {
        ActionWindow.reset()
        ActionWindow.set(0L, 10, 60) // 10_000 .. 60_000
        assertEquals(
            "放宽到 0..120 要被拒且原窗不动",
            ActionWindow.Outcome.Wider(10, 60, 10_000L, 60_000L),
            ActionWindow.set(0L, 0, 120)
        )
        assertEquals(ActionWindow.Phase.Before(10_000L), ActionWindow.check(0L))
        assertEquals(
            "10..30 落在 10..60 内算收紧",
            ActionWindow.Outcome.Narrowed(10, 60, 10, 30, 10_000L, 30_000L),
            ActionWindow.set(0L, 10, 30)
        )
        assertEquals("收紧后 31 秒真的出窗", ActionWindow.Phase.After(1_000L), ActionWindow.check(31_000L))
        assertEquals(
            "过期的窗再设只会更晚 → 拒（不能续命）",
            ActionWindow.Outcome.Wider(10, 30, 10_000L, 30_000L),
            ActionWindow.set(31_000L, 0, 60)
        )
        assertEquals(ActionWindow.Outcome.Invalid(10, 10), ActionWindow.set(0L, 10, 10))
        assertEquals(ActionWindow.Outcome.Invalid(30, 10), ActionWindow.set(0L, 30, 10))
    }

    check("W-03 窗前等待 / 窗内含两端边界 / 窗后已过；reset 清场后下一回合可重设更宽的窗") {
        ActionWindow.reset()
        assertNull("没设窗没有阶段", ActionWindow.check(0L))
        ActionWindow.set(0L, 10, 60) // 10_000 .. 60_000
        assertEquals(ActionWindow.Phase.Before(10_000L), ActionWindow.check(0L))
        assertEquals(ActionWindow.Phase.Before(1L), ActionWindow.check(9_999L))
        assertEquals("最早那一刻算窗内", ActionWindow.Phase.Within, ActionWindow.check(10_000L))
        assertEquals("最晚那一刻仍算窗内", ActionWindow.Phase.Within, ActionWindow.check(60_000L))
        assertEquals(ActionWindow.Phase.After(1L), ActionWindow.check(60_001L))
        ActionWindow.reset()
        assertNull("reset 后没有窗", ActionWindow.check(0L))
        assertEquals(
            "下一回合可重新设更宽的窗",
            ActionWindow.Outcome.Set(0, 1800, 0L, 1_800_000L),
            ActionWindow.set(0L, 0, 1800)
        )
    }

    check("W-04 只拦写动作：只读与 resume_later 放行；回执写清还差多久、已过多久") {
        ActionWindow.reset()
        assertNull("没设窗不拦", ActionWindow.intercept(0L, "ui_tap", readOnly = false))
        ActionWindow.set(0L, 5, 30) // 5_000 .. 30_000
        val early = ActionWindow.intercept(2_000L, "ui_tap", readOnly = false)
        assertNotNull("窗前的写动作要拦", early)
        assertEquals("action_window_too_early", early!!.code)
        assertTrue("要写清还差 3 秒：${early.message}", "还差 3 秒" in early.message)
        assertTrue("要写清最早是第 5 秒", "5 秒" in early.message)
        assertTrue("要留 resume_later 这条退路", "resume_later" in early.hint)
        assertTrue("要说明这一步没有执行", "没有执行" in early.message)
        assertNull("只读放行（窗没到时也能读屏查状态）", ActionWindow.intercept(0L, "ui_screenshot", readOnly = true))
        assertNull("resume_later 放行（太早先等这条退路）", ActionWindow.intercept(0L, "resume_later", readOnly = false))
        assertNull("窗内写动作放行", ActionWindow.intercept(5_000L, "ui_tap", readOnly = false))
        assertNull("最晚那一刻仍放行", ActionWindow.intercept(30_000L, "ui_tap", readOnly = false))
        val late = ActionWindow.intercept(40_000L, "ui_tap", readOnly = false)
        assertNotNull("窗后的写动作要拦", late)
        assertEquals("action_window_expired", late!!.code)
        assertTrue("要写清已过 10 秒：${late.message}", "已过 10 秒" in late.message)
        assertTrue("要写清最晚是第 30 秒", "30 秒" in late.message)
        assertTrue("要说明窗口外不补做", "不会补做" in late.hint)
        assertNull("窗后的只读仍放行（核实手段）", ActionWindow.intercept(60_000L, "ui_screenshot", readOnly = true))
    }

    check("W-05 描述时长向上取整；目录登记在 workflow 组、SAFE、不弹审批卡；看客被挡、跑腿放行") {
        assertEquals("0 秒", ActionWindow.describeDuration(0L))
        assertEquals("1 毫秒也说 1 秒", "1 秒", ActionWindow.describeDuration(1L))
        assertEquals("向上取整", "1 秒", ActionWindow.describeDuration(999L))
        assertEquals("整分钟说分钟", "1 分钟", ActionWindow.describeDuration(60_000L))
        assertEquals("分秒混说", "2 分 5 秒", ActionWindow.describeDuration(125_000L))
        assertEquals("workflow", ToolCatalog.groupOf("set_action_window"))
        assertEquals(Capability.SAFE, ToolCatalog.capabilityOf("set_action_window"))
        assertEquals("不该有审批归组（不弹卡）", null, ToolCatalog.approvalOf("set_action_window"))
        val g = ApprovalGrouping.groupOf("set_action_window")
        assertTrue("看客只读白名单不含它 → 被挡下", PermissionRole.block(PermissionRole.LOOKER, g, false) != null)
        assertTrue("跑腿不该被角色拦", PermissionRole.block(PermissionRole.RUNNER, g, false) == null)
        assertTrue("守门也不在角色层拦", PermissionRole.block(PermissionRole.GATEKEEPER, g, false) == null)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("W-06 执行器在执行前调 ActionWindow.intercept（只读变量之后、计划门与审批之前）") {
        val exec = read("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt")
        assertTrue("执行器没调 ActionWindow.intercept", "ActionWindow.intercept(Monotonic.nowMs(), call.name, readOnly)" in exec)
        assertTrue("拦截结果要翻成 ToolResult.fail（code/message/hint）", "ToolResult.fail(block.code, block.message, block.hint)" in exec)
        assertTrue("拦截要原样回传失败码", "code = block.code" in exec)
        assertTrue("要引 Monotonic", "import com.beichen.polaris.core.time.Monotonic\n" in exec)
        val readOnlyAt = exec.indexOf("val readOnly = ToolBudget.readOnlyOf(tool)")
        val awAt = exec.indexOf("ActionWindow.intercept(Monotonic.nowMs(), call.name, readOnly)")
        val planAt = exec.indexOf("ActivePlaybook.gate(action)")
        val approvalAt = exec.indexOf("if (tool.needsApprovalFor(call.arguments))")
        assertTrue("动作窗必须在 readOnly 判定之后（它要读这个变量）", readOnlyAt in 0 until awAt)
        assertTrue("动作窗要排在计划门之前（时间约束先于其它拦截）", awAt in 0 until planAt)
        assertTrue("动作窗要排在审批之前（窗外不该弹卡）", awAt in 0 until approvalAt)
    }

    check("W-07 loop 回合入口清窗（与交期同批），下一轮不带旧窗") {
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue("runTurn 入口没清动作窗", "TaskDeadline.reset(); ActionWindow.reset(); IntentLedger.reset()\n" in loop)
        val playAt = loop.indexOf("ActivePlaybook.reset()")
        val awAt = loop.indexOf("ActionWindow.reset()")
        assertTrue("清窗要排在回合入口 ActivePlaybook.reset 之后", playAt in 0 until awAt)
        assertTrue("不能只清交期不清窗", "TaskDeadline.reset()\n" in loop || "TaskDeadline.reset(); ActionWindow.reset()" in loop)
    }

    check("W-08 装配与工具字面量：register(ActionWindowTool)；工具名/参数/失败码/只读是字面量；调 ActionWindow.set") {
        val asm = read("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt")
        assertTrue("装配器没注册 ActionWindowTool", "register(ActionWindowTool())" in asm)
        val tool = read("app/src/main/java/com/beichen/polaris/tools/ActionWindowTool.kt")
        assertTrue("工具名必须是字面量（目录按字面量扫）", "override val name = \"set_action_window\"" in tool)
        assertTrue("缺参数不能猜默认值", "\"missing_param\"" in tool)
        assertTrue("无效窗要被拒并给专属码", "\"invalid_window\"" in tool)
        assertTrue("放宽要被拒并给专属码", "\"window_wider\"" in tool)
        assertTrue("必须调 ActionWindow.set( 而不是自己算", "ActionWindow.set(now, earliestRaw, latestRaw)" in tool)
        assertTrue("readOnly 必须为真（不碰设备、不写盘、不被窗拦）", "override val readOnly = true" in tool)
        assertTrue("参数名要在 schema 里声明", "\"earliest_seconds\"" in tool && "\"latest_seconds\"" in tool)
    }

    check("W-09 AppGraph 登记 ActionWindow（清场清得到）") {
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 没登记 ActionWindow", "name = \"ActionWindow\"" in graph)
        assertTrue("AppGraph 的清场没指向 ActionWindow.reset()", "reset = { ActionWindow.reset() }" in graph)
    }

    check("W-10 零 Android / 零 kotlinx；等待豁免名单只有 resume_later（不扩成白名单后门）") {
        val aw = read("core/src/main/java/com/beichen/polaris/core/agent/ActionWindow.kt")
        assertTrue("不许引 android", "import android" !in aw)
        assertTrue("不许引 kotlinx（保持零依赖）", "import kotlinx" !in aw)
        assertTrue(
            "豁免名单必须只有 resume_later（多一个都要有理由）",
            "private val EXEMPT: Set<String> = setOf(\"resume_later\")" in aw
        )
    }

    println("\nACTION-WINDOW: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
