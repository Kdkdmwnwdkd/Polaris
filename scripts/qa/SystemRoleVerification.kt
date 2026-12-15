/**
 * §11.21.4 ① 系统角色 harness（纯 JVM，不加载 Android）。
 *
 * 单测钉每个函数的边界；这里钉**整条链读起来的结论**，以及三件只有「代码在、接线不在」
 * 时才会坏的事：
 *
 *  - 查了但没拼进审批卡（提示写好了，用户永远看不见）；
 *  - 每条审批都去查（本该只在卸载前查，三秒预算乘上每次点击就是天天卡顿）；
 *  - 查不到时说了「未发现风险」——假承诺，用户会以为查过了。
 */
import com.beichen.polaris.core.effects.SystemRole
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

/** 源码断言（见 SettingUndoVerification 里的同一理由：让断言普查看得见）。 */
private fun assertContains(msg: String, src: String, needle: String) {
    if (!src.contains(needle)) throw AssertionError("$msg（缺：$needle）")
}

/** 真实 `settings get secure default_input_method` 的输出。 */
private const val IM_OUT = "com.sohu.inputmethod.sogou/.SogouIME"

/** 真实 `cmd package resolve-activity --brief … HOME` 的输出。 */
private const val HOME_OUT = "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n" +
    "com.miui.home/.launcher.Launcher"

/** 真实 `settings get secure enabled_accessibility_services` 的输出。 */
private const val A11Y_OUT = "com.beichen.polaris/.automation.AgentAccessibilityService"

fun main() {
    println("=== 系统角色（§11.21.4 ①）===")

    check("整链：卸默认输入法时，审批卡第一行就是「无法输入文字」") {
        val roles = SystemRole.rolesOf("com.sohu.inputmethod.sogou", IM_OUT, HOME_OUT, A11Y_OUT)
        assertEquals("只占输入法一个角色", setOf(SystemRole.Role.INPUT_METHOD), roles)
        val line = SystemRole.warning("com.sohu.inputmethod.sogou", roles, "搜狗输入法")
        assertTrue("必须说清后果，实际：$line", "无法输入文字" in line)
        assertTrue("必须给下一步，实际：$line", "先装好另一个输入法" in line)
        assertTrue("必须带应用名，实际：$line", "「搜狗输入法」" in line)
    }

    check("整链：卸默认桌面时说的是「桌面可能空白」，不是输入法那句") {
        val roles = SystemRole.rolesOf("com.miui.home", IM_OUT, HOME_OUT, A11Y_OUT)
        assertEquals("只占桌面一个角色", setOf(SystemRole.Role.HOME), roles)
        val line = SystemRole.warning("com.miui.home", roles, "系统桌面")
        assertTrue("实际：$line", "桌面可能空白" in line)
        assertTrue("不能串到输入法，实际：$line", "输入文字" !in line)
    }

    check("整链：北辰自己就是无障碍服务——卸它会断掉自动化") {
        val roles = SystemRole.rolesOf(
            "com.beichen.polaris", IM_OUT, HOME_OUT, A11Y_OUT
        )
        assertEquals("只占无障碍一个角色", setOf(SystemRole.Role.SCREEN_READER), roles)
        val line = SystemRole.warning("com.beichen.polaris", roles, "北辰")
        assertTrue("实际：$line", "自动化与读屏" in line)
    }

    check("前缀不算命中：卸 com.foo 不能弹「它是默认桌面」（那是 com.foobar）") {
        val roles = SystemRole.rolesOf(
            "com.foo",
            "com.foobar/.Ime",
            "com.foobar/.Home",
            "com.foobar/.Svc"
        )
        assertEquals("一个都不该命中", emptySet<SystemRole.Role>(), roles)
        assertEquals("没角色就没有那一行", "", SystemRole.warning("com.foo", roles, "小A"))
    }

    check("查不到时是空串，不是「未发现风险」") {
        val roles = SystemRole.rolesOf("com.x", "", "", "")
        assertEquals("没角色", emptySet<SystemRole.Role>(), roles)
        assertEquals("空结果什么都不说", "", SystemRole.warning("com.x", roles, "某应用"))
    }

    check("两条真实输出混着脏值也不炸：null 当没设，不制造假角色") {
        val roles = SystemRole.rolesOf("com.x", "null", "No activity found", "null")
        assertEquals("脏值不制造角色", emptySet<SystemRole.Role>(), roles)
    }

    // ---------- 接线：只能读源码 ----------
    val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
    val probe = File("app/src/main/java/com/beichen/polaris/automation/SystemRoleProbe.kt").readText()

    check("只在卸载前查：每条审批都查会天天卡三秒") {
        assertContains(
            "必须按工具名收窄，否则 ui_tap 每次点击都多三次 shell",
            vm,
            "if (toolName == \"app_uninstall\") {"
        )
        assertContains("必须真的调查询", vm, "SystemRoleProbe.warningFor(app, it)")
    }

    check("查到的角色必须拼进审批预览，否则用户看不见") {
        // 2026-12-14：卡片正文改成 body（角色行 + 撤销提示 + 预览，空行不拼）——
        // 角色行不再单独拼 `roles\npreview`，但「必须出现在卡片上」这条没变。
        assertContains(
            "角色行必须进卡片正文（非空时才拼）",
            vm,
            "listOf(roles, holders, undoNote.orEmpty(), lastTime, preview).filter { it.isNotEmpty() }.joinToString(\"\\n\")"
        )
        assertContains("卡片正文必须真的用这份 body", vm, "argsPreview = body,")
        assertContains(
            "浮层必须与卡片同一份正文（它不走 ApprovalRequest）",
            vm,
            "ApprovalBridge.publish(toolName, body, grant.memoLabel, grant.memorizable)"
        )
    }

    check("查询走 Shizuku UserService，超时整体封顶，失败不抛") {
        assertContains("必须走 execViaUserService", probe, "ShizukuShell.execViaUserService(command, timeoutSec = 1)")
        assertContains("整体预算必须存在", probe, "withTimeoutOrNull(TOTAL_BUDGET_MS)")
        assertContains("失败要吞掉，不能拖垮卸载", probe, ".getOrDefault(\"\")")
    }

    check("三条查询都在：少一条就少一类灾难提示") {
        assertContains("默认输入法", probe, "settings get secure default_input_method")
        assertContains("默认桌面", probe, "android.intent.category.HOME")
        assertContains("无障碍", probe, "settings get secure enabled_accessibility_services")
    }

    check("不写假承诺：全仓不得出现「未发现风险」类文案") {
        val all = listOf(
            "core/src/main/java/com/beichen/polaris/core/effects/SystemRole.kt",
            "app/src/main/java/com/beichen/polaris/automation/SystemRoleProbe.kt"
        ).joinToString("\n") { File(it).readText() }
        // 查的是**代码里的字符串字面量**（带引号），注释里讨论这条规则不算违反。
        assertTrue("空结果必须什么都不说", "\"未发现风险\"" !in all && "\"没有风险\"" !in all)
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
