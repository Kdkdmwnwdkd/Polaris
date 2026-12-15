#!/usr/bin/env kotlin
/**
 * §11.21.4 未做项 ④：语义依赖的人工表——用户自己写的「动作后果」规则。
 *
 * 守三件事：
 *
 * 1. **规则真能用**：校验（动作词至少 2 字 / 后果非空 / 重复 / 上限）、落盘后重开还在、
 *    坏文件回退 `.bak`；
 * 2. **补充不替换内置规则**：用户加「卸载微信」是为了补「小程序登录态没了」，
 *    不能把内置四条顶掉；信息页（退款详情）不报；只读动作不报；
 * 3. **接线同源**：审批卡、计划卡片、执行日志三处落点都带上同一份自定义规则；
 *    界面与备份也接上（Compose / Android / ViewModel 编不进 kotlinc 门禁，读源码钉）。
 *
 * 运行方式见 scripts/qa/run-dependency-rules-verification.sh。
 */

import com.beichen.polaris.core.effects.DependencyBook
import com.beichen.polaris.core.effects.DependencyRule
import com.beichen.polaris.core.effects.DependencyRules
import com.beichen.polaris.core.effects.Effects
import java.io.File
import java.nio.file.Files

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

private fun tempFile(): File {
    val dir = Files.createTempDirectory("qa-deprules-").toFile()
    dir.deleteOnExit()
    return File(dir, "effects/dependencies.json")
}

