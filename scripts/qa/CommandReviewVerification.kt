#!/usr/bin/env kotlin
/**
 * §11.21.4 未做项 ③：命令的「读哪儿」与「丢什么」合并成一次查询（[CommandReview]）。
 *
 * 原来两张表各说各的：读受保护目录时审批卡不解释为什么问；混合命令只说删目录，
 * 不提它同时读了相册；写目标还会被当成读路径。这里守三件事：
 *
 * 1. 合并后的文案对：后果在前、读边界在后；只有读边界时不说「执行后会」；
 *    普通写命令与 CommandEffects.note 逐字相同（已有卡片零变化）。
 * 2. 判别也同源：只读敏感目录必须弹窗，写重定向不算读。
 * 3. 接线：判定（ShellTool）、授权键（ApprovalScope）、审批卡（ApprovalPreview）
 *    都真的用了这一份查询结果——只写不接就是白写，本项目最常见的坏法。
 *
 * 运行方式见 scripts/qa/run-commandreview-verification.sh。
 */

import com.beichen.polaris.core.effects.CommandEffects
import com.beichen.polaris.core.effects.CommandReview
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

fun main() {
    println("== 合并文案：读哪儿 + 丢什么 ==")

    check("CR-01 只读命令读相册：要问，且说清读哪个目录") {
        val r = CommandReview.of("cat /sdcard/DCIM/a.jpg")
        yes("只读敏感目录也要问", r.needsDialog)
        eq("同意粒度", "/sdcard/DCIM", r.readRoot)
        yes("只读命令没有后果", r.effects.isEmpty())
        val note = CommandReview.note(r)!!
        has("目录", note, "/sdcard/DCIM")
        has("为什么问", note, "不在应用的工作区里")
        lacks("只说说读，不许说会改东西", note, "执行后会")
    }

    check("CR-02 混合命令：后果在前、读边界在后") {
        val r = CommandReview.of("cat /sdcard/DCIM/a.jpg && rm -rf /sdcard/DCIM")
        eq("读边界", "/sdcard/DCIM", r.readRoot)
        yes("后果命中", r.effects.isNotEmpty())
        val note = CommandReview.note(r)!!
        val effectAt = note.indexOf("执行后会：")
        val readAt = note.indexOf("会读取 /sdcard/DCIM")
        yes("后果句要在", effectAt >= 0)
        yes("读边界句要在", readAt >= 0)
        yes("后果在读边界前", effectAt < readAt)
        has("删除后果", note, "删掉的整棵目录不可恢复")
    }

    check("CR-03 普通写命令与旧文案逐字相同") {
        val r = CommandReview.of("rm -rf build")
        eq("没读边界", null, r.readRoot)
        eq(
            "不加工",
            CommandEffects.note(CommandEffects.of("rm -rf build")),
            CommandReview.note(r)
        )
    }

    check("CR-04 普通只读命令不问也不产生提示行") {
        val r = CommandReview.of("ls -la")
        no("ls 不该问", r.needsDialog)
        eq("无读边界", null, r.readRoot)
        eq("无提示", null, CommandReview.note(r))
    }

    check("CR-05 只读调用无后果，但读边界仍要说") {
        val r = CommandReview.of("cat /sdcard/DCIM/a.jpg", readOnly = true)
        yes("无后果", r.effects.isEmpty())
        eq("读边界独立于副作用标记", "/sdcard/DCIM", r.readRoot)
        val note = CommandReview.note(r)!!
        has("仍说目录", note, "/sdcard/DCIM")
        lacks("不说执行后会", note, "执行后会")
    }

    check("CR-06 cd 之后的相对路径按新目录算") {
        val r = CommandReview.of("cd /sdcard/DCIM && cat a.jpg")
        eq("目录", "/sdcard/DCIM", r.readRoot)
        yes("要问", r.needsDialog)
        has("文案带目录", CommandReview.note(r)!!, "/sdcard/DCIM")
    }

    check("CR-07 写重定向目标不算读") {
        val r = CommandReview.of("echo hi > /sdcard/notes.txt")
        eq("重定向不是读", null, r.readRoot)
        val note = CommandReview.note(r)!!
        has("覆盖要报", note, "执行后会：")
        lacks("不许混进读取句", note, "会读取")
        // 先读后被重定向的仍要认出来（`cat /sdcard/a > /tmp/x` 确实读了相册）
        eq("读在前仍是读", "/sdcard/DCIM", CommandReview.of("cat /sdcard/DCIM/a.jpg > /tmp/x").readRoot)
    }

    check("CR-08 空命令仍要问，但不产生空提示") {
        val r = CommandReview.of("")
        yes("不静默放行", r.needsDialog)
        eq("无提示", null, CommandReview.note(r))
    }

    check("CR-09 系统信息类只读不触发读边界") {
        val r = CommandReview.of("getprop ro.product.model")
        no("不问", r.needsDialog)
        eq("无读边界", null, r.readRoot)
        eq("无提示", null, CommandReview.note(r))
    }

    check("CR-10 后台命令同样走合并文案") {
        val r = CommandReview.of("cat /sdcard/DCIM/a.jpg && rm -rf /sdcard/DCIM")
        val note = CommandReview.note(r)!!
        has("后台也拼读边界", note, "会读取 /sdcard/DCIM")
    }

    println()
    println("== 接线：判定 / 授权键 / 审批卡都拿同一份查询（读源码） ==")

    check("CR-11 审批卡对命令走 CommandReview.noteOf") {
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/ApprovalPreview.kt").readText()
        has("approval", s, "CommandReview.noteOf(commandOf(args))")
        has("shell-name", s, "\"shell_run\"")
    }

    check("CR-12 ShellTool.needsApprovalFor 走 CommandReview.needsDialog") {
        val s = File("app/src/main/java/com/beichen/polaris/tools/ShellTool.kt").readText()
        has("tool", s, "return CommandReview.of(command).needsDialog")
    }

    check("CR-13 ApprovalScope 的读授权键走同一份 readRoot") {
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/ApprovalScope.kt").readText()
        has("scope", s, "val readScope = CommandReview.of(command).readRoot")
    }

    println()
    if (failures.isEmpty()) {
        println("全部通过：$passed 项")
    } else {
        println("失败 ${failures.size} / ${passed + failures.size}：${failures.joinToString("、")}")
        kotlin.system.exitProcess(1)
    }
}
