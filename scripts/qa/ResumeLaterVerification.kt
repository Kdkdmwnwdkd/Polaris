/**
 * 「定时继续」harness（§11.19.5 第一格，纯 JVM）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：一次性触发的到期判定（到点前不响 / 到点响 / 只响一次 / 停用与坏时刻不响）、
 *    归一化对 atMillis 的保留与清空、描述文案、定时继续的夹紧与时长说法；
 *  - 接线：目录登记与分组、装配器注册、工作流创建工具支持 once、通知文案、
 *    Worker 到点守卫、WorkManager 一次性排程（延时 + 唯一工作名）、
 *    账本变更重排（Facade ↔ ViewModel）、与权限角色（看客不排定时继续）的接缝；
 *  - 边界：到点仍然是「通知 + 点开继续」，不后台硬跑。
 */
import com.beichen.polaris.core.agent.PermissionRole
import com.beichen.polaris.core.tool.Capability
import com.beichen.polaris.core.tool.ToolCatalog
import com.beichen.polaris.workflow.ResumeLater
import com.beichen.polaris.workflow.Workflow
import com.beichen.polaris.workflow.WorkflowTrigger
import com.beichen.polaris.workflow.describeTrigger
import com.beichen.polaris.workflow.isWorkflowDue
import java.io.File
import java.util.Calendar
import java.util.TimeZone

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

private fun read(path: String): String = File(path).readText()

private fun onceWorkflow(at: Long, enabled: Boolean = true) = Workflow(
    id = "w1",
    name = "稍后继续",
    prompt = ResumeLater.PROMPT,
    trigger = WorkflowTrigger.once(at),
    enabled = enabled
)

