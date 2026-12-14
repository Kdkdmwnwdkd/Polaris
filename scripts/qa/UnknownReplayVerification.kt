/**
 * 结果不明的动作不许重放 harness（§11.17.7 第 3 条，纯 JVM）。
 *
 * 单测钉判定与状态机；这里钉**执行器里真的接上了**：
 *  - 写工具超时 → 同一个工具再调被拦、换另一个写工具也被拦、被拦的那次根本没执行；
 *  - 只读放行（失败不算核实、成功才清）、只读超时不产生未知；
 *  - 工具自报 timeout / mcp_timeout 也建未知，普通失败不建；
 *  - 拦截发生在审批之前（需要审批的写工具拿到的是 unknown_needs_verify，不是 no_approver）；
 *  - 回合入口 resetForTurn 清空（不跨回合继承）。
 *
 * 运行：scripts/qa/run-unknown-replay-verification.sh
 */
import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.Consent
import com.beichen.polaris.core.FailureGuard
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolRegistry
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.RegistryToolExecutor
import com.beichen.polaris.core.agent.ToolCallOutcome
import com.beichen.polaris.core.agent.ToolDescriptor
import com.beichen.polaris.core.agent.UnknownReplay
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

private var passed = 0
private val failures = mutableListOf<String>()

private suspend fun check(name: String, block: suspend () -> Unit) {
    try {
        block()
        passed++
        println("  PASS  $name")
    } catch (t: Throwable) {
        failures += name
        println("  FAIL  $name -> ${t.message}")
    }
}

private fun assertTrue(name: String, cond: Boolean) {
    if (!cond) throw AssertionError("expected true: $name")
}

private fun assertEquals(name: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$name: expected=$expected actual=$actual")
}

/** 可控假工具：记调用次数，结果由 lambda 现给。 */
private class ScriptedTool(
    override val name: String,
    override val readOnly: Boolean = false,
    override val needsApproval: Boolean = false,
    private val block: suspend () -> ToolResult
) : AgentTool {
    override val description = "scripted"
    override val parameters = JsonSchema.objectSchema()
    var calls = 0
        private set

    override suspend fun execute(args: JsonObject): ToolResult {
        calls++
        return block()
    }
}

private fun descriptorOf(name: String) = ToolDescriptor(name, name, "{}")

private suspend fun RegistryToolExecutor.call(name: String): ToolCallOutcome.Completed =
    execute(ToolCall("call-$name", name, JsonObject(emptyMap())), descriptorOf(name)) as ToolCallOutcome.Completed

