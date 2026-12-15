/**
 * §11.17.7 第 4 条验证：shell_run 的命令字节上限（2048 字节，UTF-8）。
 *
 * 单测（`ShellCommandLimitsTest`）钉边界与字节算法；这里钉 Android 侧接线：
 *  1. **真的走 ShellRunTool.execute 就被拒**，不是只写了个没人调的工具类；
 *  2. **拒绝不发生在审批之后**——超长命令 needsApprovalFor 返回 false（不会先弹窗再拒）；
 *  3. 2048 字节内的命令不被长度判据拦下（只读 `ls` 照常不弹审批）；
 *  4. 工具描述与系统提示都写明了 2048 字节，模型知道为什么要拆。
 */
import com.beichen.polaris.core.terminal.ShellCommandLimits
import com.beichen.polaris.core.terminal.TerminalSessionPool
import com.beichen.polaris.core.terminal.backend.TerminalBackendSource
import com.beichen.polaris.tools.ShellRunTool
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

private var pass = 0
private var fail = 0

private fun check(name: String, body: suspend () -> Unit) {
    try {
        kotlinx.coroutines.runBlocking { body() }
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

private fun assertContains(msg: String, text: String?, needle: String) {
    if (text?.contains(needle) != true) throw AssertionError("$msg：缺 <$needle> in <${text?.take(160)}>")
}

private fun shellPool(): TerminalSessionPool =
    TerminalSessionPool(TerminalBackendSource { _, _ -> null })

private fun args(command: String): JsonObject = buildJsonObject {
    put("command", JsonPrimitive(command))
}

private fun ascii(n: Int) = "a".repeat(n)

fun main() {
    println("[1/2] 执行层：超长命令被拒，边界内的不因长度被拒")

    check("2049 字节命令直接返回 command_too_long，不截断执行") {
        val tool = ShellRunTool(shellPool())
        val r = tool.execute(args(ascii(2049)))
        assertTrue("应失败：${r.code}", !r.ok)
        assertTrue("code 不对：${r.code}", r.code == "command_too_long")
        assertContains("message", r.message, "2049 字节")
        assertContains("message", r.message, "2048 字节")
        assertContains("message", r.message, "超出 1 字节")
        assertContains("message", r.message, "不会截断")
        assertContains("hint", r.hint, "write_file")
        assertContains("hint", r.hint, "不要原样重试")
    }

    check("中文按 UTF-8 字节：683 字（2049 字节）被拒") {
        val tool = ShellRunTool(shellPool())
        val r = tool.execute(args("测".repeat(683)))
        assertTrue("code 不对：${r.code}", r.code == "command_too_long")
        assertContains("message", r.message, "2049 字节")
    }

    check("恰好 2048 字节不因长度被拒") {
        val tool = ShellRunTool(shellPool())
        val r = try {
            tool.execute(args("echo " + ascii(2043)))
        } catch (t: Throwable) {
            throw AssertionError("2048 字节的命令不该抛异常：${t.message}")
        }
        assertTrue("2048 字节被长度判据误拦：${r.code}", r.code != "command_too_long")
    }

    println("[2/2] 审批层与文案：超长不先弹窗；描述写明上限")

    check("超长写命令 needsApprovalFor=false（必然拒绝，不必问用户）") {
        val tool = ShellRunTool(shellPool())
        assertTrue("超长 rm 仍要弹审批", !tool.needsApprovalFor(args("rm -rf x; " + ascii(2049))))
        // 对照：同形态的短命令照常要审批 / 只读照常不问。
        assertTrue("短 rm 应该要审批", tool.needsApprovalFor(args("rm -rf notes")))
        assertTrue("ls 不该要审批", !tool.needsApprovalFor(args("ls -la")))
    }

    check("恰好 2048 字节的写命令仍走正常审批（上限不是豁免）") {
        val tool = ShellRunTool(shellPool())
        val cmd = "rm -rf " + ascii(2040)
        assertTrue("长度=${ShellCommandLimits.check(cmd).bytes}", ShellCommandLimits.check(cmd).ok)
        assertTrue("2048 字节内的写命令应该要审批", tool.needsApprovalFor(args(cmd)))
    }

    check("工具描述与系统提示写明 2048 字节上限") {
        val tool = ShellRunTool(shellPool())
        assertContains("description", tool.description, "2048 字节")
        assertContains("description", tool.description, "不会截断执行")
        assertContains("systemPrompt", tool.systemPrompt, "2048 字节")
        assertContains("systemPrompt", tool.systemPrompt, "退出码照常返回")
    }

    check("读源码：检查位置在空命令校验之后、身份解析之前；审批层先判长度") {
        val s = File("app/src/main/java/com/beichen/polaris/tools/ShellTool.kt").readText()
        val body = s.substringAfter("override suspend fun execute").substringBefore("class ShellCloseTool")
        val blankAt = body.indexOf("command.isBlank()")
        val checkAt = body.indexOf("ShellCommandLimits.check(command)")
        val identityAt = body.indexOf("rawIdentity")
        assertTrue("execute 里没调用 ShellCommandLimits.check", checkAt > 0)
        assertTrue("长度检查应在空命令校验之后", checkAt > blankAt)
        assertTrue("长度检查应在身份解析之前（省掉无谓分支）", identityAt > checkAt)
        val approval = s.substringAfter("override fun needsApprovalFor").substringBefore("override suspend fun execute")
        assertTrue("needsApprovalFor 没先判长度", approval.indexOf("ShellCommandLimits.fits(command)") in 0..approval.indexOf("CommandReview.of"))
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
