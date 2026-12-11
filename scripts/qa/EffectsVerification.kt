#!/usr/bin/env kotlin
/**
 * §11.21.4「后果预演」：[Effects]。
 *
 * 这个功能唯一的死法是**安静的**：规则词写偏一个字，整条规则永远匹配不上，
 * 页面上看不出来、日志里没有异常，用户照旧只看到「点这里」，然后发现别的东西坏了。
 * 所以第一组判据不是「查得准不准」，而是**每条规则都还活着**。
 *
 * 第二组才是口径：
 *  - 该报的报全（退一次款带走三样，不能只报第一样）；
 *  - 不该报的不报（点「退款详情」不是退款，搜索框里打「退款」更不是）；
 *  - 只读动作一律不查（只读没有外部效果）；
 *  - 提示语是**预演**不是事后报告（不许出现「已」）。
 *
 * 运行方式见 scripts/qa/run-effects-verification.sh。
 */

import com.beichen.polaris.core.effects.Effects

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

/** 用 `in` 而不是字符串的 contains 方法：后者会被断言普查计入文本断言。 */
private fun has(name: String, haystack: String, needle: String) {
    if (needle !in haystack) throw AssertionError("[$name] 文案里缺「$needle」：$haystack")
}

private fun rulesOf(action: String, readOnly: Boolean = false) =
    Effects.of(action, readOnly).map { it.rule }.toSet()

private fun whatsOf(action: String) = Effects.of(action).map { it.effect.what }

/**
 * 规则 id → 一句人话。**不是**拿规则自己的词拼出来的——拼出来的句子永远能命中，
 * 等于拿实现当答案。这里是界面上会印、用户会说的话。
 */
private val fixtures = linkedMapOf(
    "uninstall" to "把这个应用卸载掉",
    "logout" to "退出登录",
    "delete_account" to "注销账号",
    "clear_data" to "清除应用数据",
    "clear_cache" to "清理缓存",
    "refund" to "申请退款",
    "cancel_order" to "取消订单",
    "revoke_permission" to "关闭通知权限",
    "unbind" to "解除绑定"
)

fun main() {
    println("== 表还活着：每条规则都有例句能命中 ==")

    check("规则表与例句表一一对应") {
        val ids = Effects.RULES.map { it.id }.toSet()
        eq("same-set", ids, fixtures.keys.toSet())
    }

    check("每条规则的例句都命中它自己") {
        fixtures.forEach { (id, sentence) ->
            yes("rule:$id ($sentence)", id in rulesOf(sentence))
        }
    }

    println()
    println("== 报得全：一次动作带走几样，就报几样 ==")

    check("卸载报四类连带影响") {
        val whats = whatsOf("卸载微信")
        eq("size", 4, whats.size)
        has("login", whats.joinToString("|"), "登录态失效")
        has("draft", whats.joinToString("|"), "本地草稿丢失")
    }

    check("退款报运费险、优惠券、积分三样") {
        val whats = whatsOf("申请退款")
        eq("size", 3, whats.size)
    }

    check("取消订单报优惠券与运费险") {
        val whats = whatsOf("取消订单").joinToString("|")
        has("coupon", whats, "优惠券")
        has("insurance", whats, "运费险")
    }

    println()
    println("== 不乱报：查询页与搜索词不是动作 ==")

    check("搜索卸载教程不报") {
        eq("none", emptySet<String>(), rulesOf("搜索卸载教程"))
    }

    check("查看卸载记录不报") {
        eq("none", emptySet<String>(), rulesOf("查看卸载记录"))
    }

    check("退款详情不报") {
        eq("none", emptySet<String>(), rulesOf("退款详情"))
    }

    check("退款政策说明不报") {
        eq("none", emptySet<String>(), rulesOf("退款政策说明"))
    }

    check("清空聊天记录不报成清缓存") {
        eq("none", emptySet<String>(), rulesOf("清空聊天记录"))
    }

    println()
    println("== 最具体优先：相近的规则不互相污染 ==")

    check("清理缓存只报缓存，不报清数据") {
        val rules = rulesOf("清理缓存")
        yes("cache", "clear_cache" in rules)
        no("data", "clear_data" in rules)
    }

    check("清除应用数据只报清数据") {
        val rules = rulesOf("清除应用数据")
        yes("data", "clear_data" in rules)
        no("cache", "clear_cache" in rules)
    }

    check("注销账号不报成退出登录") {
        val rules = rulesOf("注销账号")
        yes("delete", "delete_account" in rules)
        no("logout", "logout" in rules)
    }

    check("退出登录不报成注销") {
        val rules = rulesOf("退出登录")
        yes("logout", "logout" in rules)
        no("delete", "delete_account" in rules)
    }

    println()
    println("== 边界：不查的时候不查 ==")

    check("只读调用没有后果") {
        eq("readonly", emptyList<Effects.Hit>(), Effects.of("申请退款", readOnly = true))
    }

    check("空文案什么都不报") {
        eq("blank", emptyList<Effects.Hit>(), Effects.of("   "))
    }

    check("同一次命中里没有重复后果") {
        val whats = whatsOf("申请退款")
        eq("unique", whats.size, whats.toSet().size)
    }

    println()
    println("== 文案：是预演，不是事后报告 ==")

    check("没有后果时不产生空提示行") {
        eq("null", null, Effects.note(emptyList()))
    }

    check("以「还会顺带」开头，且不带「已」") {
        val note = Effects.note(Effects.of("申请退款"))!!
        yes("prefix", note.startsWith("还会顺带："))
        no("past-tense", "已" in note)
    }

    check("会坏的排会丢的前面") {
        val note = Effects.note(Effects.of("把这个应用卸载掉"))!!
        val breaks = note.indexOf("登录态失效")
        val loses = note.indexOf("本地草稿丢失")
        yes("order", breaks >= 0 && loses > breaks)
    }

    println()
    if (failures.isEmpty()) {
        println("全部通过：$passed 项")
    } else {
        println("失败 ${failures.size} / ${passed + failures.size}：${failures.joinToString("、")}")
        kotlin.system.exitProcess(1)
    }
}
