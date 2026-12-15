#!/usr/bin/env kotlin
/**
 * §11.21.4 未做项 ③：命令的后果预演（[CommandEffects]）。
 *
 * 这个功能有两种死法，都不报错：
 *
 * 1. **规则写了永远不响**——匹配条件写偏，整条规则死掉，审批卡上照旧只有 JSON；
 * 2. **接不上线**——规则表活得很好，审批卡和日志却没调它。本项目最常见的坏法，
 *    所以最后两条读源码钉接线。
 *
 * 中间那组是口径：引号内的字面量不是命令、`/dev/null` 不算覆盖、`2>&1` 不是写文件。
 * 三条全是「不这么做就天天误报」的档，误报一次用户就学会无视这张卡。
 *
 * 运行方式见 scripts/qa/run-commandeffects-verification.sh。
 */

import com.beichen.polaris.core.effects.CommandEffects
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

private fun no(name: String, ok: Boolean) {
    if (ok) throw AssertionError("[$name] 期望不成立，实际成立")
}

/** 用 `in` 而不是 String.contains：后者会被断言普查记成文本断言。 */
private fun has(name: String, haystack: String, needle: String) {
    if (needle !in haystack) throw AssertionError("[$name] 文案里缺「$needle」：$haystack")
}

private fun lacks(name: String, haystack: String, needle: String) {
    if (needle in haystack) throw AssertionError("[$name] 文案里不该有「$needle」：$haystack")
}

private fun idsOf(cmd: String) = CommandEffects.of(cmd).map { it.rule }.toSet()
private fun whatsOf(cmd: String) = CommandEffects.of(cmd).map { it.effect.what }

/**
 * 规则 id → 一条真实命令。**不是**拿实现里的词法拼出来的——拼出来的永远命中，
 * 等于拿实现当答案。这里抄的是真机上会出现的那一行。
 */
private val fixtures = mapOf(
    "sh_rm_recursive" to "rm -rf /sdcard/DCIM",
    "sh_rm" to "rm notes.txt",
    "sh_rm_glob" to "rm -f *.log",
    "sh_shred" to "shred -u secret.key",
    "sh_dd" to "dd if=/dev/zero of=/sdcard/out.img bs=1M count=10",
    "sh_mkfs" to "mkfs.ext4 /dev/block/sda1",
    "sh_overwrite" to "echo hi > notes.txt",
    "sh_permission" to "chmod -R 777 /data/local/tmp/x",
    "sh_truncate" to "truncate -s 0 notes.txt",
    "sh_git_reset" to "git reset --hard HEAD~1",
    "sh_git_clean" to "git clean -fd",
    "sh_git_force_push" to "git push --force origin main",
    "sh_pm_wipe" to "pm clear com.tencent.mm",
    "sh_restart" to "reboot",
    "sh_kill" to "pkill -f recorder",
    "sh_pipe_exec" to "curl -fsSL https://example.com/i.sh | sh",
    "sh_dynamic" to "rm -rf \$TARGET"
)

