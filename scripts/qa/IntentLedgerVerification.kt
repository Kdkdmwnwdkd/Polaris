/**
 * §11.19.3 意图回声第二格 harness：意图账本 + echo_intent + 过程流回声。
 *
 * 单测钉每一条账本口径；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：压一行/截长/空拒 / 同回合改口覆盖 / 回合只清指针、账本跨回合留、上限 30 /
 *    IntentEcho 按目标句摊开 / 目录登记与角色边界；
 *  - 接线（读源码）：装配器注册、工具字面量与只调 IntentLedger.record、AppGraph 登记、
 *    loop 回合入口清指针、IntentEcho 的 echo_intent 分支、不设硬闸（执行器不读它）、零 Android。
 */
import com.beichen.polaris.core.agent.ApprovalGrouping
import com.beichen.polaris.core.agent.IntentEcho
import com.beichen.polaris.core.agent.IntentLedger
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

private fun read(path: String): String = File(path).readText()

fun main() {
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("I-01 一句一行：空白压一个空格、空话不收、超 120 字截断留省略号") {
        IntentLedger.clear()
        assertEquals("压成一行", "我要退的是 【订单 ￥89】", IntentLedger.normalize("  我要退的是\n【订单\t￥89】 "))
        assertNull("空白不收", IntentLedger.normalize("  \n\t "))
        assertNull("全角空格也不算一句话", IntentLedger.normalize("　　"))
        val long = IntentLedger.normalize("退".repeat(300))!!
        assertEquals("截到 120 字", 120, long.length)
        assertTrue("截断留省略号", long.endsWith("…"))
        assertEquals("空话不写账本", IntentLedger.Outcome.Empty, IntentLedger.record(1_000L, "  "))
        assertEquals("没写进去", 0, IntentLedger.entries().size)
    }

    check("I-02 同回合改口覆盖同一条：账本不堆条目、seq 不动、firstInTurn 变假") {
        IntentLedger.clear()
        val a = IntentLedger.record(1_000L, "我要退的是【订单 A】") as IntentLedger.Outcome.Echoed
        val b = IntentLedger.record(4_000L, "我要退的是【订单 B，￥89】") as IntentLedger.Outcome.Echoed
        assertEquals("第一条", true, a.firstInTurn)
        assertEquals("改口不是第一条", false, b.firstInTurn)
        assertEquals("序号沿用", a.entry.seq, b.entry.seq)
        assertEquals("账本仍一条", 1, IntentLedger.entries().size)
        assertEquals("文本已改口", "我要退的是【订单 B，￥89】", IntentLedger.entries().single().text)
        assertEquals("current 跟着改口", "我要退的是【订单 B，￥89】", IntentLedger.current())
    }

    check("I-03 回合只清指针：reset 后 current 空、账本留着；新回合新条、上限 30") {
        IntentLedger.clear()
        IntentLedger.record(1_000L, "第一件事")
        IntentLedger.reset()
        assertNull("下一回合还没摊开", IntentLedger.current())
        assertEquals("账本不能被回合清掉", 1, IntentLedger.entries().size)
        val e2 = IntentLedger.record(2_000L, "第二件事") as IntentLedger.Outcome.Echoed
        assertEquals("新回合算第一条", true, e2.firstInTurn)
        assertEquals("序号跨回合递增", 2, e2.entry.seq)
        assertEquals("账本现在两条", 2, IntentLedger.entries().size)
        for (i in 3..33) {
            IntentLedger.reset()
            IntentLedger.record(i * 1_000L, "意图 $i")
        }
        val list = IntentLedger.entries()
        assertEquals("账本上限 30", IntentLedger.MAX_ENTRIES, list.size)
        assertEquals("丢最老的", "意图 4", list.first().text)
        assertEquals("留最新的", "意图 33", list.last().text)
        assertEquals("当前指向最新", "意图 33", IntentLedger.current())
        IntentLedger.clear()
        assertEquals("clear 整本清空", 0, IntentLedger.entries().size)
        assertNull("clear 后 current 空", IntentLedger.current())
    }

    check("I-04 过程流回声：echo_intent 摘要就是那句目标（带「要做：」前缀），空白/坏 JSON 各有退路") {
        assertEquals(
            "要做：我要退的是【订单 20261127001，￥89，未发货】",
            IntentEcho.lineOf("echo_intent", """{"text":"我要退的是【订单 20261127001，￥89，未发货】"}""")
        )
        assertEquals("空白退回固定话", "先说要做什么", IntentEcho.lineOf("echo_intent", """{"text":"   "}"""))
        assertEquals("缺字段也退回固定话", "先说要做什么", IntentEcho.lineOf("echo_intent", """{}"""))
        assertNull("坏 JSON 不崩（展示层原样回退）", IntentEcho.lineOf("echo_intent", """{"text":"""))
        val longLine = IntentEcho.lineOf("echo_intent", """{"text":"${"退".repeat(100)}"}""")!!
        assertTrue("超长摘要有截断", longLine.endsWith("…") && longLine.length <= 60)
    }

    check("I-05 目录登记：echo_intent 在 agent 组、SAFE、不弹审批卡；看客被角色挡住、跑腿放行") {
        assertEquals("agent", ToolCatalog.groupOf("echo_intent"))
        assertEquals(Capability.SAFE, ToolCatalog.capabilityOf("echo_intent"))
        assertEquals("不该有审批归组（不弹卡）", null, ToolCatalog.approvalOf("echo_intent"))
        val g = ApprovalGrouping.groupOf("echo_intent")
        assertTrue("看客只读白名单不含它 → 被挡下", PermissionRole.block(PermissionRole.LOOKER, g, false) != null)
        assertTrue("跑腿不该被角色拦", PermissionRole.block(PermissionRole.RUNNER, g, false) == null)
        assertTrue("守门也不在角色层拦", PermissionRole.block(PermissionRole.GATEKEEPER, g, false) == null)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("I-06 装配与工具字面量：register(EchoIntentTool)；name/参数/失败码/只读是字面量；调 IntentLedger.record") {
        val asm = read("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt")
        assertTrue("装配器没注册 EchoIntentTool", "register(EchoIntentTool())" in asm)
        val tool = read("app/src/main/java/com/beichen/polaris/tools/EchoIntentTool.kt")
        assertTrue("工具名必须是字面量（目录按字面量扫）", "override val name = \"echo_intent\"" in tool)
        assertTrue("缺参数不能猜", "\"missing_param\"" in tool)
        assertTrue("空句要拒并给专属码", "\"empty_intent\"" in tool)
        assertTrue("必须走 IntentLedger.record（不自己存一份）", "IntentLedger.record(Monotonic.nowMs(), raw)" in tool)
        assertTrue("readOnly 必须为真（不碰设备、不写盘）", "override val readOnly = true" in tool)
        assertTrue("参数名要在 schema 里声明", "\"text\"" in tool)
    }

    check("I-07 AppGraph 登记 IntentLedger（清场清得到），且回合入口清的是它") {
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 没登记 IntentLedger", "name = \"IntentLedger\"" in graph)
        assertTrue("AppGraph 的清场没指向 IntentLedger.reset()", "reset = { IntentLedger.reset() }" in graph)
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue(
            "runTurn 入口没清意图指针（下一轮会带着上回合的意图句）",
            "        TaskDeadline.reset(); ActionWindow.reset(); IntentLedger.reset()\n" in loop
        )
        val playAt = loop.indexOf("ActivePlaybook.reset()")
        val ilAt = loop.indexOf("IntentLedger.reset()")
        assertTrue("清意图要排在回合入口 ActivePlaybook.reset 之后", playAt in 0 until ilAt)
    }

    check("I-08 过程流接线：IntentEcho 有 echo_intent 分支并带「要做：」前缀（不静默回退成边界外）") {
        val echo = read("core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt")
        assertTrue("IntentEcho 没认 echo_intent", "\"echo_intent\" ->" in echo)
        assertTrue("摘要没写「要做：」", "\"要做：\$it\"" in echo)
        val silentBlock = echo.substringAfter("private val SILENT: Set<String> = setOf(").substringBefore(")")
        assertTrue("echo_intent 不能被当成看一眼就走（要摊给用户看）", "\"echo_intent\"" !in silentBlock)
    }

    check("I-09 只摊开、不设硬闸：执行器/守门不读 IntentLedger，工具描述写明不拦") {
        val exec = read("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt")
        assertTrue("执行器不该拿 IntentLedger 拦调用（意图回声只摊开，不是审批）", "IntentLedger" !in exec)
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue("loop 不该拿意图账本拦步", "IntentLedger.current" !in loop && "IntentLedger.entries" !in loop)
        val tool = read("app/src/main/java/com/beichen/polaris/tools/EchoIntentTool.kt")
        assertTrue("工具描述要写明不拦调用", "只摊开，不拦调用" in tool)
        assertTrue("系统提示要讲「不是问、不打断」", "不打断" in tool)
    }

    check("I-10 零 Android：IntentLedger 不引 android.* / kotlinx，可在纯 JVM 直接编译（本 harness 已证明）") {
        val il = read("core/src/main/java/com/beichen/polaris/core/agent/IntentLedger.kt")
        assertTrue("不许引 android", "import android" !in il)
        assertTrue("不许引 kotlinx（保持零依赖）", "import kotlinx" !in il)
    }

    println("\nINTENT-LEDGER: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
