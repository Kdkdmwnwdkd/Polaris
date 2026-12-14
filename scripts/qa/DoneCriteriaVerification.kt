/**
 * §11.21.8 ① 完成判据 harness（纯 JVM，不加载 Android）。
 *
 * 单测钉的是 `DoneCriteria` 每条规则；这里钉两件只有把它们串起来才看得见的事：
 *  1. **一条判据真的能走完**「计划批准 → 本回合观察 → 回合末尾一句话」这条路，
 *     包括三个最容易写歪的边界（批准前的屏不算、读屏失败不算空屏、没判据不说话）；
 *  2. **接线**（`PlanTool` / `ReceiptFacade` / `PlanCard` 依赖 Android 或 Compose，
 *     编不进 kotlinc 门禁），以及「有副作用的计划必须先写判据」这道门槛的位置。
 *
 * 这组的坏法都不报错：判据永远显示「都见到了」（拿批准前的屏自证）、
 * 或者永远是空的（接线没接上），或者把「不知道」写成「没过」。
 */
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.ActivePlaybook
import com.beichen.polaris.core.agent.DoneCriteria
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

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun tool(id: String, name: String, content: String, isError: Boolean = false) =
    ToolMessage(id = id, name = name, content = content, isError = isError)

/** 本回合历史：提一句 → 批准 → 读屏 → 收尾。 */
private fun turn(vararg after: ToolMessage): List<ChatMessage> =
    listOf(UserMessage("帮我退款"), tool("p", "plan_propose", "用户已批准计划"), *after)

private val planToolSrc by lazy { File("app/src/main/java/com/beichen/polaris/tools/PlanTool.kt").readText() }
private val receiptSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/ReceiptFacade.kt").readText() }
private val planCardSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/PlanCard.kt").readText() }
private val doneSrc by lazy {
    File("core/src/main/java/com/beichen/polaris/core/agent/DoneCriteria.kt").readText()
}

