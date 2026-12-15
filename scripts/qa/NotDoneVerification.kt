/**
 * 「没做，为什么」harness（§11.19.6，纯 JVM）。
 *
 * 单测钉纯函数与账本；这里钉**执行器里真的接上了**：
 *  - 用户点拒绝 → 记 REFUSED（且键里带前台包名与动作锚点，与坑图同源）；
 *  - 没人回应 → 记 UNANSWERED，绝不能写成 REFUSED；
 *  - 同一调用第 2 次失败 → 记 STUCK，且只记那一次（被熔断拦下的重复不再涨次数）；
 *  - 同位置再拒绝 → 次数累加，审批卡拿到的是最近一条；
 *  - 单例落盘 / 重开读回 / 清空不复活；不同应用不串。
 *
 * 运行：scripts/qa/run-notdone-verification.sh
 */
import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.Consent
import com.beichen.polaris.core.FailureGuard
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolRegistry
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.NotDone
import com.beichen.polaris.core.agent.NotDoneBook
import com.beichen.polaris.core.agent.NotDoneReason
import com.beichen.polaris.core.agent.RegistryToolExecutor
import com.beichen.polaris.core.agent.ToolCallOutcome
import com.beichen.polaris.core.agent.ToolDescriptor
import com.beichen.polaris.notdone.NotDoneStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files

private var passed = 0
private var failed = 0