private suspend fun main2() {
    println("\n[UR] 结果不明的动作不许重放")

    check("UR-01 写工具超时 → code=tool_timeout_unknown，并记下待核实") {
        val pay = ScriptedTool("pay", readOnly = false) { delay(500); ToolResult.ok(message = "paid") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(pay) }, fg,
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        val out = exec.call("pay")
        assertEquals("写超时专用码", "tool_timeout_unknown", out.code)
        assertEquals("记下的是哪一步", "pay", fg.unknownReplay.pending()?.tool)
    }

    check("UR-02 紧接着原样重试同一写工具 → 被拦且根本没执行") {
        val pay = ScriptedTool("pay", readOnly = false) { delay(500); ToolResult.ok(message = "paid") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(pay) }, fg,
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        exec.call("pay")
        val callsAfterTimeout = pay.calls
        val out = exec.call("pay")
        assertEquals("重试必须被拦", UnknownReplay.CODE_BLOCKED, out.code)
        assertEquals("被拦的调用不得真的执行", callsAfterTimeout, pay.calls)
        assertTrue("文案说要先核实：${out.message.content}", out.message.content.indexOf("核实") >= 0)
    }

    check("UR-03 换另一个写工具（换通道）同样被拦") {
        val pay = ScriptedTool("pay", readOnly = false) { delay(500); ToolResult.ok(message = "paid") }
        val click = ScriptedTool("click", readOnly = false) { ToolResult.ok(message = "clicked") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(pay); register(click) }, fg,
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        exec.call("pay")
        val out = exec.call("click")
        assertEquals("换工具也拦", UnknownReplay.CODE_BLOCKED, out.code)
        assertEquals("另一种写法也没执行", 0, click.calls)
    }

    check("UR-04 只读调用放行；失败的只读不算核实，写仍被拦") {
        var peekOk = false
        val pay = ScriptedTool("pay", readOnly = false) { delay(500); ToolResult.ok(message = "paid") }
        val peek = ScriptedTool("peek", readOnly = true) {
            if (peekOk) ToolResult.ok(message = "screen") else ToolResult.fail("service_not_ready", "没就绪", "稍后重试")
        }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(pay); register(peek) }, fg,
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        exec.call("pay")
        val peekOut = exec.call("peek")
        assertEquals("只读必须放行", "service_not_ready", peekOut.code)
        assertEquals("只读确实执行了", 1, peek.calls)
        val blocked = exec.call("pay")
        assertEquals("只读失败不等于核实，写仍拦", UnknownReplay.CODE_BLOCKED, blocked.code)
    }

    check("UR-05 成功的只读调用解除拦截，之后写操作恢复") {
        var slow = true
        val pay = ScriptedTool("pay", readOnly = false) {
            if (slow) delay(500)
            ToolResult.ok(message = "paid")
        }
        val peek = ScriptedTool("peek", readOnly = true) { ToolResult.ok(message = "screen") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(pay); register(peek) }, fg,
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        assertEquals("第一次写超时", "tool_timeout_unknown", exec.call("pay").code)
        slow = false
        assertEquals("只读成功", "ok", exec.call("peek").code)
        assertEquals("未知已清", null, fg.unknownReplay.pending())
        assertEquals("写恢复执行", "ok", exec.call("pay").code)
        assertEquals("恢复后真的又执行了一次", 2, pay.calls)
    }

    check("UR-06 只读超时不算结果不明，不拦后续写操作") {
        val peek = ScriptedTool("peek", readOnly = true) { delay(500); ToolResult.ok(message = "slow") }
        val click = ScriptedTool("click", readOnly = false) { ToolResult.ok(message = "clicked") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(peek); register(click) }, fg,
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        assertEquals("只读超时码", "tool_timeout", exec.call("peek").code)
        assertEquals("只读超时不建未知", null, fg.unknownReplay.pending())
        assertEquals("后续写照常", "ok", exec.call("click").code)
        assertEquals("写真的执行了", 1, click.calls)
    }

    check("UR-07 写工具自己报 timeout / mcp_timeout 也建未知") {
        val shell = ScriptedTool("shell_run", readOnly = false) { ToolResult.fail("timeout", "命令可能仍在后台", "先核实") }
        val mcp = ScriptedTool("mcp_write", readOnly = false) { ToolResult.fail("mcp_timeout", "远端超时", "先核实") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(shell); register(mcp) }, fg,
            readOnlyBudgetMs = 500L, writeBudgetMs = 500L
        )
        assertEquals("shell timeout", "timeout", exec.call("shell_run").code)
        assertEquals("shell 自报超时建未知", "shell_run", fg.unknownReplay.pending()?.tool)
        fg.resetForTurn()
        assertEquals("mcp_timeout", "mcp_timeout", exec.call("mcp_write").code)
        assertEquals("MCP 写超时建未知", "mcp_write", fg.unknownReplay.pending()?.tool)
    }

    check("UR-08 普通失败不建未知，后续写照常") {
        val failWrite = ScriptedTool("wet", readOnly = false) { ToolResult.fail("shell_failed", "退出码 1", "看 stderr") }
        val other = ScriptedTool("other", readOnly = false) { ToolResult.ok(message = "ok") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(failWrite); register(other) }, fg,
            readOnlyBudgetMs = 200L, writeBudgetMs = 200L
        )
        assertEquals("普通失败码", "shell_failed", exec.call("wet").code)
        assertEquals("不该建未知", null, fg.unknownReplay.pending())
        assertEquals("后续写照常", "ok", exec.call("other").code)
    }

    check("UR-09 拦截发生在审批之前（不会先弹一张允许卡）") {
        val pay = ScriptedTool("pay", readOnly = false) { delay(500); ToolResult.ok(message = "paid") }
        val askTool = ScriptedTool("danger_write", readOnly = false, needsApproval = true) {
            ToolResult.ok(message = "done")
        }
        val fg = FailureGuard()
        // Consent.unset = 需要审批的工具一律拒成 no_approver；若被未知守卫先拦，拿到的是 unknown_needs_verify
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(pay); register(askTool) }, fg,
            consent = Consent.unset("uri-test"),
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        exec.call("pay")
        val out = exec.call("danger_write")
        assertEquals("未知守卫在审批之前拦下", UnknownReplay.CODE_BLOCKED, out.code)
        assertEquals("没有走到审批那一步（否则是 no_approver）", 0, askTool.calls)
    }

    check("UR-10 回合入口 resetForTurn 后，新回合写操作恢复") {
        val pay = ScriptedTool("pay", readOnly = false) { delay(500); ToolResult.ok(message = "paid") }
        val other = ScriptedTool("other", readOnly = false) { ToolResult.ok(message = "ok") }
        val fg = FailureGuard()
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(pay); register(other) }, fg,
            readOnlyBudgetMs = 40L, writeBudgetMs = 40L
        )
        exec.call("pay")
        assertEquals("未知在案", UnknownReplay.CODE_BLOCKED, exec.call("other").code)
        fg.resetForTurn()
        assertEquals("换回合清空", "ok", exec.call("other").code)
        assertEquals("真的执行了", 1, other.calls)
    }
}

fun main() {
    println("=== 结果不明的动作不许重放（UnknownReplay，§11.17.7 第 3 条）===")
    runBlocking { main2() }
    println("\n=== 结果：$passed 通过 / ${failures.size} 失败 ===")
    if (failures.isNotEmpty()) {
        failures.forEach { println("  FAILED: $it") }
        kotlin.system.exitProcess(1)
    }
}
