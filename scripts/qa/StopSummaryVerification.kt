#!/usr/bin/env kotlin
/**
 * §11.21.7「可中断性」QA 行为验证：[StopSummary]。
 *
 * 用户点停止后，唯一告诉他「要不要去核对」的就是这一句话。它错了不崩溃、不报错：
 * 摘要说「没有改动任何东西」，用户就不去看了——代价是一次没人核对的外部副作用。
 * 所以这里钉的是四条会直接导致误判的口径，不是措辞好不好：
 *
 *  1. 拿不到工具定义时按「写」算（与 `ToolExecutor.onInterrupt` 的默认值方向相反）；
 *  2. 写失败不能说成「已生效」；
 *  3. 被中断的写操作既不算成功也不算失败，必须单独报「不确定」；
 *  4. 只读被中断时不提（提了只会制造焦虑）。
 *
 * 运行方式见 scripts/qa/run-stop-summary-verification.sh。
 */

import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.StopSummary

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

private fun has(name: String, text: String, part: String) {
    if (part !in text) throw AssertionError("[$name] 缺少 <$part>，实际：$text")
}

private fun lacks(name: String, text: String, part: String) {
    if (part in text) throw AssertionError("[$name] 不该出现 <$part>，实际：$text")
}

private fun step(name: String, readOnly: Boolean, ok: Boolean = true) =
    StopSummary.Step(name, readOnly, ok)

fun main() {
    println("=== 停止语：可中断性摘要验证 ===")

    // —— 前缀：8 处 harness 与 UI 都按这句识别「本轮是被停的」 ——
    check("前缀固定") {
        eq("prefix", "⏹ 已根据请求停止。", StopSummary.PREFIX)
        val line = StopSummary.line(emptyList())
        if (!line.startsWith(StopSummary.PREFIX)) throw AssertionError("前缀被改了：$line")
    }

    // —— 没动手 ——
    check("一步没跑 → 说啥也没改") {
        has("empty", StopSummary.line(emptyList()), "什么都没改")
    }

    check("只读过 → 说没有改动") {
        val line = StopSummary.line(listOf(step("ui_tree", true), step("ui_screenshot", true)))
        has("read", line, "2 步查看")
        has("read", line, "没有改动")
    }

    // —— 有写：成功与失败必须分开说 ——
    check("写成功 → 已生效 + 名字 + 撤回指引") {
        val line = StopSummary.line(listOf(step("ui_tap", false), step("ui_tree", true)))
        has("ok", line, "1 步改动已生效")
        has("ok", line, "ui_tap")
        has("ok", line, "要撤回的话")
    }

    check("写失败 → 绝不说已生效") {
        val line = StopSummary.line(listOf(step("write_file", false, ok = false)))
        lacks("fail", line, "已生效")
        has("fail", line, "没成功")
        has("fail", line, "write_file")
        lacks("fail", line, "要撤回的话")
    }

    check("成功与失败同时存在 → 分两句") {
        val line = StopSummary.line(
            listOf(step("ui_tap", false), step("write_file", false, ok = false), step("ui_tree", true))
        )
        has("mix", line, "1 步改动已生效（ui_tap）")
        has("mix", line, "1 步写操作没成功（write_file）")
        has("mix", line, "1 步查看")
    }

    // —— 被中断的写：唯一需要用户立刻动手核对的东西 ——
    check("被中断的写 → 单独报不确定，且不自相矛盾") {
        val line = StopSummary.line(listOf(step("ui_tree", true)), listOf("ui_tap"))
        has("halted", line, "不确定")
        has("halted", line, "ui_tap")
        lacks("halted", line, "没有改动任何东西")
    }

    check("只有被中断的写 → 不许说啥也没改") {
        val line = StopSummary.line(emptyList(), listOf("pay_confirm"))
        lacks("halted-only", line, "什么都没改")
        lacks("halted-only", line, "没有改动")
        has("halted-only", line, "不确定")
    }

    check("只读被中断 → 不提示不确定") {
        val line = StopSummary.line(listOf(step("ui_tap", false)))
        lacks("halted-read", line, "不确定")
        lacks("halted-read", line, "⚠️")
    }

    // —— 未知工具：方向必须保守 ——
    check("拿不到工具定义 → 按写处理") {
        val s = StopSummary.stepOf("some_mcp_tool", readOnly = null, ok = true)
        eq("unknown-readonly", false, s.readOnly)
        val line = StopSummary.line(listOf(s))
        has("unknown", line, "已生效")
        lacks("unknown", line, "没有改动")
    }

    check("显式声明不被覆盖") {
        eq("ro-true", true, StopSummary.stepOf("ui_tree", readOnly = true, ok = true).readOnly)
        eq("ro-false", false, StopSummary.stepOf("ui_tap", readOnly = false, ok = true).readOnly)
    }

    // —— 不刷屏 ——
    check("名字超过三个 → 给计数，不铺开") {
        val line = StopSummary.line(
            listOf(step("a_tool", false), step("b_tool", false), step("c_tool", false), step("d_tool", false))
        )
        has("many", line, "等 4 个动作")
        lacks("many", line, "d_tool")
        has("many", line, "4 步")
    }

    check("同名动作只列一次，但计数照实") {
        val line = StopSummary.line(listOf(step("ui_tap", false), step("ui_tap", false)))
        has("dup", line, "2 步改动已生效（ui_tap）")
        val n = Regex("ui_tap").findAll(line).count()
        eq("dup-count", 1, n)
    }

    check("坏输入不崩，且始终以固定前缀开头") {
        val cases = listOf(
            StopSummary.line(emptyList()),
            StopSummary.line(emptyList(), listOf("x")),
            StopSummary.line(listOf(step("y", true))),
            StopSummary.line(listOf(step("z", false, ok = false))),
        )
        cases.forEach {
            if (!it.startsWith(StopSummary.PREFIX)) throw AssertionError("前缀缺失：$it")
        }
    }

    // —— 入口：从消息里取「本回合」 ——
    check("ofTurn 只算本回合，不把历史里的写操作算进来") {
        val msgs = listOf(
            SystemMessage("s"),
            ToolMessage("old", "pay_confirm", content = "ok"),
            UserMessage("这一轮"),
            ToolMessage("new", "ui_tree", content = "ok"),
        )
        val line = StopSummary.ofTurn(msgs, historyCount = 2) { n -> n == "ui_tree" }
        has("ofTurn", line, "1 步查看")
        lacks("ofTurn", line, "已生效")
    }

    check("ofTurn 拿不到定义时仍按写处理") {
        val msgs = listOf(UserMessage("x"), ToolMessage("1", "ui_tap", content = "ok"))
        has("ofTurn-unknown", StopSummary.ofTurn(msgs, 0) { null }, "已生效")
    }

    println()
    if (failures.isEmpty()) {
        println("=== 汇总：PASS=$passed FAIL=0 ===")
    } else {
        println("=== 汇总：PASS=$passed FAIL=${failures.size} ===")
        failures.forEach { println("  ✗ $it") }
        kotlin.system.exitProcess(1)
    }
}