fun main() {
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    val at = 1_800_000_000_000L

    check("T-01 一次性触发：到点前不响，到点才响（错过也能补提醒）") {
        val wf = onceWorkflow(at)
        assertTrue("到点前 1 毫秒不该响", !isWorkflowDue(wf, null, at - 1))
        assertTrue("到点那一刻该响", isWorkflowDue(wf, null, at))
        assertTrue("过点后第一次巡检仍该响", isWorkflowDue(wf, null, at + 60_000))
    }

    check("T-02 一次性触发：提醒过一次后永不再响（不因重启/隔天复活）") {
        val wf = onceWorkflow(at)
        assertTrue("lastRunAt 已落盘就不该再响", !isWorkflowDue(wf, at, at))
        assertTrue("隔天巡检也不该复活", !isWorkflowDue(wf, at, at + 86_400_000L))
    }

    check("T-03 一次性触发：停用与坏时刻都不响") {
        assertTrue("停用状态下到点不响", !isWorkflowDue(onceWorkflow(at, enabled = false), null, at + 1))
        assertTrue("atMillis=0 不能当成 1970 年就到期", !isWorkflowDue(onceWorkflow(0L), null, at))
    }

    check("T-04 归一化：once 保留时刻，其它类型把时刻清掉，负时刻夹成 0") {
        val once = WorkflowTrigger.normalized("once", 8, 0, emptyList(), 60, 123_456L)
        assertEquals(WorkflowTrigger.TYPE_ONCE, once.type)
        assertEquals(123_456L, once.atMillis)
        val daily = WorkflowTrigger.normalized("daily", 8, 0, emptyList(), 60, 123_456L)
        assertEquals("每天任务不该带着一次性时间戳", 0L, daily.atMillis)
        val bad = WorkflowTrigger.normalized("once", 8, 0, emptyList(), 60, -5L)
        assertEquals("负时刻夹成 0（坏数据不触发）", 0L, bad.atMillis)
    }

    check("T-05 描述：一次性写着日期与时分，坏时刻只说一次性") {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 18, 21, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val t = WorkflowTrigger.once(cal.timeInMillis)
        assertEquals(
            "一次性 · 12-18 21:30",
            describeTrigger(t, Calendar.getInstance(TimeZone.getTimeZone("UTC")))
        )
        assertEquals("一次性", describeTrigger(WorkflowTrigger.once(0L), cal))
    }

    check("T-06 定时继续：分钟数夹到 1–1440，到点时刻与时长说法跟着夹紧") {
        assertEquals(1, ResumeLater.clampMinutes(0))
        assertEquals(1, ResumeLater.clampMinutes(-5))
        assertEquals(20, ResumeLater.clampMinutes(20))
        assertEquals(1440, ResumeLater.clampMinutes(1441))
        assertEquals("0 分钟被夹成 1 分钟", 60_000L, ResumeLater.dueAt(0L, 0))
        assertEquals(1_200_000L, ResumeLater.dueAt(0L, 20))
        assertEquals(1440 * 60_000L, ResumeLater.dueAt(0L, 1441))
        assertEquals("20 分钟", ResumeLater.describe(20))
        assertEquals("1 小时", ResumeLater.describe(60))
        assertEquals("90 分钟", ResumeLater.describe(90))
        assertEquals("24 小时", ResumeLater.describe(1440))
        assertEquals("继续", ResumeLater.PROMPT)
    }

    check("T-07 目录：resume_later 在 workflow 组、PRIVILEGED、不弹审批卡") {
        assertEquals("workflow", ToolCatalog.groupOf("resume_later"))
        assertEquals(Capability.PRIVILEGED, ToolCatalog.capabilityOf("resume_later"))
        assertEquals(null, ToolCatalog.approvalOf("resume_later"))
        val note = ToolCatalog.groups.first { it.name == "workflow" }.note
        assertTrue("组说明要提到定时继续（否则模型找不到它的入口）：$note", "定时继续" in note)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("T-08 装配器注册了 ResumeLaterTool，工具名是字面量、描述说清「到点发通知、点开继续」") {
        val assembler = read("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt")
        assertTrue(
            "装配器没注册 ResumeLaterTool",
            "register(ResumeLaterTool(deps.workflowStore) { deps.onWorkflowsChanged() })" in assembler
        )
        val tool = read("app/src/main/java/com/beichen/polaris/tools/ResumeLaterTool.kt")
        assertTrue("工具名必须是字面量（目录对账按字面量扫）", "override val name = \"resume_later\"" in tool)
        assertTrue("描述要说清到点发通知、点开继续", "到点会发通知" in tool && "继续" in tool)
        assertTrue("缺 minutes 参数", "\"minutes\"" in tool)
        assertTrue("缺 note 参数", "\"note\"" in tool)
        assertTrue("要把分钟夹紧（ResumeLater.clampMinutes）", "ResumeLater.clampMinutes(rawMinutes)" in tool)
        assertTrue("要存成一次性触发", "WorkflowTrigger.once(" in tool)
        assertTrue("继续消息要用固定词", "prompt = ResumeLater.PROMPT" in tool)
        assertTrue("创建后必须通知宿主重排", "onChanged()" in tool)
    }

    check("T-09 工作流创建工具也支持 once（一次性提醒）：delay_minutes 换算绝对时刻") {
        val tools = read("app/src/main/java/com/beichen/polaris/tools/WorkflowTools.kt")
        assertTrue("trigger_type 枚举缺 once", "\"once\"" in tools)
        assertTrue("缺 delay_minutes 参数", "\"delay_minutes\"" in tools)
        assertTrue("once 要按 delay 算绝对时刻", "ResumeLater.dueAt(System.currentTimeMillis(), delay)" in tools)
        assertTrue(
            "归一化要透传 atMillis",
            "WorkflowTrigger.normalized(type, hour, minute, days, interval, atMillis)" in tools
        )
    }

    check("T-10 通知：一次性文案说「该继续了 / 点此继续刚才的任务」，周期任务文案不变") {
        val notifier = read("app/src/main/java/com/beichen/polaris/workflow/WorkflowNotifier.kt")
        assertTrue("缺 once 判定", "workflow.trigger.type == WorkflowTrigger.TYPE_ONCE" in notifier)
        assertTrue("一次性标题没改", "\"该继续了：\"" in notifier)
        assertTrue("一次性正文没改", "\"点此继续刚才的任务\"" in notifier)
        assertTrue("定时任务文案被弄丢", "\"定时任务：\"" in notifier && "\"点此开始执行\"" in notifier)
    }

    check("T-11 Worker：指定 id 到点前/已提醒过都不重复通知，早到要重排；周期巡检不变") {
        val worker = read("app/src/main/java/com/beichen/polaris/workflow/WorkflowWorker.kt")
        assertTrue(
            "指定 id 分支缺到期守卫",
            "if (!isWorkflowDue(wf, wf.lastRunAt, now))" in worker
        )
        assertTrue("早到要重排而不是丢掉", "WorkflowScheduler.scheduleNextOnce(applicationContext, store.list(), now)" in worker)
        assertTrue("周期巡检仍按到期判定", "isWorkflowDue(it, it.lastRunAt, now)" in worker)
        assertTrue(
            "排完一条要接上下一条（否则多条一次性任务只有最近一条会准点）",
            worker.split("WorkflowScheduler.scheduleNextOnce(applicationContext, store.list(), now)").size - 1 >= 3
        )
    }

    check("T-12 排程器：按最近一条一次性任务排 WorkManager 延时任务（唯一名 REPLACE），空了要取消") {
        val sched = read("app/src/main/java/com/beichen/polaris/workflow/WorkflowWorker.kt")
        assertTrue("缺唯一工作名", "agentkit_workflow_once" in sched)
        assertTrue("缺一次性请求构造", "OneTimeWorkRequestBuilder<WorkflowWorker>()" in sched)
        assertTrue("缺延时", ".setInitialDelay(delay, TimeUnit.MILLISECONDS)" in sched)
        assertTrue("缺携带 id", "workDataOf(WorkflowWorker.KEY_WORKFLOW_ID to next.id)" in sched)
        assertTrue("要用 REPLACE 唯一工作（不然会堆多条）", "enqueueUniqueWork(UNIQUE_ONCE, ExistingWorkPolicy.REPLACE, request)" in sched)
        assertTrue("没任务时要取消（否则删了还会响）", "wm.cancelUniqueWork(UNIQUE_ONCE)" in sched)
        assertTrue("只挑启用的", "it.enabled && it.trigger.type == WorkflowTrigger.TYPE_ONCE" in sched)
        assertTrue("只挑未执行的", "it.lastRunAt == null && it.trigger.atMillis > now" in sched)
        assertTrue("取最近的一条", "minByOrNull { it.trigger.atMillis }" in sched)
        assertTrue("重排入口要给宿主用", "fun rescheduleOnce(context: Context)" in sched)
    }

    check("T-13 账本变更即重排：Facade 刷新时回调，ViewModel 注入 rescheduleOnce") {
        val facade = read("app/src/main/java/com/beichen/polaris/ui/WorkflowFacade.kt")
        assertTrue("Facade 缺重排回调参数", "private val onScheduleChanged: () -> Unit" in facade)
        assertTrue("refreshWorkflows 要触发重排", "onScheduleChanged()" in facade)
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue(
            "ViewModel 没把 rescheduleOnce 接给 Facade",
            "onScheduleChanged = { WorkflowScheduler.rescheduleOnce(app) }" in vm
        )
    }

    check("T-14 不后台硬跑：到点只通知，点开走前台对话发「继续」") {
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue("runPrompt 仍要走 send", "runPrompt = { prompt -> composer.set(prompt); send() }" in vm)
        val facade = read("app/src/main/java/com/beichen/polaris/ui/WorkflowFacade.kt")
        assertTrue("runWorkflowNow 必须判运行中", "if (isRunning()) {" in facade)
    }

    check("T-15 与角色接缝：看客排不了定时继续（写操作），跑腿可以") {
        assertEquals("resume_later", com.beichen.polaris.core.agent.ApprovalGrouping.groupOf("resume_later"))
        assertTrue(
            "看客应被拦下",
            PermissionRole.block(PermissionRole.LOOKER, "resume_later", false) != null
        )
        assertTrue(
            "跑腿不该被拦",
            PermissionRole.block(PermissionRole.RUNNER, "resume_later", false) == null
        )
    }

    println("\nRESUME-LATER: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
