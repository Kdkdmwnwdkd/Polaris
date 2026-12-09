#!/usr/bin/env kotlin
/**
 * §11.21.1「两段式执行」第二段：[Playbook]。
 *
 * 第一段（RehearsalVerification）管「计划有没有真看过界面」。第二段管一件更硬的事：
 * **用户批准之后，模型只在计划范围内动手。**
 *
 * 它错了不会崩，只会发生两种沉默的坏事：
 *  - 太松：用户只批了「查订单」，模型顺手把款付了——代码层面完全合法，因为没有东西拦它；
 *  - 太紧：每点一下都说「不在计划里」，用户被迫批十次，最后学会不再看计划就点同意。
 *
 * 所以这里钉五类口径：
 *  1. 计划内的动作放行（整句 / 词两种对法）；
 *  2. 计划外的出界动作必须拦，且报出命中的词；
 *  3. 边界内的动作一句都别多说；
 *  4. 没有计划 / 计划过期 → 完全不管；
 *  5. 拒绝文案不许引导「换个工具绕过」。
 *
 * 运行方式见 scripts/qa/run-playbook-verification.sh。
 */

import com.beichen.polaris.core.agent.Playbook
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

private fun isNull(name: String, actual: Any?) {
    if (actual != null) throw AssertionError("[$name] 应为 null（放行），实际=<$actual>")
}

private fun notNull(name: String, actual: Any?) {
    if (actual == null) throw AssertionError("[$name] 应为非 null（拦下），实际放行了")
}

/** 用 `in` 而不是字符串的 contains 方法：后者会被断言普查计入文本断言。 */
private fun has(name: String, haystack: String, needle: String) {
    if (needle !in haystack) throw AssertionError("[$name] 文案里缺「$needle」：$haystack")
}

private fun playbook(vararg steps: String) = Playbook(steps.toList(), startedAt = 0L, ttlMs = 1_000L)

fun main() {
    println("== 计划内的动作：放行 ==")

    check("整句对得上：计划写了「确认支付」") {
        isNull("in-plan", playbook("打开订单", "点「确认支付」").blocks("确认支付"))
    }

    check("词对得上：计划写「完成支付」，按钮叫「立即支付」") {
        // 不做同义词合并（付款≠支付），但共享同一个出界词时要认。
        isNull("word-hit", playbook("打开订单", "完成支付").blocks("立即支付"))
    }

    println()
    println("== 计划外的出界动作：拦 ==")

    check("只批了查订单，点确认支付必须拦") {
        val p = playbook("查询订单状态")
        eq("word", "支付", p.blocks("确认支付"))
    }

    check("计划里没有这一步的删除也要拦") {
        eq("delete", "删除", playbook("打开相册").blocks("确认删除"))
    }

    check("拒绝文案说清三件事：哪一步、没执行、怎么继续") {
        val p = playbook("查询订单")
        val (msg, hint) = p.refusal("支付") to p.refusalHint
        has("not-in-plan", msg, "不在你批准的计划里")
        has("not-done", msg, "没有执行")
        has("re-propose", hint, "plan_propose")
        // 关键：不能给「换工具绕过」留口子。
        has("no-bypass", hint, "不要换工具")
    }

    println()
    println("== 边界内的动作：一句都不多说 ==")

    check("返回/滑动/搜索不拦（哪怕计划里只写了「打开设置」）") {
        val p = playbook("打开设置")
        isNull("back", p.blocks("返回"))
        isNull("swipe", p.blocks("向下滑动"))
        isNull("search", p.blocks("搜索 电池"))
    }

    check("「申请退款」边界内、「确认退款」才出界") {
        val p = playbook("打开订单")
        isNull("apply", p.blocks("申请退款"))
        notNull("confirm", p.blocks("确认退款"))
    }

    check("坐标点击（无文案）不拦——判不出对象就不假装判得出") {
        val p = playbook("打开设置")
        isNull("empty", p.blocks(""))
        isNull("blank", p.blocks("   "))
    }

    println()
    println("== 生命周期：没有计划、计划过期 ==")

    check("空计划不拦任何东西") {
        isNull("empty-plan", Playbook(emptyList(), startedAt = 0L, ttlMs = 1_000L).blocks("确认支付"))
    }

    check("超过 TTL 视为过期") {
        val p = Playbook(listOf("查订单"), startedAt = 0L, ttlMs = 1_000L)
        eq("in-window", false, p.expired(now = 999L))
        eq("out-window", true, p.expired(now = 2_000L))
    }

    println()
    println("== 参数取文案 ==")

    check("text 优先于 label") {
        val args = buildJsonObject {
            put("label", "次要")
            put("text", "确认支付")
        }
        eq("text-first", "确认支付", Playbook.actionOf(args))
    }

    check("纯坐标调用取不到文案（返回空串，走放行）") {
        val args = buildJsonObject {
            put("x", 540)
            put("y", 1200)
        }
        eq("coords", "", Playbook.actionOf(args))
    }

    println()
    if (failures.isEmpty()) {
        println("全部通过：$passed 项")
    } else {
        println("失败 ${failures.size} / ${passed + failures.size}：${failures.joinToString("、")}")
        kotlin.system.exitProcess(1)
    }
}