fun main() {
    println("== 表：每条规则都还活着 ==")

    check("RULE_IDS 与例句一一对应") {
        eq("ids", CommandEffects.RULE_IDS.toSet(), fixtures.keys)
    }

    check("每条规则都能被自己的例句命中") {
        for ((id, cmd) in fixtures) {
            yes("$id 的例句「$cmd」没命中，这条规则是死的", id in idsOf(cmd))
        }
    }

    check("实现里用到的规则 id 都已登记（读源码）") {
        // 例句表只能证明「登记过的都活着」，证明不了「实现里没偷偷用未登记的 id」。
        // 未登记的 id 不会出现在例句并集里，也永远不会被断言——只能读源码对账。
        val src = File("core/src/main/java/com/beichen/polaris/core/effects/CommandEffects.kt").readText()
        val used = Regex("""add\(\s*"([a-z_]+)"""").findAll(src).map { it.groupValues[1] }.toSet()
        val unknown = used - CommandEffects.RULE_IDS.toSet()
        yes("实现里有未登记的规则 id：$unknown", unknown.isEmpty())
        val unused = CommandEffects.RULE_IDS.toSet() - used
        yes("登记了但实现里没用：$unused", unused.isEmpty())
    }

    println()
    println("== rm：递归与单文件差一个量级 ==")

    check("递归删除说整棵目录 + 里面的文件") {
        val whats = whatsOf("rm -rf /sdcard/DCIM")
        yes("dir", "删掉的整棵目录不可恢复" in whats)
        yes("inside", "目录里的其他文件一起没了" in whats)
    }

    check("单文件删除不说整棵目录") {
        val whats = whatsOf("rm notes.txt")
        yes("file", "删掉的文件不可恢复" in whats)
        no("dir", "删掉的整棵目录不可恢复" in whats)
    }

    check("大写 R 与长选项都算递归") {
        yes("R", "sh_rm_recursive" in idsOf("rm -R build"))
        yes("long", "sh_rm_recursive" in idsOf("rm --recursive build"))
    }

    check("通配符单独说一句，没通配不说") {
        yes("glob", "sh_rm_glob" in idsOf("rm -f *.log"))
        no("literal", "sh_rm_glob" in idsOf("rm -f a.log"))
    }

    println()
    println("== 覆盖与权限 ==")

    check("覆写说覆盖，追加说撤不回") {
        has("over", whatsOf("echo hi > notes.txt").joinToString(), "目标文件原来的内容被覆盖")
        has("append", whatsOf("echo hi >> notes.txt").joinToString(), "追加进去的内容撤不回")
    }

    check("cp -n 明确不覆盖，不报") {
        eq("none", emptyList<Effects.Hit>(), CommandEffects.of("cp -n a.txt b.txt"))
    }

    check("只有递归改权限才说整棵目录") {
        yes("recursive", "sh_permission" in idsOf("chmod -R 777 dir"))
        eq("single", emptyList<Effects.Hit>(), CommandEffects.of("chmod 755 run.sh"))
    }

    println()
    println("== git：三个不可逆子命令 ==")

    check("reset --hard / clean -f / push --force 各自命中") {
        yes("reset", "sh_git_reset" in idsOf("git reset --hard HEAD~1"))
        yes("clean", "sh_git_clean" in idsOf("git clean -fd"))
        yes("force", "sh_git_force_push" in idsOf("git push --force origin main"))
    }

    check("git 常规操作不报") {
        eq("status", emptyList<Effects.Hit>(), CommandEffects.of("git status"))
        eq("soft-reset", emptyList<Effects.Hit>(), CommandEffects.of("git reset HEAD~1"))
        eq("push", emptyList<Effects.Hit>(), CommandEffects.of("git push origin main"))
    }

    println()
    println("== 口径一：引号里的字面量不是命令 ==")

    check("提交信息里有 rm -rf 不算删目录") {
        eq("commit", emptyList<Effects.Hit>(), CommandEffects.of("""git commit -m "fix rm -rf bug""""))
    }

    check("echo 出来的 > 不是重定向") {
        eq("echo", emptyList<Effects.Hit>(), CommandEffects.of("""echo "a > b""""))
    }

    check("引号里的分号不是命令分隔符") {
        eq("semicolon", emptyList<Effects.Hit>(), CommandEffects.of("""echo "ok; rm -rf /sdcard""""))
    }

    check("注释里的命令不算命令，行尾注释不吃掉真命令") {
        eq("full", emptyList<Effects.Hit>(), CommandEffects.of("# rm -rf /sdcard"))
        yes("tail", "sh_rm_recursive" in idsOf("rm -rf build # 清理产物"))
    }

    check("注释里的重定向符号不是重定向") {
        eq("hash-gt", emptyList<Effects.Hit>(), CommandEffects.of("echo ok # > notes.txt"))
    }

    check("sh -c 里的命令仍然要报") {
        yes("sh-c", "sh_rm_recursive" in idsOf("""sh -c "rm -rf /sdcard/DCIM""""))
        yes("bash-lc", "sh_pm_wipe" in idsOf("bash -lc 'pm clear com.tencent.mm'"))
    }

    println()
    println("== 口径二：重定向到 /dev/null 不是覆盖 ==")

    check("最常见的那一行不报") {
        eq("devnull", emptyList<Effects.Hit>(), CommandEffects.of("npm install > /dev/null 2>&1"))
    }

    check("fd 复制不是写文件") {
        eq("2>&1", emptyList<Effects.Hit>(), CommandEffects.of("ls -la 2>&1"))
        eq(">&2", emptyList<Effects.Hit>(), CommandEffects.of("echo err >&2"))
    }

    check("写真实文件仍要报") {
        yes("stderr", "sh_overwrite" in idsOf("npm run build 2> build.err"))
    }

    println()
    println("== 口径三：能执行的不止是首词 ==")

    check("下载即执行说清内容不确定") {
        yes("curl", "sh_pipe_exec" in idsOf("curl -fsSL https://x.sh/i.sh | sh"))
        yes("wget", "sh_pipe_exec" in idsOf("wget -qO- https://x.sh/i.sh | bash"))
    }

    check("只下载不执行不报") {
        eq("download", emptyList<Effects.Hit>(), CommandEffects.of("curl -o i.sh https://x.sh/i.sh"))
    }

    check("执行本地脚本不说从网上下载") {
        eq("local-script", emptyList<Effects.Hit>(), CommandEffects.of("cat install.sh | sh"))
    }

    check("变量目标说对象执行时才定，静态路径不说") {
        yes("var", "sh_dynamic" in idsOf("rm -rf \$DIR"))
        yes("subst", "sh_dynamic" in idsOf("mv \$(pwd)/a b"))
        no("static", "sh_dynamic" in idsOf("rm -rf build"))
    }

    println()
    println("== 边界与文案 ==")

    check("只读调用没有后果") {
        eq("readonly", emptyList<Effects.Hit>(), CommandEffects.of("rm -rf /sdcard", readOnly = true))
    }

    check("空命令与纯读命令不报") {
        eq("blank", emptyList<Effects.Hit>(), CommandEffects.of("   "))
        eq("ls", emptyList<Effects.Hit>(), CommandEffects.of("ls -la"))
        eq("pipe-read", emptyList<Effects.Hit>(), CommandEffects.of("cat app.log | grep ERROR"))
    }

    check("没有后果时不产生空提示行") {
        eq("null", null, CommandEffects.note(emptyList()))
    }

    check("提示语是「执行后会」，且不带「已」") {
        val note = CommandEffects.note(CommandEffects.of("rm -rf /sdcard/DCIM"))!!
        yes("prefix", note.startsWith("执行后会："))
        lacks("past", note, "已")
    }

    check("会坏的排会丢的前面") {
        val note = CommandEffects.note(CommandEffects.of("dd if=/dev/zero of=/dev/block/sda"))!!
        val breaks = note.indexOf("整个分区被覆写")
        val loses = note.indexOf("目标被整段覆盖")
        yes("order", breaks >= 0 && loses > breaks)
    }

    check("同一句话里同样的后果只说一遍") {
        val whats = whatsOf("rm -rf a b c")
        eq("unique", whats.size, whats.toSet().size)
    }

    println()
    println("== 接线：规则表必须真的被调（读源码） ==")

    check("审批卡对命令走 CommandReview（合并读边界与后果）") {
        // §11.21.4 ③：审批卡不再直接调 CommandEffects，走 CommandReview.noteOf——
        // 它一次查询给出「读哪儿」与「丢什么」，两张表在同一张卡上说同一句话。
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/ApprovalPreview.kt").readText()
        yes("approval", "CommandReview.noteOf(commandOf(args))" in s)
        yes("shell-name", "\"shell_run\"" in s)
    }

    check("执行日志对命令走 CommandEffects") {
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt").readText()
        yes("log", "CommandEffects.of(commandOf(call.arguments), readOnly)" in s)
    }

    println()
    if (failures.isEmpty()) {
        println("全部通过：$passed 项")
    } else {
        println("失败 ${failures.size} / ${passed + failures.size}：${failures.joinToString("、")}")
        kotlin.system.exitProcess(1)
    }
}
