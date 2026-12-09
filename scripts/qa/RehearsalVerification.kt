#!/usr/bin/env kotlin
/**
 * §11.21.1「两段式执行」QA 行为验证：[Rehearsal]。
 *
 * 这一段补的是「计划有没有真看过界面」：以前模型可以在没打开过任何页面的情况下
 * 写「第 5 步点确认退款」，用户看到的是一句没有依据的话。
 *
 * 它错了不会崩，只会发生两种沉默的坏事：
 *  - 闸门太松：没演练的计划照样弹给用户，用户以为它看过了；
 *  - 闸门太紧/乱报：「确认」这种每页都有的词也标成出界，用户学会闭眼点批准。
 *
 * 所以这里钉四类口径：
 *  1. 出界判定（资金/外发/删除/授权/提交）与「确认」豁免；
 *  2. 不可撤与「一步只报最高档」；
 *  3. 演练闸门（有锚点没验必须挡、屏幕证据优先）；
 *  4. 批准后的简报（不重规划、未定位先重找、出界到点确认）。
 *
 * 运行方式见 scripts/qa/run-rehearsal-verification.sh。
 */

import com.beichen.polaris.core.agent.Rehearsal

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

private fun ok(vararg idx: Int) = Rehearsal.Verified(ok = idx.toSet())
private fun missing(vararg idx: Int) = Rehearsal.Verified(missing = idx.toSet())