fun main() {
    println("=== §11.21.8 ① 完成判据 ===")

    // ---- 端到端：审批 → 观察 → 回执 ----

    check("D-01 计划批准后见到目标文案：回执说「都见到了」") {
        ActivePlaybook.start(listOf("点「确认退款」"), DoneCriteria.parse("出现：退款成功"))
        val report = DoneCriteria.judge(
            ActivePlaybook.doneCriteria(),
            DoneCriteria.evidence(turn(tool("s1", "ui_tree", """[{"text":"退款成功"}]""")))
        )
        assertEquals("结论", "判据都见到了（1 条）", report.line())
        ActivePlaybook.reset()
    }

    check("D-02 批准前那一屏不能当证据（否则「不出现」会凭空通过）") {
        // 批准前看到过验证码框，批准后没再读屏：没有证据 = 没法核，不是「已经没了」。
        ActivePlaybook.start(listOf("点「确认退款」"), DoneCriteria.parse("不出现：请输入支付密码"))
        val history: List<ChatMessage> = listOf(
            UserMessage("帮我退款"),
            tool("pre", "ui_tree", """[{"text":"请输入支付密码"}]"""),
            tool("p", "plan_propose", "用户已批准计划")
        )
        val report = DoneCriteria.judge(ActivePlaybook.doneCriteria(), DoneCriteria.evidence(history))
        val line = report.line().orEmpty()
        assertTrue("必须说没法核，实际：$line", line.contains("没法核对"))
        assertTrue("不许说见到", !line.contains("都见到了"))
        ActivePlaybook.reset()
    }

    check("D-03 一屏都没读到：回执说「没法核对」，不说「没过」") {
        ActivePlaybook.start(listOf("点「确认退款」"), DoneCriteria.parse("出现：退款成功"))
        val report = DoneCriteria.judge(
            ActivePlaybook.doneCriteria(),
            DoneCriteria.evidence(turn(tool("s1", "read_file", "ok")))
        )
        val line = report.line().orEmpty()
        assertTrue("要说没读到屏幕：$line", line.contains("没读到屏幕"))
        assertEquals("没过必须是 0", 0, report.unmet)
        ActivePlaybook.reset()
    }

    check("D-04 没写判据：回执为空（普通问答不因此多一句）") {
        ActivePlaybook.start(listOf("看一眼前台应用"))
        val report = DoneCriteria.judge(
            ActivePlaybook.doneCriteria(),
            DoneCriteria.evidence(turn(tool("s1", "ui_tree", """[{"text":"首页"}]""")))
        )
        assertEquals("没有判据就不说话", null, report.line())
        ActivePlaybook.reset()
    }

    check("D-05 读屏失败不等于空屏（「不出现」不许因此通过）") {
        ActivePlaybook.start(listOf("点「确认退款」"), DoneCriteria.parse("不出现：请输入支付密码"))
        val report = DoneCriteria.judge(
            ActivePlaybook.doneCriteria(),
            DoneCriteria.evidence(turn(tool("s1", "ui_tree", "无障碍服务未开启", isError = true)))
        )
        assertEquals("一条都不许判通过", 0, report.met)
        assertTrue("要说没法核", report.line().orEmpty().contains("没法核对"))
        ActivePlaybook.reset()
    }

    check("D-06 计划过期后判据一起失效（不拿上一件事的判据判这一件事）") {
        ActivePlaybook.start(listOf("点「确认退款」"), DoneCriteria.parse("出现：退款成功"))
        ActivePlaybook.startExpired(listOf("点「确认退款」"), 31L * 60_000L)
        assertEquals("过期即没判据", 0, ActivePlaybook.doneCriteria().size)
        ActivePlaybook.reset()
    }

    // ---- 接线：Android / Compose 层只能读源码 ----

    check("D-07 计划工具把 expect 原样交给用户批准（卡片上看得见）") {
        // 2026-12-14：propose 多了 hint 参数，调用被拆成多行。断言改成「参数按序都在」——
        // 钉的是「expect 原样交给用户批准」，不是调用写在一行里。
        assertTrue("propose 必须带 expect", planToolSrc.contains("expectRaw.trim().ifBlank { null }, timeoutSec"))
        assertTrue("解析要用 DoneCriteria", planToolSrc.contains("DoneCriteria.parse(expectRaw)"))
    }

    check("D-08 有出界/不可撤步骤且没写判据：退回补齐，不提交批准") {
        val body = planToolSrc.substringAfter("val risky =").substringBefore("val shown =")
        assertTrue("要按风险判", body.contains("Rehearsal.Kind.OUT_OF_BOUNDS"))
        assertTrue("没判据就退", body.contains("criteria.isEmpty() && risky"))
        assertTrue("退回码要可辨认", planToolSrc.contains("code = \"expect_required\""))
        // 顺序：退回必须发生在挂起之前（挂在批准确认上，用户根本看不到提示）。
        assertTrue(
            "expect_required 必须先于 broker.propose",
            planToolSrc.indexOf("expect_required") < planToolSrc.indexOf("broker.propose(")
        )
    }

    check("D-09 批准时判据跟着剧本一起生效") {
        assertTrue("start 要带判据", planToolSrc.contains("ActivePlaybook.start(steps.map { it.text }, criteria)"))
    }

    check("D-10 回合收尾把判据结论拼进同一行，且空的时候不拼") {
        assertTrue("要读本回合判据", receiptSrc.contains("ActivePlaybook.doneCriteria()"))
        assertTrue("证据取本回合历史", receiptSrc.contains("DoneCriteria.evidence(history)"))
        assertTrue("空时要归 null", receiptSrc.contains(".ifBlank { null }"))
        // 2026-12-14：judge 的结果从一句变成 Report（要读 met/total 决定记不记），
        // 但「空的时候不拼」这条没变——钉住那个 joinToString + ifBlank 的组合。
        assertTrue("不能拼出空段", listOf("receipt,", "report.line(),", ".ifBlank { null }").all { receiptSrc.contains(it) })
    }

    check("D-11 计划卡片在批准前就显示「做完的标准」") {
        assertTrue("卡片要渲染 expect", planCardSrc.contains("PlanExpectBlock(expect"))
        assertTrue("标题要能被人看懂", planCardSrc.contains("\"做完的标准\""))
    }

    check("D-12 证据只取最后一条 plan_propose 之后") {
        assertTrue("按最后一条切", doneSrc.contains("indexOfLast { it is ToolMessage && it.name == planTool }"))
        assertTrue("失败读屏不许进 screens", doneSrc.contains("if (m.name == \"ui_tree\" && !m.isError"))
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
