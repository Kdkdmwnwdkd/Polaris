/**
 * 补偿清单 harness（§11.20.5：出了设备边界的事，纯 JVM）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、入口不在」：
 *  - 点中的文案 → 规则 → 账本 → TTL 文案 → 小票那一句；
 *  - 接线：点屏那一刻有没有真的记、ui_click 是不是**成功才记**、
 *    清单页是不是走单例、设置里进不进得去；
 *  - 边界：清单不许进备份（单号与金额跟着网盘走是泄漏）。
 */
import com.beichen.polaris.compensate.CompensationStore
import com.beichen.polaris.core.agent.UiDangerWords
import com.beichen.polaris.core.compensate.Compensation
import com.beichen.polaris.core.compensate.CompensationCustom
import com.beichen.polaris.core.compensate.CompensationLedger
import com.beichen.polaris.core.compensate.CompensationPartial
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

private fun assertEquals(expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("期望 $expected，实际 $actual")
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun assertNotNull(value: Any?) {
    if (value == null) throw AssertionError("期望非 null，实际 null")
}

private fun tmpDir(name: String): File =
    File(System.getProperty("java.io.tmpdir"), "qa-compensate-$name-${System.nanoTime()}").apply { mkdirs() }

private fun read(path: String): String = File(path).readText()

private const val HOUR = 3_600_000L

fun main() {
    println("=== §11.20.5 出了设备边界的事（Compensation）===")
    val now = System.currentTimeMillis()
    val dir = tmpDir("chain")

    // ---------------------------------------------------------------- 链路
    check("C-01 点中「确认支付」→ 记账 → 清单里有一条付款") {
        val d = tmpDir("c01")
        assertTrue("应当记下来", CompensationStore.note(d, "确认支付", now))
        val notes = CompensationStore.of(d).snapshot()
        assertEquals(1, notes.size)
        assertEquals("payment", notes.first().rule)
        assertEquals(0L, notes.first().deadlineAt)
    }

    check("C-02 点中「转账给张三 200 元」→ 24 小时窗口 → 还剩 23 小时") {
        val d = tmpDir("c02")
        CompensationStore.note(d, "转账给张三 200 元", now - HOUR)
        val note = CompensationStore.of(d).snapshot().first()
        val entry = Compensation.entryOf(note)
        assertEquals(Compensation.State.OPEN, Compensation.state(entry, now))
        val status = Compensation.statusText(entry, now)
        assertTrue("文案应说还剩：$status", status.contains("还剩"))
        assertTrue("应说 23 小时：$status", status.contains("23 小时"))
        assertTrue("对象原文要留着：${note.subject}", note.subject.contains("200 元"))
    }

    check("C-03 窗口过了之后，文案改口且不再说「还剩」") {
        val d = tmpDir("c03")
        CompensationStore.note(d, "转账给张三", now - 25 * HOUR)
        val entry = Compensation.entryOf(CompensationStore.of(d).snapshot().first())
        val status = Compensation.statusText(entry, now)
        assertEquals(Compensation.State.EXPIRED, Compensation.state(entry, now))
        assertTrue("应说已过期：$status", status.contains("已经过期"))
        assertTrue("过期不许说还剩：$status", !status.contains("还剩"))
    }

    check("C-04 点了个「返回」不记账（判不出规则就不记）") {
        val d = tmpDir("c04")
        assertEquals(false, CompensationStore.note(d, "返回", now))
        assertEquals(0, CompensationStore.of(d).size())
    }

    check("C-05 小票那一句说清条数与去处，细节留给清单页") {
        val d = tmpDir("c05")
        CompensationStore.note(d, "转账给张三", now)
        CompensationStore.note(d, "确认支付", now)
        val line = Compensation.summaryOf(CompensationStore.of(d).snapshot(), now)
        assertTrue("要报条数：$line", line != null && line.contains("2 步"))
        assertTrue("要给去处：$line", line!!.contains("设置 → 数据"))
        assertTrue("不应把怎么撤塞进小票：$line", !line.contains("怎么撤"))
    }

    check("C-06 同一个按钮连点两次合并成一条，次数显示 ×2") {
        val d = tmpDir("c06")
        val e = Compensation.entryOf("转账给张三", now)!!
        CompensationLedger(File(d, "compensate/notes.json")) { now }.record(listOf(e, e), now)
        val notes = CompensationLedger(File(d, "compensate/notes.json")) { now }.snapshot()
        assertEquals(1, notes.size)
        assertEquals(2, notes.first().hits)
    }

    check("C-07 两笔不同金额各自一条（不抹数字）") {
        val d = tmpDir("c07")
        CompensationStore.note(d, "转账给张三 200 元", now)
        CompensationStore.note(d, "转账给张三 500 元", now)
        val subjects = CompensationStore.of(d).snapshot().map { it.subject }
        assertEquals(2, subjects.size)
        assertTrue("两笔都得留着", subjects.any { it.contains("200") } && subjects.any { it.contains("500") })
    }

    check("C-08 清空之后重开不复现") {
        val d = tmpDir("c08")
        CompensationStore.note(d, "转账给张三", now)
        CompensationStore.of(d).clear()
        CompensationStore.reset()
        assertEquals(0, CompensationStore.of(d).size())
    }

    check("C-09 超过 48 小时的老账在加载时清掉") {
        val file = File(tmpDir("c09"), "compensate/notes.json")
        val old = now - 60 * HOUR
        CompensationLedger(file) { old }.record(listOf(Compensation.entryOf("转账给张三", old)!!), old)
        assertEquals(0, CompensationLedger(file) { now }.size())
    }

    // ------------------------------------------------------------ 高危词归属
    check("C-10 高危词表每一条都有归属") {
        val missing = UiDangerWords.words().filter { Compensation.COVER[it] == null }
        assertTrue("没登记的：$missing", missing.isEmpty())
    }

    check("C-11 动作类词都能给出补偿路径，入口类词都不记") {
        UiDangerWords.words().forEach { w ->
            val cover = Compensation.COVER[w]
            if (cover == Compensation.Coverage.ACT) {
                assertTrue("「$w」应能判出规则", Compensation.of(w) != null)
            } else {
                assertTrue("「$w」是入口，不该记", Compensation.of(w) == null)
            }
        }
    }

    // -------------------------------------------------------------- 钉接线
    check("C-12 读源码：点屏前必须真的记一次（Tap/LongPress 都算）") {
        val src = read("app/src/main/java/com/beichen/polaris/automation/UiAutomationTools.kt")
        assertTrue("runOnService 里没有 CompensationStore.note", src.contains("CompensationStore.note("))
        assertTrue("Tap 必须取点中的文字", src.contains("is HandAction.Tap -> svc.labelAt("))
        assertTrue("LongPress 也要取", src.contains("is HandAction.LongPress -> svc.labelAt("))
        val noteAt = src.indexOf("CompensationStore.note(")
        val actionAt = src.indexOf("ok = block(svc)")
        assertTrue("必须在动作之前记：动作一发出这一屏就没了", noteAt in 1 until actionAt)
    }

    check("C-13 读源码：ui_click 只在成功分支记") {
        val src = read("app/src/main/java/com/beichen/polaris/automation/UiAutomationTools.kt")
        val okAt = src.indexOf("if (ok) {", src.indexOf("class UiClickTool"))
        val note = src.indexOf("CompensationStore.note(svc.filesDir, text ?: rid)", okAt)
        assertTrue("成功分支里没有记账", note > okAt)
        val failAt = src.indexOf("click_not_found", okAt)
        assertTrue("记账不能落到失败分支之后", note < failAt)
    }

    check("C-14 读源码：点中的文字取的是最深那一层，拿不到就不猜") {
        val src = read("app/src/main/java/com/beichen/polaris/automation/AgentAccessibilityService.kt")
        assertTrue("没有 labelAt", src.contains("fun labelAt(x: Int, y: Int): String?"))
        assertTrue("必须从当前窗口取", src.contains("rootInActiveWindow"))
        assertTrue("拿不到要返回 null 而不是整屏文字", src.contains("MAX_LABEL_DEPTH"))
    }

    check("C-15 读源码：小票真的接上清单") {
        val src = read("app/src/main/java/com/beichen/polaris/ui/ReceiptFacade.kt")
        assertTrue("小票没拼清单那一句", src.contains("Compensation.summaryOf("))
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue("装配点没把账本接进去", vm.contains("boundaryNotes ="))
        assertTrue("必须走单例", vm.contains("CompensationStore.of(app.filesDir)"))
    }

    check("C-16 读源码：清单页走单例、设置里进得去、路由有分支") {
        val page = read("app/src/main/java/com/beichen/polaris/ui/CompensationScreen.kt")
        assertTrue("页面自己 new 了账本（清空会被覆盖）", page.contains("CompensationStore.of(ctx.filesDir)"))
        val settings = read("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt")
        assertTrue("设置里没有入口", settings.contains("AppDest.BOUNDARY"))
        val scaffold = read("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
        assertTrue("路由没有分支（页面写了进不去）", scaffold.contains("AppDest.BOUNDARY -> CompensationScreen()"))
        val dest = read("app/src/main/java/com/beichen/polaris/ui/AppDest.kt")
        assertTrue("路由表里没有这条", dest.contains("BOUNDARY(\"boundary\""))
    }

    check("C-17 清单不进备份（单号与金额不该跟着网盘走）") {
        val backup = read("app/src/main/java/com/beichen/polaris/ui/BackupUseCase.kt")
        assertTrue("备份里出现了清单：等于把账单寄出去", !backup.contains("compensate"))
        assertTrue("备份里不该引用 Note", !backup.contains("Compensation"))
    }

    check("C-18 已登记的全局对象里能看到账本") {
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 没登记 CompensationStore", graph.contains("name = \"CompensationStore\""))
        assertTrue("reset 没接上", graph.contains("CompensationStore.reset()"))
    }

    // -------------------------------------------------------- 部分撤回（§11.20.5）
    check("C-19 部分撤回：登记后重开还在，进度写明还差多少、是谁记的") {
        val d = tmpDir("c19")
        CompensationStore.note(d, "转账给张三 200 元", now)
        val note = CompensationStore.of(d).snapshot().first()
        val out = CompensationStore.of(d).partial(note.at, note.rule, "150")
        assertTrue(out.message, out.ok)
        CompensationStore.reset()
        val reopened = CompensationStore.of(d).snapshot().first()
        assertEquals(15000L, reopened.doneCents)
        val text = CompensationPartial.progressText(reopened)
        assertTrue("要说还差 50：$text", text.contains("还差 50 元"))
        assertTrue("要写明自己记的：$text", text.contains("你自己记的"))
    }

    check("C-20 超额登记被拒且不动账，重开后还是原来那个数") {
        val d = tmpDir("c20")
        CompensationStore.note(d, "转账给张三 200 元", now)
        val note = CompensationStore.of(d).snapshot().first()
        assertTrue("登记应成功", CompensationStore.of(d).partial(note.at, note.rule, "150").ok)
        val over = CompensationStore.of(d).partial(note.at, note.rule, "80")
        assertEquals(false, over.ok)
        assertTrue("要说清最多还能记多少：${over.message}", over.message.contains("最多还能记 50 元"))
        assertEquals(15000L, CompensationStore.of(d).snapshot().first().doneCents)
    }

    check("C-21 全部撤完改口不再催，清掉登记后恢复未处理") {
        val d = tmpDir("c21")
        CompensationStore.note(d, "转账给张三 200 元", now)
        val note = CompensationStore.of(d).snapshot().first()
        assertTrue("结清应成功", CompensationStore.of(d).settle(note.at, note.rule).ok)
        val settled = CompensationStore.of(d).snapshot().first()
        assertEquals(20000L, settled.doneCents)
        val header = CompensationPartial.headerStatus(settled, now)
        assertTrue("结清后应说已撤完：$header", header.contains("已撤完"))
        assertTrue("结清后不许再催：$header", !header.contains("还剩"))
        assertTrue("清掉登记应成功", CompensationStore.of(d).resetPartial(note.at, note.rule))
        val reset = CompensationStore.of(d).snapshot().first()
        assertEquals(0L, reset.doneCents)
        assertEquals(0L, reset.settledAt)
        assertEquals("转账给张三 200 元", reset.subject)
    }

    check("C-22 读源码：清单页接了三个入口与纯函数文案，结清后不再给登记按钮") {
        val page = read("app/src/main/java/com/beichen/polaris/ui/CompensationScreen.kt")
        val missing = listOf(
            "ledger.partial(", "ledger.settle(", "ledger.resetPartial(",
            "CompensationPartial.headerStatus(", "CompensationPartial.progressText(",
            "if (stage != CompensationPartial.Stage.DONE)"
        ).filterNot { page.contains(it) }
        assertTrue("页面没接上的：$missing", missing.isEmpty())
        val ledger = read("core/src/main/java/com/beichen/polaris/core/compensate/CompensationLedger.kt")
        val bodies = listOf(
            "partial" to "settle",
            "settle" to "resetPartial",
            "resetPartial" to "snapshot"
        )
        bodies.forEach { (from, to) ->
            val body = ledger.substringAfter("fun $from(").substringBefore("fun $to(")
            assertTrue("$from 必须落盘", body.contains("persist()"))
        }
    }

    // ---------------------------------------------- 自定义补偿路径（§11.20.5 最后一格）
    check("C-23 自定义规则：写进去 → 点中对应按钮 → 按用户写的记进清单，重开还在") {
        val d = tmpDir("c23")
        val added = CompensationStore.custom(d).add(
            "自动续费", "App Store → 订阅 → 取消续订", "Apple 支持", "7天"
        )
        assertTrue("应当能加上：$added", added is CompensationCustom.AddResult.Ok)
        assertTrue("应真记了一条", CompensationStore.note(d, "确认自动续费 198 元", now))
        CompensationStore.reset()
        val note = CompensationStore.of(d).snapshot().first()
        assertEquals("user:自动续费", note.rule)
        assertEquals("自动续费", note.label)
        assertEquals("App Store → 订阅 → 取消续订", note.how)
        assertEquals("Apple 支持", note.who)
        assertEquals(now + 7L * 24 * 3_600_000L, note.deadlineAt)
        assertTrue("对象原文要留着：${note.subject}", "198 元" in note.subject)
        val entry = Compensation.entryOf(note)
        val status = Compensation.statusText(entry, now)
        assertTrue("应按用户写的 7 天说还剩：$status", "还剩" in status && "7 天" in status)
    }

    check("C-24 只补内置：内置已覆盖的动作不能自定义，且内置仍优先") {
        val d = tmpDir("c24")
        val rejected = CompensationStore.custom(d).add("付款", "在订单里申请退款", "商户", "")
        assertTrue("内置已覆盖应拒收", rejected is CompensationCustom.AddResult.Rejected)
        assertEquals("被拒的不落盘", 0, CompensationStore.custom(d).rules().size)
        val rules = CompensationCustom.toRules(CompensationStore.custom(d).rules())
        assertNotNull(Compensation.of("确认支付", rules))
        assertEquals("payment", Compensation.of("确认支付", rules)!!.id)
    }

    check("C-25 长于 48 小时的期限不会被账本提前删掉") {
        val d = tmpDir("c25")
        val day = 24L * 3_600_000L
        val added = CompensationStore.custom(d).add(
            "自动续费", "App Store → 订阅 → 取消续订", "Apple 支持", "7天"
        )
        assertTrue("应当能加上：$added", added is CompensationCustom.AddResult.Ok)
        assertTrue("应当记下来", CompensationStore.note(d, "确认自动续费", now - 3 * day))
        // 重开：加载时 prune 用的是真实当前时刻，第 3 天仍在 7 天期限内，不能被当老账清掉。
        CompensationStore.reset()
        assertEquals(1, CompensationStore.of(d).size())
        val entry = Compensation.entryOf(CompensationStore.of(d).snapshot().first())
        assertEquals(Compensation.State.OPEN, Compensation.state(entry, now))
    }

    check("C-26 信息页与取消动作不记，取消订阅不是出边界动作") {
        val d = tmpDir("c26")
        CompensationStore.custom(d).add("订阅", "在对应平台里取消续订", "平台客服", "")
        assertEquals(false, CompensationStore.note(d, "订阅记录", now))
        assertEquals(false, CompensationStore.note(d, "订阅管理", now))
        assertEquals(false, CompensationStore.note(d, "取消订阅", now))
        assertTrue("确认订阅应记", CompensationStore.note(d, "确认订阅", now))
        assertEquals(1, CompensationStore.of(d).size())
    }

    check("C-27 读源码：点屏记一条时真读了自定义规则，页面空清单时也进得去表单") {
        val store = read("app/src/main/java/com/beichen/polaris/compensate/CompensationStore.kt")
        assertTrue("没把自定义规则传给判定", "CompensationCustom.toRules(custom(filesDir).rules())" in store)
        assertTrue("判定没带自定义规则", "Compensation.entryOf(text, at, customRules)" in store)
        val page = read("app/src/main/java/com/beichen/polaris/ui/CompensationScreen.kt")
        assertTrue("页面没接自定义区块", "CompensationCustomSection(book = remember { CompensationStore.custom(ctx.filesDir) })" in page)
        assertTrue("自定义区块必须在空清单分支之外", page.indexOf("CompensationCustomSection(") < page.indexOf("if (notes.isEmpty())"))
        val section = read("app/src/main/java/com/beichen/polaris/ui/CompensationCustomSection.kt")
        assertTrue("表单没调书的 add", "book.add(word, how, who, window)" in section)
        assertTrue("拒收理由没贴着显示", "is CompensationCustom.AddResult.Rejected -> error = r.reason" in section)
        assertTrue("删掉没调书的 remove", "book.remove(it.word)" in section)
    }

    dir.deleteRecursively()
    println()
    println("==== 结果：PASS=$pass FAIL=$fail ====")
    if (fail > 0) kotlin.system.exitProcess(1)
}
