/**
 * §11.19.5 时间资源第二格 harness：任务交期（TaskDeadline + set_deadline 工具）。
 *
 * 单测钉每个函数的口径；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：夹紧 1–30 / 只缩不延 / 到点不能续命 / 回合清场 / 取更早的截止 /
 *    剩余时间人话 / 60 秒提醒窗口 / 到点收尾文案 / 目录登记与角色边界；
 *  - 接线（读源码）：loop 回合入口清交期、步边界先判交期再判系统预算、用交期专属状态与文案、
 *    单次调用等待按 capEndsAt 裁剪、提醒只进请求视图、装配器注册、AppGraph 登记、零 Android。
 */
import com.beichen.polaris.core.agent.ApprovalGrouping
import com.beichen.polaris.core.agent.PermissionRole
import com.beichen.polaris.core.agent.TaskDeadline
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

private fun read(path: String): String = File(path).readText()

fun main() {
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("D-01 交期第一次设定：分钟数夹到 1–30，到点按夹紧后的分钟数算") {
        TaskDeadline.reset()
        assertEquals(1, TaskDeadline.clampMinutes(-3))
        assertEquals(1, TaskDeadline.clampMinutes(0))
        assertEquals(30, TaskDeadline.clampMinutes(31))
        assertEquals(30, TaskDeadline.clampMinutes(999))
        assertEquals(TaskDeadline.Outcome.Set(10, 601_000L), TaskDeadline.set(1_000L, 10))
        assertEquals("剩余按到点时刻算", 600_000L, TaskDeadline.remainingMs(1_000L))
        assertEquals(10, TaskDeadline.activeMinutes())
        TaskDeadline.reset()
        assertEquals("0 分钟按 1 分钟算", TaskDeadline.Outcome.Set(1, 61_000L), TaskDeadline.set(1_000L, 0))
    }

    check("D-02 同一回合只缩不延：往前推被拒且原值不动，缩到同一时刻算缩短") {
        TaskDeadline.reset()
        TaskDeadline.set(0L, 10)
        assertEquals(TaskDeadline.Outcome.Longer(10, 600_000L), TaskDeadline.set(60_000L, 10))
        assertEquals("被拒后原交期不动", 540_000L, TaskDeadline.remainingMs(60_000L))
        assertEquals("同一时刻算缩短", TaskDeadline.Outcome.Shortened(10, 9, 600_000L), TaskDeadline.set(60_000L, 9))
        assertEquals(TaskDeadline.Outcome.Shortened(9, 5, 360_000L), TaskDeadline.set(60_000L, 5))
        assertEquals("缩完剩余真的变少", 300_000L, TaskDeadline.remainingMs(60_000L))
        assertEquals("先夹紧再判：999 不等于 30 分钟的延期被接受", TaskDeadline.Outcome.Longer(5, 360_000L), TaskDeadline.set(60_000L, 999))
    }

    check("D-03 到点后不能续命；reset 清场；capEndsAt 取系统截止与交期更早者") {
        TaskDeadline.reset()
        assertEquals("没交期原样返回系统截止", 50_000L, TaskDeadline.capEndsAt(50_000L))
        TaskDeadline.set(0L, 1)
        assertEquals("系统更早取系统", 50_000L, TaskDeadline.capEndsAt(50_000L))
        assertEquals("交期更早取交期", 60_000L, TaskDeadline.capEndsAt(9_999_999L))
        assertEquals("到点那一刻剩 0", 0L, TaskDeadline.remainingMs(60_000L))
        assertEquals("过期不能再设一次续上", TaskDeadline.Outcome.Longer(1, 60_000L), TaskDeadline.set(60_001L, 1))
        TaskDeadline.reset()
        assertNull("reset 后无剩余", TaskDeadline.remainingMs(0L))
        assertNull("reset 后无分钟数", TaskDeadline.activeMinutes())
        assertNull("reset 后不提醒", TaskDeadline.reminder(590_000L))
        assertEquals("下一回合可重新设更长", TaskDeadline.Outcome.Set(30, 1_800_000L), TaskDeadline.set(0L, 30))
    }

    check("D-04 剩余时间人话、60 秒提醒窗口、到点收尾文案") {
        TaskDeadline.reset()
        assertEquals("到点了", TaskDeadline.describeRemaining(0L))
        assertEquals("到点了", TaskDeadline.describeRemaining(-5L))
        assertEquals("向上取整到 1 秒", "1 秒", TaskDeadline.describeRemaining(1L))
        assertEquals("整分钟", "1 分钟", TaskDeadline.describeRemaining(60_000L))
        assertEquals("分秒混说", "2 分 5 秒", TaskDeadline.describeRemaining(125_000L))
        assertNull("没交期不提醒", TaskDeadline.reminder(0L))
        TaskDeadline.set(0L, 10)
        assertNull("离得远不念倒计时", TaskDeadline.reminder(0L))
        assertNull("还剩 61 秒仍不提醒", TaskDeadline.reminder(539_000L))
        val note = TaskDeadline.reminder(540_000L)
        assertTrue("最后 60 秒要提醒：$note", note != null && "交期提醒" in note && "别再开新步骤" in note)
        assertNull("到点后不再提醒（步边界收尾）", TaskDeadline.reminder(600_000L))
        val msg = TaskDeadline.stopMessage(10)
        assertTrue("收尾文案要写清交期几分钟：$msg", "交期 10 分钟" in msg && "到你说的时间了" in msg)
        assertTrue("要留「继续」这条路并说清只管这一轮", "回复「继续」" in msg && "交期只管这一轮" in msg)
        assertTrue("不能冒充系统预算文案", "连续运行" !in msg)
    }

    check("D-05 目录登记：set_deadline 在 agent 组、SAFE、不弹审批卡；看客被角色挡住、跑腿放行") {
        assertEquals("agent", ToolCatalog.groupOf("set_deadline"))
        assertEquals(Capability.SAFE, ToolCatalog.capabilityOf("set_deadline"))
        assertEquals("不该有审批归组（不弹卡）", null, ToolCatalog.approvalOf("set_deadline"))
        val g = ApprovalGrouping.groupOf("set_deadline")
        assertTrue("看客只读白名单不含它 → 被挡下", PermissionRole.block(PermissionRole.LOOKER, g, false) != null)
        assertTrue("跑腿不该被角色拦", PermissionRole.block(PermissionRole.RUNNER, g, false) == null)
        assertTrue("守门也不在角色层拦", PermissionRole.block(PermissionRole.GATEKEEPER, g, false) == null)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("D-06 loop 回合入口清交期；步边界先判交期、再判系统预算；用交期专属状态与文案") {
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue("runTurn 入口没清交期（下一轮会带着过期交期）", "        TaskDeadline.reset(); ActionWindow.reset(); IntentLedger.reset()\n" in loop)
        assertTrue("回合入口没在 ActivePlaybook.reset 附近清", loop.indexOf("ActivePlaybook.reset()") in 0 until loop.indexOf("TaskDeadline.reset()"))
        assertTrue("步边界没算交期剩余", "val deadlineLeft = TaskDeadline.remainingMs(nowMono)" in loop)
        assertTrue("步边界缺交期到点分支", "if (deadlineLeft != null && deadlineLeft <= 0L) {" in loop)
        assertTrue("交期到点状态被写成系统预算", "status.set(TurnExit.DeadlineExceeded)" in loop)
        assertTrue("交期到点没用自己的文案", "TaskDeadline.stopMessage(TaskDeadline.activeMinutes() ?: 0)" in loop)
        val deadlineAt = loop.indexOf("TaskDeadline.remainingMs(nowMono)")
        val budgetAt = loop.indexOf("if (elapsed > turnBudgetMs) {")
        assertTrue("交期判定必须排在系统预算之前（同一时刻到点先说交期）", deadlineAt in 0 until budgetAt)
        val clock = read("core/src/main/java/com/beichen/polaris/core/agent/TurnClock.kt")
        assertTrue("TurnExit 缺 deadline_exceeded（与 budget_exceeded 分开记）", "DeadlineExceeded(\"deadline_exceeded\")" in clock)
    }

    check("D-07 单次调用等待按交期裁剪：executeBatch 的截止走 capEndsAt(loopStart + turnBudgetMs)") {
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue(
            "单次调用没被交期裁剪（说好 1 分钟，工具还能跑 10 分钟）",
            "TaskDeadline.capEndsAt(loopStart + turnBudgetMs)" in loop
        )
        assertTrue("不能把系统预算写成裸 loopStart + turnBudgetMs", "settled, loopStart + turnBudgetMs" !in loop)
        val td = read("core/src/main/java/com/beichen/polaris/core/agent/TaskDeadline.kt")
        assertTrue("capEndsAt 必须取更早者", "return minOf(turnEndsAtMonoMs, a.endsAtMono)" in td)
    }

    check("D-08 提醒只进请求视图（不落 messages）：reminder 包成 UserMessage 加在 buildRequestMessages 之后") {
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue(
            "请求视图没拼交期提醒",
            "listOfNotNull(TaskDeadline.reminder(Monotonic.nowMs())?.let { UserMessage(it) })" in loop
        )
        assertTrue(
            "提醒必须在 buildRequestMessages 的结果上追加（不写回 messages）",
            "buildRequestMessages(messages, turnInputIndex) +\n" in loop
        )
        assertTrue("不许把提醒插进 messages（会污染历史与界面）", "messages.add(UserMessage(TaskDeadline" !in loop)
    }

    check("D-09 装配与登记：ToolAssembler 注册 DeadlineTool；工具名/参数/失败码是字面量；AppGraph 登记 TaskDeadline") {
        val asm = read("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt")
        assertTrue("装配器没注册 DeadlineTool", "register(DeadlineTool())" in asm)
        val tool = read("app/src/main/java/com/beichen/polaris/tools/DeadlineTool.kt")
        assertTrue("工具名必须是字面量（目录按字面量扫）", "override val name = \"set_deadline\"" in tool)
        assertTrue("缺参数不能猜默认值", "\"missing_param\"" in tool)
        assertTrue("延期要被拒并给专属码", "\"deadline_longer\"" in tool)
        assertTrue("必须调 TaskDeadline.set( 而不是自己算", "TaskDeadline.set(now, raw)" in tool)
        assertTrue("readOnly 必须为真（不碰设备、不写盘）", "override val readOnly = true" in tool)
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 没登记 TaskDeadline（清场清不到就跨用例残留）", "name = \"TaskDeadline\"" in graph && "reset = { TaskDeadline.reset() }" in graph)
    }

    check("D-10 零 Android：TaskDeadline 不引 android.*，可在纯 JVM 直接编译（本 harness 已证明）") {
        val td = read("core/src/main/java/com/beichen/polaris/core/agent/TaskDeadline.kt")
        assertTrue("不许引 android", "import android" !in td)
        assertTrue("不许引 kotlinx（保持零依赖）", "import kotlinx" !in td)
    }

    println("\nTASK-DEADLINE: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