private suspend fun check(name: String, block: suspend () -> Unit) {
    try {
        block()
        passed++
        println("  PASS  $name")
    } catch (t: Throwable) {
        failed++
        println("  FAIL  $name -> ${t.message}")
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

private fun assertNotNull(value: Any?) {
    if (value == null) throw AssertionError("期望非 null，实际 null")
}

private fun assertNotNull(msg: String, value: Any?) {
    if (value == null) throw AssertionError("$msg：期望非 null，实际 null")
}

private fun tmpDir(name: String): File =
    File(System.getProperty("java.io.tmpdir"), "qa-notdone-$name-${System.nanoTime()}").apply { mkdirs() }

/** 可控假工具：按名字与 readOnly / needsApproval 造，结果由 lambda 给。 */
private class ScriptedTool(
    override val name: String,
    override val readOnly: Boolean = false,
    override val needsApproval: Boolean = false,
    private val block: suspend () -> ToolResult = { ToolResult.ok(message = "ok") }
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

private fun tapArgs() = buildJsonObject { put("text", "确认") }

private suspend fun RegistryToolExecutor.tap(args: JsonObject = tapArgs()): ToolCallOutcome.Completed =
    execute(ToolCall("call-tap", "ui_tap", args), descriptorOf("ui_tap")) as ToolCallOutcome.Completed

private val PKG = "com.tencent.mm"
private val SITE = "$PKG/ui_tap#确认"

fun main() = runBlocking {
    println("=== §11.19.6 没做的事（NotDone）===")

    // ------------------------------------------------ 审批拒绝 / 没人回应
    check("N-01 用户点拒绝 → 执行器的审批拒绝分支记一条 REFUSED（键含包名与动作）") {
        val dir = tmpDir("n01")
        val book = NotDoneStore.of(dir)
        val tool = ScriptedTool("ui_tap", needsApproval = true)
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(tool) },
            FailureGuard(null, book),
            consent = Consent.ask { _, _ -> false },
            foregroundPackage = { PKG }
        )
        val out = exec.tap()
        assertEquals("approval_denied", out.code)
        assertEquals("被拒的调用不得真的执行", 0, tool.calls)
        val note = book.latestAt(SITE, System.currentTimeMillis())
        assertNotNull("应记下这一处", note)
        assertEquals("用户拒绝应记成 REFUSED", NotDoneReason.REFUSED.code, note!!.reason)
        assertEquals(1, note.hits)
        val hint = NotDone.hintOf(note, System.currentTimeMillis())
        assertTrue("提示应说被拒绝：$hint", "被你拒绝" in hint)
        assertTrue("提示应保留用户决定权：$hint", "这次允不允许仍由你定" in hint)
        dir.deleteRecursively()
    }

    check("N-02 确认卡没人回应 → 记 UNANSWERED，不是 REFUSED") {
        val dir = tmpDir("n02")
        val book = NotDoneStore.of(dir)
        val tool = ScriptedTool("ui_tap", needsApproval = true)
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(tool) },
            FailureGuard(null, book),
            consent = Consent.ask { _, _ -> null },
            foregroundPackage = { PKG }
        )
        val out = exec.tap()
        assertEquals("approval_timeout", out.code)
        val note = book.latestAt(SITE, System.currentTimeMillis())
        assertNotNull("应记下这一处", note)
        assertEquals("超时应记成 UNANSWERED", NotDoneReason.UNANSWERED.code, note!!.reason)
        assertTrue("不能记成被拒：${note.reason}", note.reason != NotDoneReason.REFUSED.code)
        val hint = NotDone.hintOf(note, System.currentTimeMillis())
        assertTrue("提示必须说不是拒绝：$hint", "不是拒绝" in hint)
        dir.deleteRecursively()
    }

    check("N-03 同一处再拒绝一次 → 次数累加，仍是最近一条") {
        val dir = tmpDir("n03")
        val book = NotDoneStore.of(dir)
        val tool = ScriptedTool("ui_tap", needsApproval = true)
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(tool) },
            FailureGuard(null, book),
            consent = Consent.ask { _, _ -> false },
            foregroundPackage = { PKG }
        )
        exec.tap()
        exec.tap()
        val note = book.latestAt(SITE, System.currentTimeMillis())
        assertEquals("两次拒绝应累计", 2, note!!.hits)
        assertTrue("提示应带累计次数", "累计 2 次" in NotDone.hintOf(note, System.currentTimeMillis()))
        dir.deleteRecursively()
    }

    check("N-04 换一个应用、同一动作 → 不串（键里有包名）") {
        val dir = tmpDir("n04")
        val book = NotDoneStore.of(dir)
        val tool = ScriptedTool("ui_tap", needsApproval = true)
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(tool) },
            FailureGuard(null, book),
            consent = Consent.ask { _, _ -> false },
            foregroundPackage = { PKG }
        )
        exec.tap()
        assertEquals("另一个应用不该查到这个位置", null, book.latestAt("com.other.app/ui_tap#确认", System.currentTimeMillis()))
        dir.deleteRecursively()
    }

    // ------------------------------------------------ 反复失败（STUCK）
    check("N-05 同一调用第 1 次失败不记、第 2 次失败记一条 STUCK") {
        val dir = tmpDir("n05")
        val book = NotDoneStore.of(dir)
        val tool = ScriptedTool("ui_tap", needsApproval = false) {
            ToolResult.fail(code = "click_not_found", message = "没找到那个按钮", hint = "换一个按钮再试")
        }
        val fg = FailureGuard(null, book)
        val exec = RegistryToolExecutor(
            ToolRegistry().apply { register(tool) },
            fg,
            foregroundPackage = { PKG }
        )
        exec.tap()
        assertEquals("第 1 次失败还不算放弃", 0, book.size())
        exec.tap()
        val note = book.latestAt(SITE, System.currentTimeMillis())
        assertNotNull("第 2 次失败应记 STUCK", note)
        assertEquals(NotDoneReason.STUCK.code, note!!.reason)
        assertEquals(1, note.hits)
        // 第 3 次被熔断拦下（根本没执行），次数不再涨。
        val callsBefore = tool.calls
        assertEquals("前两次真的执行了", 2, callsBefore)
        exec.tap()
        assertEquals("熔断后不应再执行", 0, tool.calls - callsBefore)
        assertEquals("被拦下的重复不应再涨次数", 1, book.latestAt(SITE, System.currentTimeMillis())!!.hits)
        dir.deleteRecursively()
    }

    // ------------------------------------------------ 落盘 / 单例
    check("N-06 单例落盘位置在 files/notdone/notdone.json，重开读回") {
        val dir = tmpDir("n06")
        val book = NotDoneStore.of(dir)
        book.record(SITE, NotDoneReason.REFUSED, tool = "ui_tap", sample = "{\"text\":\"确认\"}", at = 1_000_000L)
        val file = File(dir, "notdone/notdone.json")
        assertTrue("应写到 files/notdone/notdone.json", file.exists())
        NotDoneStore.reset()
        val reopened = NotDoneStore.of(dir)
        val note = reopened.latestAt(SITE, 1_000_000L)
        assertNotNull("重开应还在", note)
        assertEquals(NotDoneReason.REFUSED.code, note!!.reason)
        dir.deleteRecursively()
    }

    check("N-07 同一 filesDir 拿到同一个实例；清空后重开仍是空（不复活）") {
        val dir = tmpDir("n07")
        val a = NotDoneStore.of(dir)
        val b = NotDoneStore.of(dir)
        assertTrue("应是同一个单例", a === b)
        a.record(SITE, NotDoneReason.REFUSED, at = 2_000_000L)
        a.clear()
        assertEquals(0, b.size())
        NotDoneStore.reset()
        assertEquals("清空已落盘，重开不复活", 0, NotDoneStore.of(dir).size())
        dir.deleteRecursively()
    }

    check("N-08 只提醒不改判定：过期的记录查不到，不会出现在审批卡上") {
        val dir = tmpDir("n08")
        val book = NotDoneStore.of(dir)
        val old = 20_000_000_000L
        book.record(SITE, NotDoneReason.REFUSED, at = old)
        // 31 天后：超过 30 天保留期。
        assertEquals(null, book.latestAt(SITE, old + 31L * 24 * 3_600_000L))
        dir.deleteRecursively()
    }

    println("\nRESULT PASS=$passed FAIL=$failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
