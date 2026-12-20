import com.beichen.polaris.core.agent.ApprovalInbox
import com.beichen.polaris.core.agent.ApprovalTurn
import java.io.File

/**
 * §11.17.8 (2) 审批待办箱 harness。
 *
 * 编译闭包：ApprovalInbox + ApprovalTurn + DenyMessage（都零 Android）。
 * 前 6 条跑行为（超时合并 / 上限挤老 / 过期边界 / 裁决不可改判 / 记账三态只在超时落待办 /
 * 重试话术与 reset），后 6 条读源码钉接线（零 Android / ApprovalTurn 只在超时分支记 /
 * ChatViewModel 两处带上摘要与对话 / 路由与设置入口 / 屏幕的两个动作与草稿保护 / AppGraph 登记）。
 */

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body(); pass++; println("  PASS  $name")
    } catch (t: Throwable) {
        fail++; println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun has(src: String, needle: String): Boolean = src.indexOf(needle) >= 0

private fun countOf(src: String, needle: String): Int {
    var n = 0
    var i = src.indexOf(needle)
    while (i >= 0) {
        n++
        i = src.indexOf(needle, i + needle.length)
    }
    return n
}

private fun read(path: String): String = File(path).readText(Charsets.UTF_8)

private const val T0 = 5_000_000L

fun main() {
    println("=== 审批待办箱（§11.17.8 (2)）===")

    ApprovalInbox.reset()

    check("B1 超时进待办 + 同类合并顺延 + 不同摘要各记一条") {
        ApprovalInbox.reset()
        val a = ApprovalInbox.miss("ui_tap", "点了「确认支付」", "conv-1", T0)
        assertTrue("默认待处理", a.status == ApprovalInbox.Status.PENDING)
        assertTrue("首条 id 为 1", a.id == 1L)
        assertTrue("时限 10 分钟", a.expiresAtMs == T0 + ApprovalInbox.TTL_MS)
        val b = ApprovalInbox.miss("ui_tap", "点了「确认支付」", "conv-1", T0 + 200_000L)
        assertTrue("同工具同摘要合并", b.id == a.id && b.repeats == 2)
        assertTrue("过期时刻从最近一次重算", b.expiresAtMs == T0 + 200_000L + ApprovalInbox.TTL_MS)
        val c = ApprovalInbox.miss("ui_tap", "点了「取消」", "conv-1", T0 + 200_001L)
        assertTrue("摘要不同各记一条", c.id == a.id + 1)
        assertTrue("列表两条", ApprovalInbox.count(T0 + 200_002L) == 2)
    }

    check("B2 满 20 条时第 21 条挤掉最老的，被挤的记成过期") {
        ApprovalInbox.reset()
        val first = ApprovalInbox.miss("ui_tap", "第 1 件事", "c", T0)
        for (i in 2..ApprovalInbox.MAX_OPEN) {
            ApprovalInbox.miss("ui_tap", "第 $i 件事", "c", T0 + i)
        }
        val extra = ApprovalInbox.miss("ui_tap", "第 21 件事", "c", T0 + 100)
        val open = ApprovalInbox.open.value
        assertTrue("待办不超过 20", open.size == ApprovalInbox.MAX_OPEN)
        assertTrue("最老的被挤掉", open.none { it.id == first.id })
        assertTrue("新来的在列表里", open.any { it.id == extra.id })
        val taken = ApprovalInbox.take(first.id, ApprovalInbox.Action.ALLOW, T0 + 101)
        assertTrue("被挤掉的不可再批", taken is ApprovalInbox.Take.Expired)
    }

    check("B3 过期边界：差 1ms 能批、到点过期、倒计时向上取整") {
        ApprovalInbox.reset()
        val a = ApprovalInbox.miss("ui_tap", "差 1ms", "c", T0)
        val ok = ApprovalInbox.take(a.id, ApprovalInbox.Action.ALLOW, a.expiresAtMs - 1)
        assertTrue("差 1ms 应能批", ok is ApprovalInbox.Take.Allowed)
        val b = ApprovalInbox.miss("ui_tap", "恰好到点", "c", T0)
        val late = ApprovalInbox.take(b.id, ApprovalInbox.Action.DENY, b.expiresAtMs)
        assertTrue("到点即过期", late is ApprovalInbox.Take.Expired)
        assertTrue("过期后列表为空", ApprovalInbox.count(b.expiresAtMs) == 0)
        assertTrue("整 10 分钟 = 600 秒", ApprovalInbox.remainingSeconds(b, T0) == 600)
        assertTrue("差 1ms 仍算 1 秒", ApprovalInbox.remainingSeconds(b, b.expiresAtMs - 1) == 1)
        assertTrue("到点归零", ApprovalInbox.remainingSeconds(b, b.expiresAtMs) == 0)
    }

    check("B4 已裁决不可改判；未知 id 为 Missing；历史只留最近 20 条") {
        ApprovalInbox.reset()
        val t = ApprovalInbox.miss("ui_tap", "裁决一次", "c", T0)
        assertTrue("先拒绝", ApprovalInbox.take(t.id, ApprovalInbox.Action.DENY, T0 + 1) is ApprovalInbox.Take.Denied)
        val flip = ApprovalInbox.take(t.id, ApprovalInbox.Action.ALLOW, T0 + 2)
        assertTrue("已拒绝不可改判成允许", flip is ApprovalInbox.Take.AlreadyDecided)
        assertTrue("未知 id", ApprovalInbox.take(999L, ApprovalInbox.Action.ALLOW, T0) is ApprovalInbox.Take.Missing)
        ApprovalInbox.reset()
        val ids = (1..ApprovalInbox.MAX_DONE + 3).map { i ->
            val x = ApprovalInbox.miss("ui_tap", "第 $i 件", "c", T0 + i)
            ApprovalInbox.take(x.id, ApprovalInbox.Action.DENY, T0 + i)
            x.id
        }
        assertTrue("最早的处理记录被丢", ApprovalInbox.take(ids.first(), ApprovalInbox.Action.ALLOW, T0 + 500) is ApprovalInbox.Take.Missing)
        assertTrue("最近的还在", ApprovalInbox.take(ids.last(), ApprovalInbox.Action.ALLOW, T0 + 500) is ApprovalInbox.Take.AlreadyDecided)
    }

    check("B5 只有超时分支落待办：允许/拒绝不进待办，超时带工具名摘要与对话") {
        ApprovalInbox.reset()
        var advice: String? = null
        val turn = ApprovalTurn(onAdvice = { advice = it })
        turn.record("ui_screenshot", true, true, "截图给模型看", "conv-a")
        turn.record("shell_run", false, false, "执行命令", "conv-a")
        assertTrue("允许/拒绝不该有待办", ApprovalInbox.count(T0) == 0)
        turn.record("ui_tree", null, false, "看一下当前界面", "conv-b")
        val open = ApprovalInbox.open.value
        assertTrue("超时落一条待办", open.size == 1)
        assertTrue("带上了工具名", open[0].toolName == "ui_tree")
        assertTrue("带上了摘要", open[0].summary == "看一下当前界面")
        assertTrue("带上了对话", open[0].conversationId == "conv-b")
        assertTrue("连拒两个读屏才会提示，这一条不该触发", advice == null)
    }

    check("B6 重试话术：带工具名摘要、说重新执行；空摘要不编；reset 清空且 id 回 1") {
        ApprovalInbox.reset()
        val t = ApprovalInbox.miss("ui_tap", "点了「确认支付」", "c", T0)
        val msg = ApprovalInbox.retryMessage(t)
        assertTrue("带工具名", has(msg, "ui_tap"))
        assertTrue("带摘要", has(msg, "点了「确认支付」"))
        assertTrue("说重新执行", has(msg, "重新执行"))
        val bare = ApprovalInbox.retryMessage(t.copy(summary = ""))
        assertTrue("空摘要只说工具名", bare == "刚才那条确认我同意了（ui_tap）。请重新执行这一步。")
        assertTrue("不编「刚才那个操作」", !has(bare, "刚才那个操作"))
        ApprovalInbox.take(t.id, ApprovalInbox.Action.ALLOW, T0 + 1)
        ApprovalInbox.reset()
        assertTrue("reset 后待办为空", ApprovalInbox.count(T0 + 2) == 0)
        assertTrue("reset 后 id 从 1 重来", ApprovalInbox.miss("ui_tap", "新的一条", "c", T0 + 3).id == 1L)
    }

    val inboxSrc = read("core/src/main/java/com/beichen/polaris/core/agent/ApprovalInbox.kt")
    val turnSrc = read("core/src/main/java/com/beichen/polaris/core/agent/ApprovalTurn.kt")
    val vmSrc = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
    val destSrc = read("app/src/main/java/com/beichen/polaris/ui/AppDest.kt")
    val scaffoldSrc = read("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
    val settingsSrc = read("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt")
    val screenSrc = read("app/src/main/java/com/beichen/polaris/ui/ApprovalInboxScreen.kt")
    val graphSrc = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")

    check("S1 ApprovalInbox 零 Android、只在内存里、声明了 reset") {
        assertTrue("不能 import android", !has(inboxSrc, "import android."))
        assertTrue("不落盘", !has(inboxSrc, "SharedPreferences") && !has(inboxSrc, "File("))
        assertTrue("是全局单例 object", has(inboxSrc, "object ApprovalInbox"))
        assertTrue("必须有 reset", has(inboxSrc, "fun reset()"))
    }

    check("S2 ApprovalTurn 只在超时分支记待办") {
        val nullAt = turnSrc.indexOf("null -> {")
        val missAt = turnSrc.indexOf("ApprovalInbox.miss(")
        assertTrue("超时分支要与记待办相邻", nullAt >= 0 && missAt > nullAt)
        assertTrue("只记一次", countOf(turnSrc, "ApprovalInbox.miss(") == 1)
    }

    check("S3 ChatViewModel 两处审批记账都带上摘要与当前对话") {
        assertTrue(
            "普通确认卡要传 body 与对话",
            has(vmSrc, "approvalTurn.record(toolName, outcome, grant.key == ApprovalGrouping.GROUP_UI_SCREENSHOT, body, _activeConversationId.value.orEmpty())")
        )
        assertTrue(
            "外发确认也要带预览摘要与对话",
            has(vmSrc, "approvalTurn.record(toolName, outcome, false, ApprovalPreview.of(args.toString()), _activeConversationId.value.orEmpty())")
        )
    }

    check("S4 路由、页面分支与设置入口都接上") {
        assertTrue("要有目的地", has(destSrc, "APPROVAL_INBOX(\"approval-inbox\""))
        assertTrue("要有页面分支", has(scaffoldSrc, "AppDest.APPROVAL_INBOX -> ApprovalInboxScreen("))
        assertTrue("设置数据组要有入口", has(settingsSrc, "onNavigate(AppDest.APPROVAL_INBOX)"))
    }

    check("S5 待办页：读待办流、两个动作、重试前保护草稿与在跑任务") {
        assertTrue("要订阅待办流", has(screenSrc, "ApprovalInbox.open.collectAsStateWithLifecycle()"))
        assertTrue("要定时扫过期", has(screenSrc, "ApprovalInbox.refresh("))
        assertTrue("允许走 ALLOW", has(screenSrc, "ApprovalInbox.take(t.id, ApprovalInbox.Action.ALLOW"))
        assertTrue("拒绝走 DENY", has(screenSrc, "ApprovalInbox.take(t.id, ApprovalInbox.Action.DENY"))
        assertTrue("要把重试话术放回输入框", has(screenSrc, "onSetInput(ApprovalInbox.retryMessage("))
        assertTrue("要真的发出去", has(screenSrc, "onSend()"))
        assertTrue("屏幕不能拿整个 ChatViewModel（R14）", !has(screenSrc, ": ChatViewModel"))
        assertTrue("重试后回对话页", has(screenSrc, "onOpenChat()"))
        assertTrue("要拦在跑任务", has(screenSrc, "当前有任务在跑"))
        assertTrue("要保护没发的草稿", has(screenSrc, "输入框里还有没发的内容"))
        assertTrue("不从待办里学「以后别问」", !has(screenSrc, "始终允许"))
    }

    check("S6 AppGraph 登记 ApprovalInbox（测试清场不会漏）") {
        assertTrue("要 import", has(graphSrc, "import com.beichen.polaris.core.agent.ApprovalInbox"))
        assertTrue("要登记名字", has(graphSrc, "name = \"ApprovalInbox\""))
        assertTrue("reset 要接上", has(graphSrc, "reset = { ApprovalInbox.reset() }"))
    }

    println("\n=== 汇总: PASS=$pass FAIL=$fail ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
