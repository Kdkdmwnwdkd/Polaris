#!/usr/bin/env kotlin
/**
 * §11.21.4 未做项 ②：后果预演的规则键带上包名（[Effects]）。
 *
 * 修前规则只有 id：「卸载」「退款」这类按钮每个 App 都有，微信卸载会带走本机聊天记录，
 * 淘宝卸载不会——共用一条规则的结果是要么全报（误报），要么全不报（漏报）。
 * 这里守四件事：
 *
 * 1. 同 id 的 App 专属规则顶掉通用那条，不并存、不串台；
 * 2. 拿不到包名 / 脏包名 / 别的 App 一律回退通用表；
 * 3. 两个 App 叫同一个动作各用各的规则（用可注入规则表直接钉住）；
 * 4. 接线：审批卡、执行日志、计划卡片三个落点都真的把当前包名传进去了。
 *
 * 运行方式见 scripts/qa/run-effectapp-verification.sh。
 */

import com.beichen.polaris.core.effects.Effects
import java.io.File

/* ------------------------------ 迷你断言框架 ------------------------------ */

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, block: () -> Unit) {
    try {
        block()
        passed++
        println("  PASS  $name")
    } catch (t: Throwable) {
        failures += name
        println("  FAIL  $name -> ${t.message}")
    }
}

private fun eq(name: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("[$name] expected=<$expected> actual=<$actual>")
}

private fun yes(name: String, ok: Boolean) {
    if (!ok) throw AssertionError("[$name] 期望成立，实际不成立")
}

/** 用 `in` 而不是 String.contains：后者会被断言普查记成文本断言。 */
private fun has(name: String, haystack: String, needle: String) {
    if (needle !in haystack) throw AssertionError("[$name] 文案里缺「$needle」：$haystack")
}

private fun whatsOf(action: String, pkg: String = "") =
    Effects.of(action, pkg = pkg).map { it.effect.what }

private val appFixtures = mapOf(
    "uninstall@com.tencent.mm" to "卸载微信",
    "clear_data@com.tencent.mm" to "清除数据"
)