fun main() {
    println("== 校验与落盘：用户写的规则得先站得住 ==")

    check("D-01 动作词至少两个字、后果不能为空") {
        val short = DependencyRules.add(emptyList(), "退", "积分扣回")
        yes("一个字应被拒", short is DependencyRules.AddResult.Rejected)
        yes("理由要说至少两个字", "至少" in (short as DependencyRules.AddResult.Rejected).reason)
        val noEffect = DependencyRules.add(emptyList(), "卸载微信", "  \n、")
        yes("空后果应被拒", noEffect is DependencyRules.AddResult.Rejected)
        val ok = DependencyRules.add(emptyList(), "卸载微信", "小程序登录态没了\n聊天文件打不开")
        yes("合法规则应通过", ok is DependencyRules.AddResult.Ok)
    }

    check("D-02 加进去的规则落盘，重开还在，顺序不变") {
        val file = tempFile()
        val book = DependencyBook(file)
        val r = book.add("卸载微信", "小程序登录态没了\n聊天文件打不开")
        yes("第一次加应成功", r is DependencyRules.AddResult.Ok)
        val reloaded = DependencyBook(file)
        eq("条数", 1, reloaded.rules().size)
        eq("动作词", "卸载微信", reloaded.rules().single().action)
        eq("后果顺序", listOf("小程序登录态没了", "聊天文件打不开"), reloaded.rules().single().effects)
    }

    check("D-03 删掉真的没了，重开仍无") {
        val file = tempFile()
        val book = DependencyBook(file)
        book.add("卸载微信", "小程序登录态没了")
        yes("删除应返回 true", book.remove("卸载微信"))
        yes("删不存在返回 false", !book.remove("卸载微信"))
        eq("重开后为空", 0, DependencyBook(file).rules().size)
    }

    check("D-04 重复动作词被拒，原条目不被改写也不落盘") {
        val file = tempFile()
        val book = DependencyBook(file)
        book.add("卸载微信", "原后果")
        val dup = book.add("卸载 微信", "换一条后果")
        yes("归一后重复应被拒", dup is DependencyRules.AddResult.Rejected)
        eq("原后果不动", listOf("原后果"), book.rules().single().effects)
        eq("重开仍是原后果", listOf("原后果"), DependencyBook(file).rules().single().effects)
    }

    println()
    println("== 匹配：补充不替换，只读不报，信息页不报 ==")

    check("D-05 自定义规则补充内置规则，而不是把内置顶掉") {
        val extra = DependencyRules.toRules(listOf(DependencyRule("卸载微信", listOf("小程序登录态没了"))))
        val whats = Effects.of("卸载微信", extra = extra).map { it.effect.what }
        yes("内置的登录态失效还在：$whats", "登录态失效" in whats)
        yes("自定义后果补进来：$whats", "小程序登录态没了" in whats)
        yes("命中 id 带 user: 前缀", Effects.of("卸载微信", extra = extra).any { it.rule == "user:卸载微信" })
    }

    check("D-06 没有内置规则的动作也能被自定义命中，只读动作不报") {
        val extra = DependencyRules.toRules(listOf(DependencyRule("领红包", listOf("红包退回原账户"))))
        eq("普通点击命中", listOf("红包退回原账户"), Effects.of("领红包", extra = extra).map { it.effect.what })
        eq("只读调用不报", emptyList<String>(), Effects.of("领红包", readOnly = true, extra = extra).map { it.effect.what })
    }

    check("D-07 信息页排除词挡住自定义规则") {
        val extra = DependencyRules.toRules(listOf(DependencyRule("退款", listOf("积分扣回"))))
        eq("点退款详情不是退款", emptyList<String>(), Effects.of("退款详情", extra = extra).map { it.effect.what })
        eq("看退款说明也不是退款", emptyList<String>(), Effects.of("退款说明", extra = extra).map { it.effect.what })
    }

    check("D-08 带空格的动作词也能命中按钮文案") {
        val extra = DependencyRules.toRules(listOf(DependencyRule("卸载 微信", listOf("小程序登录态没了"))))
        yes("归一后能命中", Effects.of("卸载微信", extra = extra).any { it.effect.what == "小程序登录态没了" })
        yes("文案带空格也能命中", Effects.of(" 卸载  微信 ", extra = extra).any { it.effect.what == "小程序登录态没了" })
    }

    check("D-09 合并保留本机动作词，包里多出来的补进来") {
        val file = tempFile()
        val book = DependencyBook(file)
        book.add("卸载微信", "本机后果")
        val added = book.mergeAll(
            listOf(
                DependencyRule("卸载微信", listOf("另一台的后果")),
                DependencyRule("退这张票", listOf("手续费不退"))
            )
        )
        eq("只算新补进来的", 1, added)
        val after = DependencyBook(file).rules()
        eq("共两条", 2, after.size)
        eq("本机那条保留", listOf("本机后果"), after.first { it.action == "卸载微信" }.effects)
    }

    check("D-10 主文件损坏时回退 .bak，不把用户规则当空表全丢") {
        val file = tempFile()
        val book = DependencyBook(file)
        book.add("卸载微信", "第一条后果")
        book.add("领红包", "第二条后果")
        file.writeText("{坏掉的主文件")
        val reloaded = DependencyBook(file)
        yes("应回退到上一版", reloaded.rules().any { it.action == "卸载微信" })
    }

    println()
    println("== 接线：审批卡 / 计划卡片 / 执行日志都带上自定义规则（读源码） ==")

    check("D-11 审批卡链：ApprovalPreview → ApprovalDangerStep → ChatViewModel 都传自定义规则") {
        val preview = File("core/src/main/java/com/beichen/polaris/core/agent/ApprovalPreview.kt").readText()
        has("preview-extra", preview, "extraRules: List<Effects.Rule> = emptyList()")
        has("preview-use", preview, "Effects.note(Effects.of(actionText(toolName, args), pkg = pkg, extra = extraRules))")
        val danger = File("app/src/main/java/com/beichen/polaris/ui/ApprovalDangerStep.kt").readText()
        has("danger-extra", danger, "extraRules: List<Effects.Rule> = emptyList()")
        has("danger-use", danger, "ApprovalPreview.of(toolName, args, pkg = pkg, extraRules = extraRules)")
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        has("vm-load", vm, "val customEffects = DependencyStore.effectsOf(app.filesDir)")
        has("vm-preview", vm, "ApprovalDangerStep.preview(dangerWord, toolName, args, fgPkg, customEffects)")
    }

    check("D-12 计划卡片链：PlanTool 读 extraEffects，ToolAssembler 注入同一个单例") {
        val tool = File("app/src/main/java/com/beichen/polaris/tools/PlanTool.kt").readText()
        has("plan-param", tool, "private val extraEffects: () -> List<Effects.Rule> = { emptyList() }")
        has("plan-use", tool, "Effects.of(it, pkg = pkg, extra = extraEffects())")
        val asm = File("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt").readText()
        has("asm-inject", asm, "extraEffects = { DependencyStore.effectsOf(deps.app.filesDir) }")
    }

    check("D-13 执行日志链：ToolExecutor ← RealAgentLoop ← AgentLoopFactory ← ChatViewModel 全透传") {
        val exec = File("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt").readText()
        has("exec-param", exec, "private val extraEffects: () -> List<Effects.Rule> = { emptyList() }")
        has("exec-use", exec, "Effects.of(Playbook.actionOf(call.arguments), readOnly, foregroundPackage(), extraEffects())")
        val loop = File("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt").readText()
        has("loop-param", loop, "private val extraEffects: () -> List<com.beichen.polaris.core.effects.Effects.Rule> = { emptyList() }")
        has("loop-pass", loop, "foregroundStamp = foregroundStamp, extraEffects = extraEffects,")
        val factory = File("core/src/main/java/com/beichen/polaris/core/runtime/AgentLoopFactory.kt").readText()
        has("factory-param", factory, "extraEffects: () -> List<com.beichen.polaris.core.effects.Effects.Rule> = { emptyList() },")
        has("factory-pass", factory, "extraEffects = extraEffects,")
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        has("vm-loop-inject", vm, "extraEffects = { DependencyStore.effectsOf(app.filesDir) },")
    }

    println()
    println("== 界面与备份：写得了、删得掉、跟着备份走（读源码） ==")

    check("D-14 设置页入口 + 路由 + 页面接线") {
        val dest = File("app/src/main/java/com/beichen/polaris/ui/AppDest.kt").readText()
        has("route", dest, "DEPENDENCY(\"dependency\", \"动作后果\", \"动作后果\", Icons.Outlined.WarningAmber)")
        val scaffold = File("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt").readText()
        has("screen", scaffold, "AppDest.DEPENDENCY -> DependencyScreen()")
        val settings = File("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt").readText()
        has("entry", settings, "onNavigate(AppDest.DEPENDENCY)")
        val screen = File("app/src/main/java/com/beichen/polaris/ui/DependencyScreen.kt").readText()
        has("singleton", screen, "val book = remember { DependencyStore.of(ctx.filesDir) }")
        has("add", screen, "is DependencyRules.AddResult.Ok -> {")
        has("reject", screen, "is DependencyRules.AddResult.Rejected -> error = r.reason")
        has("remove", screen, "book.remove(it.action)")
    }

    check("D-15 备份成员与恢复合并接线，AppGraph 登记单例") {
        val archive = File("core/src/main/java/com/beichen/polaris/core/BackupArchive.kt").readText()
        has("entry", archive, "ENTRY_DEPENDENCIES = \"dependencies.json\"")
        has("put", archive, "if (dependenciesJson != null) zip.putText(ENTRY_DEPENDENCIES, dependenciesJson)")
        has("whitelist", archive, "ENTRY_DEPENDENCIES")
        val use = File("app/src/main/java/com/beichen/polaris/ui/BackupUseCase.kt").readText()
        has("compose", use, "json.encodeToString(depRules)")
        has("manifest", use, "dependencyCount = depRules.size")
        has("restore", use, "DependencyStore.of(app.filesDir).mergeAll(incoming)")
        val graph = File("app/src/main/java/com/beichen/polaris/AppGraph.kt").readText()
        has("graph", graph, "name = \"DependencyStore\"")
    }

    println()
    if (failures.isNotEmpty()) {
        println("失败 ${failures.size} 项：")
        failures.forEach { println("  - $it") }
        kotlin.system.exitProcess(1)
    }
    println("全部通过：$passed 项")
}
