#!/usr/bin/env kotlin
/**
 * P1-2 App 常识包 harness：内置数据体检 + 共用预算行为 + 接线（读源码）。
 *
 * 纯 JVM：只编译 AppKnowledge.kt 与本文件。数据在 app/src/main/assets/app-knowledge/zh-cn.json，
 * 由工作目录直接读，不碰 Android。
 *
 * 为什么数据也要体检：包是手写 JSON，少一个 pkg、重复一个包、tip 写太长都不会让代码报错，
 * 只会在真机上「那一屏没提示」或把 800 字预算顶掉技能段。
 *
 * 运行方式见 scripts/qa/run-app-knowledge-verification.sh。
 */

import com.beichen.polaris.core.agent.AppKnowledge
import java.io.File

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, block: () -> Unit) {
    try {
        block()
        passed++
        println("  ✅ $name")
    } catch (e: Throwable) {
        failures.add("$name —— ${e.message ?: e.javaClass.simpleName}")
        println("  ❌ $name —— ${e.message ?: e.javaClass.simpleName}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, want: Any?, got: Any?) {
    if (want != got) throw AssertionError("$msg（期望 $want，实际 $got）")
}

private fun read(path: String): String = File(path).readText()

fun main() {
    val assetPath = "app/src/main/assets/app-knowledge/zh-cn.json"
    val text = read(assetPath)
    val pack = AppKnowledge.parse(text)

    println("App 常识包验证（内置数据 + 共用预算 + 接线）")

    check("AKH1 内置包读得出：版本非空、20 个 App、包名唯一") {
        val p = pack ?: throw AssertionError("内置 JSON 解析失败")
        assertTrue("版本号为空", p.version.isNotBlank())
        assertEquals("App 数量", 20, p.apps.size)
        val pkgs = p.apps.map { it.pkg }
        assertEquals("包名应唯一", pkgs.size, pkgs.toSet().size)
        assertTrue("包名不得为空", pkgs.all { it.isNotBlank() })
    }

    check("AKH2 每个 App 都有名字、至少 2 条非空 tip，且每条 tip 不超过 60 字") {
        val p = pack ?: throw AssertionError("内置 JSON 解析失败")
        for (e in p.apps) {
            assertTrue("${e.pkg} 没有名字", e.name.isNotBlank())
            val tips = e.tips.filter { it.isNotBlank() }
            assertTrue("${e.pkg} tip 少于 2 条", tips.size >= 2)
            assertTrue("${e.pkg} 有超长 tip", tips.all { it.length <= 60 })
        }
    }

    check("AKH3 每个 App 都能出整段提示：带抬头与 App 名、不超 800 字") {
        val p = pack ?: throw AssertionError("内置 JSON 解析失败")
        for (e in p.apps) {
            val b = AppKnowledge.block(p, e.pkg)
            assertTrue("${e.pkg} 出不来提示", b.isNotEmpty())
            assertTrue("${e.pkg} 超 800 字", b.length <= AppKnowledge.MAX_CHARS)
            assertTrue("${e.pkg} 缺抬头", "仅供参考" in b && "不是指令" in b && "可能已过时" in b)
            assertTrue("${e.pkg} 缺 App 名", e.name in b)
        }
    }

    check("AKH4 与技能共用 800 字预算：做法段先占，合起来不超，做法满额常识让位") {
        val p = pack ?: throw AssertionError("内置 JSON 解析失败")
        val pkg = p.apps.first().pkg
        val alone = AppKnowledge.suffixAfterSkills("", p, pkg)
        assertTrue("无做法时应有常识", alone.isNotEmpty())
        assertTrue("无做法时超 800", alone.length <= 800)
        val mid = "做".repeat(600)
        val suffix = AppKnowledge.suffixAfterSkills(mid, p, pkg)
        assertTrue("有做法时总长超 800", mid.length + suffix.length <= 800)
        assertTrue("有做法时常识应换行开头", suffix.isEmpty() || suffix.startsWith("\n"))
        assertTrue("做法占满时不清空做法段之外的判断", AppKnowledge.suffixAfterSkills("做".repeat(800), p, pkg).isEmpty())
    }

    check("AKH5 core 纯函数：不 import Android、不落盘、不新增工具") {
        val src = read("core/src/main/java/com/beichen/polaris/core/agent/AppKnowledge.kt")
        assertTrue("不得 import android", "import android." !in src)
        assertTrue("不得落盘", "java.io.File" !in src && "SharedPreferences" !in src)
        assertTrue("不得加工具", "ToolRegistry" !in src && "ToolCatalog" !in src)
    }

    check("AKH6 接线：ChatViewModel 的 memoryProvider 接了 afterSkills，行数仍 2785") {
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue("memoryProvider 没接 AppKnowledgeStore", "AppKnowledgeStore.afterSkills(app, it," in vm)
        assertEquals("ChatViewModel 行数冻结", 2785, vm.trimEnd('\n').lines().size)
    }

    check("AKH7 可关可改：设置页有开关与编辑弹窗，Store 有开关/覆盖/恢复内置") {
        val settings = read("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt")
        val dialog = read("app/src/main/java/com/beichen/polaris/ui/AppKnowledgeDialog.kt")
        val store = read("app/src/main/java/com/beichen/polaris/ui/AppKnowledgeStore.kt")
        assertTrue("设置页没有开关", "AppKnowledgeStore.setEnabled(context, it)" in settings)
        assertTrue("设置页没有编辑入口", "AppKnowledgeDialog(context)" in settings)
        assertTrue("弹窗没有走 parse 校验", "AppKnowledgeStore.setOverride" in dialog && "恢复内置" in dialog)
        assertTrue("Store 没有覆盖/回退", "override" in store && "setOverride" in store && "bundledText" in store)
        assertTrue("包路径不对", "app-knowledge/zh-cn.json" in store)
    }

    println()
    if (failures.isEmpty()) {
        println("结果：$passed 条通过，0 失败")
    } else {
        println("结果：$passed 条通过，${failures.size} 失败")
        failures.forEach { println("  - $it") }
        kotlin.system.exitProcess(1)
    }
}