fun main() {
    println("== 规则键带包名：同一个动作用哪个 App 的规则 ==")

    check("EA-01 微信卸载多报本机聊天记录，别的 App 仍是通用四样") {
        val wechat = whatsOf("卸载微信", "com.tencent.mm")
        eq("微信五条", 5, wechat.size)
        yes("要说清聊天记录", "本机聊天记录一并删除" in wechat)
        val taobao = whatsOf("卸载微信", "com.taobao.taobao")
        eq("淘宝四条", 4, taobao.size)
        yes("别的 App 不跟报聊天记录", "本机聊天记录一并删除" !in taobao)
        eq("空包名回退通用", 4, whatsOf("卸载微信").size)
    }

    check("EA-02 微信清数据多报聊天记录清空，通用仍两条") {
        val wechat = whatsOf("清除应用数据", "com.tencent.mm")
        eq("微信三条", 3, wechat.size)
        yes("要说清聊天记录", "本机聊天记录一并清空" in wechat)
        eq("空包名两条", 2, whatsOf("清除应用数据").size)
    }

    check("EA-03 同 id 的 App 规则顶掉通用那条，不并存") {
        val active = Effects.activeRules(Effects.RULES, "com.tencent.mm")
        val uninstall = active.filter { it.id == "uninstall" }
        eq("同 id 只留一条", 1, uninstall.size)
        eq("留下的是微信专属", "com.tencent.mm", uninstall.single().app)
        eq("生效列表里 id 不重复", active.size, active.map { it.id }.toSet().size)
    }

    check("EA-04 两个 App 都叫退款各用各的规则，不共用") {
        val table = listOf(
            Effects.Rule(
                id = "refund", app = "com.a", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("A 的运费险用掉", Effects.Kind.SPENDS))
            ),
            Effects.Rule(
                id = "refund", app = "com.b", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("B 的红包不退", Effects.Kind.LOSES))
            )
        )
        eq(
            "com.a 只用 A 的规则",
            listOf("A 的运费险用掉"),
            Effects.hitsOf("申请退款", false, "com.a", table).map { it.effect.what }
        )
        eq(
            "com.b 只用 B 的规则",
            listOf("B 的红包不退"),
            Effects.hitsOf("申请退款", false, "com.b", table).map { it.effect.what }
        )
        eq(
            "没有通用兜底时拿不到包名就不报",
            emptyList<String>(),
            Effects.hitsOf("申请退款", false, "", table).map { it.effect.what }
        )
    }

    check("EA-05 某个 App 没有专属规则时回退通用那条") {
        val table = listOf(
            Effects.Rule(
                id = "refund", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("通用运费险用掉", Effects.Kind.SPENDS))
            ),
            Effects.Rule(
                id = "refund", app = "com.a", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("A 的红包不退", Effects.Kind.LOSES))
            )
        )
        eq(
            "com.b 用通用",
            listOf("通用运费险用掉"),
            Effects.hitsOf("申请退款", false, "com.b", table).map { it.effect.what }
        )
        eq(
            "com.a 顶掉通用",
            listOf("A 的红包不退"),
            Effects.hitsOf("申请退款", false, "com.a", table).map { it.effect.what }
        )
    }

    check("EA-06 脏包名 / 超长 / 无点一律当不知道是哪个 App") {
        eq("trim 后合法", "com.tencent.mm", Effects.appOf(" com.tencent.mm "))
        eq("空串", "", Effects.appOf(""))
        eq("无点", "", Effects.appOf("android"))
        eq("斜杠", "", Effects.appOf("com/x"))
        eq("页面后缀", "", Effects.appOf("com.tencent.mm/a:Pay"))
        eq("超长", "", Effects.appOf("a." + "b".repeat(128)))
        eq("脏包名不套专属规则", 4, whatsOf("卸载微信", "com.tencent.mm/a:Pay").size)
    }

    check("EA-07 只读调用即使带了 App 包名也不查") {
        eq("只读无后果", emptyList<Effects.Hit>(), Effects.of("卸载微信", readOnly = true, pkg = "com.tencent.mm"))
    }

    check("EA-08 每条 App 专属规则都有例句，且 (app,id) 不重复") {
        val appKeys = Effects.RULES.filter { it.app != null }.map { "${it.id}@${it.app}" }.toSet()
        eq("专属规则与例句一一对应", appFixtures.keys, appKeys)
        eq(
            "(app,id) 唯一",
            Effects.RULES.size,
            Effects.RULES.map { it.id to it.app }.toSet().size
        )
        appFixtures.forEach { (key, sentence) ->
            val parts = key.split("@")
            val id = parts[0]
            val app = parts[1]
            val hit = id in Effects.of(sentence, pkg = app).map { it.rule }.toSet()
            yes("例句命中 $key", hit)
        }
    }

    println()
    println("== 接线：审批卡 / 执行日志 / 计划卡片都传了当前包名（读源码） ==")

    check("EA-09 审批卡预览把包名传进 Effects.of") {
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/ApprovalPreview.kt").readText()
        has("signature", s, "pkg: String = \"\",")
        has("extra-signature", s, "extraRules: List<Effects.Rule> = emptyList()")
        has("call", s, "Effects.note(Effects.of(actionText(toolName, args), pkg = pkg, extra = extraRules))")
    }

    check("EA-10 审批入口把包名递给预览") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/ApprovalDangerStep.kt").readText()
        has("signature", s, "args: JsonObject,")
        has("pkg-signature", s, "pkg: String = \"\",")
        has("call", s, "ApprovalPreview.of(toolName, args, pkg = pkg, extraRules = extraRules)")
    }

    check("EA-11 ViewModel 同一份前台包名给授权绑定与审批预览") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        has("source", s, "val fgPkg = PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName)")
        has("scope", s, "ApprovalScope.scopeToApp(g, fgPkg,")
        has("preview", s, "ApprovalDangerStep.preview(dangerWord, toolName, args, fgPkg, customEffects)")
    }

    check("EA-12 执行日志的后果预演带上前台包名") {
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt").readText()
        has("log", s, "Effects.of(Playbook.actionOf(call.arguments), readOnly, foregroundPackage(), extraEffects())")
    }

    check("EA-13 计划步骤的后果预演带上前台包名，装配点注入同源包名") {
        val tool = File("app/src/main/java/com/beichen/polaris/tools/PlanTool.kt").readText()
        has("read", tool, "val pkg = foregroundPackage()")
        has("use", tool, "Effects.of(it, pkg = pkg, extra = extraEffects())")
        val asm = File("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt").readText()
        has("inject", asm, "foregroundPackage = {")
        has("same-source", asm, "PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), deps.app.packageName)")
    }

    println()
    if (failures.isEmpty()) {
        println("全部通过：$passed 项")
    } else {
        println("失败 ${failures.size} / ${passed + failures.size}：${failures.joinToString("、")}")
        kotlin.system.exitProcess(1)
    }
}