fun main() {
    println("=== 两段式：演练账本验证 ===")

    // —— 解析 ——
    check("去序号并按顺序编号") {
        val s = Rehearsal.parse("1. 打开「订单」\n2) 点「确认退款」\n- 完成")
        eq("index", listOf(1, 2, 3), s.map { it.index })
        eq("text", "点「确认退款」", s[1].text)
    }

    check("抽锚点：中文引号与直引号都认") {
        eq("a", "申请退款", Rehearsal.anchorOf("点「申请退款」"))
        eq("b", "发送", Rehearsal.anchorOf("""点"发送""""))
        eq("c", null, Rehearsal.anchorOf("想一想"))
    }

    check("重复步骤不去重（编号不能错位）") {
        eq("size", 2, Rehearsal.parse("点「确认」\n点「确认」").size)
    }

    // —— 出界 ——
    check("资金/外发/删除/授权/提交都算出界") {
        listOf("点「立即支付」", "点「发送」", "点「删除」", "点「授权」", "点「提交」").forEach {
            val r = Rehearsal.of(Rehearsal.parse(it), ok(1))
            eq(it, Rehearsal.Kind.OUT_OF_BOUNDS, r.risks.single().kind)
        }
    }

    check("「确认」单独不算出界（否则每页都弹）") {
        val r = Rehearsal.of(Rehearsal.parse("点「确认」"), ok(1))
        if (r.risks.isNotEmpty()) throw AssertionError("误报：${r.risks}")
    }

    check("申请退款是边界内，确认退款才出界") {
        val a = Rehearsal.of(Rehearsal.parse("点「申请退款」"), ok(1))
        eq("in", true, a.risks.isEmpty())
        val b = Rehearsal.of(Rehearsal.parse("点「确认退款」"), ok(1))
        eq("out", Rehearsal.Kind.OUT_OF_BOUNDS, b.risks.single().kind)
    }

    check("卸载算不可撤") {
        val r = Rehearsal.of(Rehearsal.parse("卸载「某某应用」"), ok(1))
        eq("irreversible", Rehearsal.Kind.IRREVERSIBLE, r.risks.single().kind)
    }

    check("一步只报最高档（注销不报两条）") {
        val r = Rehearsal.of(Rehearsal.parse("点「注销账号」"), ok(1))
        eq("count", 1, r.risks.size)
        eq("kind", Rehearsal.Kind.OUT_OF_BOUNDS, r.risks.single().kind)
    }

    // —— 闸门 ——
    check("有锚点没验证就挡住") {
        val r = Rehearsal.of(Rehearsal.parse("点「申请退款」"))
        eq("blocked", true, r.blocked)
        eq("pending", 1, r.needsRehearsal.size)
    }

    check("没有锚点的步骤不挡（读文件不该被卡）") {
        eq("blocked", false, Rehearsal.of(Rehearsal.parse("读一下 config.json")).blocked)
    }

    check("验证通过就放行") {
        val r = Rehearsal.of(Rehearsal.parse("点「申请退款」"), ok(1))
        eq("blocked", false, r.blocked)
        eq("no-unlocated", 0, r.risks.count { it.kind == Rehearsal.Kind.UNLOCATED })
    }

    check("说没找到要单独报未定位") {
        val r = Rehearsal.of(Rehearsal.parse("点「申请退款」"), missing(1))
        eq("kind", Rehearsal.Kind.UNLOCATED, r.risks.single().kind)
        has("card", r.cardLines().single(), "没找到")
    }

    check("屏幕里有就自动算验过（不靠自报）") {
        val r = Rehearsal.of(
            Rehearsal.parse("点「申请退款」"),
            Rehearsal.Verified(),
            screenText = """[{"text":"申请退款"}]"""
        )
        eq("blocked", false, r.blocked)
    }

    check("屏幕证据优先于模型说没找到") {
        val r = Rehearsal.of(
            Rehearsal.parse("点「申请退款」"),
            missing(1),
            screenText = """[{"text":"申请退款"}]"""
        )
        eq("unlocated", 0, r.risks.count { it.kind == Rehearsal.Kind.UNLOCATED })
    }

    check("只验了一步，第二步仍然挡") {
        val r = Rehearsal.of(Rehearsal.parse("点「申请退款」\n点「确认退款」"), ok(1))
        eq("blocked", true, r.blocked)
        eq("second", 2, r.needsRehearsal.single().index)
    }

    check("回填格式宽松，但看不懂的不算验过") {
        val v = Rehearsal.parseVerified("1=ok;2:missing，3=skip")
        eq("ok", setOf(1), v.ok)
        eq("missing", setOf(2), v.missing)
        eq("skip", setOf(3), v.skipped)
        eq("bad", Rehearsal.Verified(), Rehearsal.parseVerified("1=也许吧"))
    }

    // —— 卡片与简报 ——
    check("卡片行数等于步骤数，风险在行尾") {
        val r = Rehearsal.of(Rehearsal.parse("打开「订单」\n点「确认退款」"), ok(1, 2))
        val lines = r.cardLines()
        eq("size", 2, lines.size)
        lacks("first", lines[0], "⚠️")
        has("second", lines[1], "出界")
    }

    check("没有风险不出总结行") {
        val r = Rehearsal.of(Rehearsal.parse("打开「订单」"), ok(1))
        eq("headline", null, r.headline())
    }

    check("总结行按档计数") {
        val r = Rehearsal.of(
            Rehearsal.parse("点「确认退款」\n卸载「某应用」\n点「某某」"),
            missing(3)
        )
        val h = r.headline() ?: throw AssertionError("没有总结行")
        has("out", h, "1 步会出界")
        has("irre", h, "1 步不可撤")
        has("miss", h, "1 步没找到目标")
    }

    check("简报要求不重新规划") {
        val brief = Rehearsal.of(Rehearsal.parse("点「申请退款」"), ok(1)).brief()
        has("no-replan", brief, "不要重新规划")
    }

    check("简报把未定位与出界分开说") {
        val brief = Rehearsal.of(
            Rehearsal.parse("点「确认退款」\n点「某某」"),
            missing(2)
        ).brief()
        has("relocate", brief, "先 ui_tree 重新找")
        has("confirm", brief, "必须停下来等用户确认")
    }

    check("退回话里必须带锚点与 verified") {
        val req = Rehearsal.rehearsalRequest(Rehearsal.of(Rehearsal.parse("点「申请退款」")))
        has("anchor", req, "申请退款")
        has("verified", req, "verified")
    }

    println()
    if (failures.isEmpty()) {
        println("全部通过：$passed 项")
    } else {
        println("失败 ${failures.size} / ${passed + failures.size}：${failures.joinToString("、")}")
        kotlin.system.exitProcess(1)
    }
}
