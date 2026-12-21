/**
 * §11.17.4 (3) harness：运行进度进系统通知（ProgressNote 纯口径 + 发送端 / 宿主 / 组装根接线）。
 *
 * 编译闭包只有 ProgressNote（零 Android、零依赖、零 import）——谁往里塞依赖这个 runner 会先编译失败。
 * 单测钉口径；这里钉**行为边界与「代码在、接线不在」**：
 *  - 行为：三态判定 / 标题与分钟粒度（负耗时、差 1 毫秒）/ 转圈·常驻·刷新开关 / 刷新节拍边界 /
 *    同文不重发；
 *  - 接线（读源码）：发送端用标准通知、固定 id、低优先级只响一次、不编百分比、点通知回主界面；
 *    独立通道且低重要性；宿主接两个布尔、OFF 撤下清锚点、等用户不设唤醒、节拍与文案走 ProgressNote；
 *    组装根五态接线且与光带共用同一个等待判定；core 纯规则、不加工具、不登记单例。
 */
import com.beichen.polaris.core.agent.ProgressNote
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

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun read(path: String): String {
    val f = File(path)
    if (!f.isFile) throw AssertionError("找不到 $path —— 文件改名了？本 harness 失效")
    return f.readText()
}

private fun countOf(src: String, needle: String): Int {
    var n = 0
    var from = 0
    while (true) {
        val at = src.indexOf(needle, from)
        if (at < 0) return n
        n++
        from = at + needle.length
    }
}

fun main() {
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("P-01 三态判定：没在跑一律 OFF、在跑等用户 WAITING、在跑且没人等 RUNNING") {
        assertEquals("没在跑也没有等待：撤下", ProgressNote.State.OFF, ProgressNote.stateOf(false, false))
        assertEquals("没在跑（即使等待标记残留）：仍然撤下", ProgressNote.State.OFF, ProgressNote.stateOf(false, true))
        assertEquals("在跑、没人等：转圈", ProgressNote.State.RUNNING, ProgressNote.stateOf(true, false))
        assertEquals("在跑、挂着等待卡：停转等用户", ProgressNote.State.WAITING, ProgressNote.stateOf(true, true))
    }

    check("P-02 文字与分钟粒度：不满一分钟说刚起步、到分钟才加一、负耗时按零、等用户不随时间变") {
        assertEquals("0 秒说刚起步", "刚起步 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 0L))
        assertEquals("差 1 毫秒不满一分钟仍是刚起步", "刚起步 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 59_999L))
        assertEquals("整一分钟说已进行 1 分钟", "已进行 1 分钟 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 60_000L))
        assertEquals("125 秒按 2 分钟（不四舍五入）", "已进行 2 分钟 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 125_000L))
        assertEquals("负耗时按 0：不显示负分钟", "刚起步 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, -60_000L))
        assertEquals("分钟换算：负耗时按 0", 0L, ProgressNote.minutesOf(-60_000L))
        assertEquals("分钟换算：差 1 毫秒按 0", 0L, ProgressNote.minutesOf(59_999L))
        assertEquals("分钟换算：119999 仍是 1 分钟", 1L, ProgressNote.minutesOf(119_999L))
        assertEquals("分钟换算：127 秒是 2 分钟", 2L, ProgressNote.minutesOf(127_000L))
        assertEquals("OFF 没有正文", "", ProgressNote.text(ProgressNote.State.OFF, 90_000L))
        assertEquals("OFF 没有标题", "", ProgressNote.title(ProgressNote.State.OFF))
        assertEquals("运行中标题", "北辰正在操作", ProgressNote.title(ProgressNote.State.RUNNING))
        assertEquals("等用户标题", "北辰在等你", ProgressNote.title(ProgressNote.State.WAITING))
        assertEquals("等用户正文", "等你确认一下 · 点这里回到对话", ProgressNote.text(ProgressNote.State.WAITING, 0L))
        assertEquals(
            "等用户正文不随时间变（不设唤醒的前提）",
            ProgressNote.text(ProgressNote.State.WAITING, 0L),
            ProgressNote.text(ProgressNote.State.WAITING, 600_000L)
        )
    }

    check("P-03 转圈、常驻、刷新：只有 RUNNING 转且要刷新、WAITING 停转但常驻") {
        assertTrue("OFF 不转", !ProgressNote.spinning(ProgressNote.State.OFF))
        assertTrue("RUNNING 转圈", ProgressNote.spinning(ProgressNote.State.RUNNING))
        assertTrue("WAITING 停转（不假装还在动）", !ProgressNote.spinning(ProgressNote.State.WAITING))
        assertTrue("OFF 不常驻", !ProgressNote.ongoing(ProgressNote.State.OFF))
        assertTrue("RUNNING 常驻", ProgressNote.ongoing(ProgressNote.State.RUNNING))
        assertTrue("WAITING 常驻（还在等用户，不该被划掉）", ProgressNote.ongoing(ProgressNote.State.WAITING))
        assertTrue("OFF 不需要刷新", !ProgressNote.needsTicker(ProgressNote.State.OFF))
        assertTrue("RUNNING 要按分钟刷新", ProgressNote.needsTicker(ProgressNote.State.RUNNING))
        assertTrue("WAITING 句子不变、不设唤醒", !ProgressNote.needsTicker(ProgressNote.State.WAITING))
    }

    check("P-04 刷新节拍：到整分钟边界、至少半秒防忙等、负耗时按整分钟、全周期有界") {
        assertEquals("0 秒时等一整分钟", 60_000L, ProgressNote.refreshDelayMs(0L))
        assertEquals("30 秒时还剩 30 秒", 30_000L, ProgressNote.refreshDelayMs(30_000L))
        assertEquals("59.5 秒时只差 500 毫秒", 500L, ProgressNote.refreshDelayMs(59_500L))
        assertEquals("差 1 毫秒到边界：至少等 500 毫秒（不忙等）", 500L, ProgressNote.refreshDelayMs(59_999L))
        assertEquals("整一分钟时等下一分钟", 60_000L, ProgressNote.refreshDelayMs(60_000L))
        assertEquals("60.001 秒时等 59.999 秒", 59_999L, ProgressNote.refreshDelayMs(60_001L))
        assertEquals("负耗时按整分钟", 60_000L, ProgressNote.refreshDelayMs(-100L))
        var t = 0L
        while (t <= 180_000L) {
            val d = ProgressNote.refreshDelayMs(t)
            assertTrue("${t}ms 的等待 $d 越出 [500, 60000]", d in 500L..60_000L)
            t += 137L
        }
    }

    check("P-05 只在该发时重发：状态或文字变了才 true") {
        assertTrue("首次（无前态）必须发", ProgressNote.changed(null, "", ProgressNote.State.RUNNING, "刚起步 · 点这里查看"))
        assertTrue(
            "状态与文字都没变：不重发",
            !ProgressNote.changed(ProgressNote.State.RUNNING, "刚起步 · 点这里查看", ProgressNote.State.RUNNING, "刚起步 · 点这里查看")
        )
        assertTrue(
            "文字变了（跨分钟）要发",
            ProgressNote.changed(ProgressNote.State.RUNNING, "刚起步 · 点这里查看", ProgressNote.State.RUNNING, "已进行 1 分钟 · 点这里查看")
        )
        assertTrue(
            "状态变了（转为等用户）要发",
            ProgressNote.changed(ProgressNote.State.RUNNING, "已进行 1 分钟 · 点这里查看", ProgressNote.State.WAITING, "等你确认一下 · 点这里回到对话")
        )
        assertTrue(
            "状态变了（回来继续）要发",
            ProgressNote.changed(ProgressNote.State.WAITING, "等你确认一下 · 点这里回到对话", ProgressNote.State.RUNNING, "已进行 1 分钟 · 点这里查看")
        )
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("P-06 core 纯规则：零 Android 零依赖零 import、无状态、不落盘、不加工具、不登记单例") {
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/ProgressNote.kt")
        assertTrue("ProgressNote 不许引 android", "import android" !in core)
        assertTrue("ProgressNote 不许引 androidx", "import androidx" !in core)
        assertTrue("ProgressNote 必须零 import（独立可编译）", "import " !in core)
        assertTrue("ProgressNote 不写盘", "File(" !in core && "SharedPreferences" !in core)
        assertTrue("ProgressNote 不碰协程/线程/时钟（纯函数 + 常量）", "delay(" !in core && "Thread" !in core && "System." !in core && "currentTimeMillis" !in core)
        val catalog = read("core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt")
        assertTrue("进度通知是界面机制，不该变成新工具", "progress_note" !in catalog.lowercase() && "ProgressNote" !in catalog)
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("通知无单例状态，不该登记 AppGraph", "ProgressNote" !in graph && "RunProgress" !in graph)
    }

    check("P-07 发送端契约：标准通知、固定 id 原地更新、低优先级只响一次、不编百分比、点通知回主界面") {
        val n = read("app/src/main/java/com/beichen/polaris/ui/RunProgressNotifier.kt")
        assertTrue("用标准通知（不是私有接口/悬浮窗）", "NotificationCompat.Builder(context, CHANNEL_ID)" in n)
        assertTrue("固定通知 id 常量", "const val NOTIFY_ID = 0x0B17" in n)
        assertEquals("只从固定 id 发一条（不堆成一列）", 1, countOf(n, "notify(NOTIFY_ID, builder.build())"))
        assertTrue("常驻由 ProgressNote.ongoing 判定", ".setOngoing(ProgressNote.ongoing(state))" in n)
        assertTrue("只响一次（换字不重复提示）", ".setOnlyAlertOnce(true)" in n)
        assertTrue("低优先级（不浮出不打扰）", ".setPriority(NotificationCompat.PRIORITY_LOW)" in n)
        assertTrue("标题来自 ProgressNote.title", ".setContentTitle(ProgressNote.title(state))" in n)
        assertTrue("正文只由调用方传入（来自 ProgressNote.text）", ".setContentText(text)" in n)
        val spinAt = n.indexOf("if (ProgressNote.spinning(state)) {")
        val progAt = n.indexOf("builder.setProgress(0, 0, true)")
        assertTrue("转圈必须判 spinning", spinAt >= 0)
        assertTrue("不确定进度（不编百分比）", progAt > spinAt)
        assertEquals("全文件只在转圈分支设置一次进度条", 1, countOf(n, "builder.setProgress("))
        assertTrue("等用户不许给满条/假进度", "setProgress(0, 0, false)" !in n && "setProgress(100" !in n)
        assertTrue("点通知回主界面（单例栈）", "Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP" in n && "MainActivity::class.java" in n)
        assertTrue("发送失败只记日志不崩", "runCatching {" in n && "AgentLogger.w(TAG" in n)
        assertTrue("不把任务/会话内容写进通知", "setContentTitle(" in n && "title(state)" in n && "messages" !in n && "conversation" !in n && "prompt" !in n)
    }

    check("P-08 通道契约：独立低重要性通道、不冒红点、不加服务/权限") {
        val n = read("app/src/main/java/com/beichen/polaris/ui/RunProgressNotifier.kt")
        assertTrue("独立通道 id", "const val CHANNEL_ID = \"agentkit_run_progress\"" in n)
        assertTrue("低重要性（不响铃不震动）", "NotificationManager.IMPORTANCE_LOW" in n)
        assertTrue("不冒红点", "setShowBadge(false)" in n)
        assertTrue("通道有说明", "description = \"任务运行期间显示进度，结束后自动消失\"" in n)
        assertTrue("全文件只建一个通道", 1 == countOf(n, "createNotificationChannel("))
        val manifest = read("app/src/main/AndroidManifest.xml")
        assertTrue("不新增服务/前台服务（进度通知不是常驻服务）", "RunProgress" !in manifest && "run_progress" !in manifest)
        assertEquals("复用已有通知权限，不新增", 1, countOf(manifest, "POST_NOTIFICATIONS"))
        assertTrue("不做悬浮窗/系统窗口", "SYSTEM_ALERT_WINDOW" !in n && "WindowManager" !in n && "addView(" !in n)
    }

    check("P-09 宿主契约：只接两个布尔、OFF 撤下清锚点、等用户不设唤醒、文案与节拍全走 ProgressNote") {
        val host = read("app/src/main/java/com/beichen/polaris/ui/RunProgressHost.kt")
        assertTrue("只接两个纯布尔（R14 窄接口）", "fun RunProgressHost(running: Boolean, waitingForUser: Boolean)" in host)
        assertTrue("不持 ChatViewModel 或任何界面状态", "ChatViewModel" !in host && "vm." !in host)
        assertTrue("状态判定走 ProgressNote.stateOf", "val state = ProgressNote.stateOf(running, waitingForUser)" in host)
        assertTrue("OFF 撤下通知", "RunProgressNotifier.cancel(context)" in host)
        val offAt = host.indexOf("if (state == ProgressNote.State.OFF) {")
        val clearAt = host.indexOf("startedAt = 0L")
        val cancelAt = host.indexOf("RunProgressNotifier.cancel(context)")
        assertTrue("OFF 分支先清锚点再撤下通知", offAt >= 0 && clearAt > offAt && cancelAt > clearAt)
        assertTrue("锚点只在没起表时设置（RUNNING↔WAITING 不重置）", "if (startedAt == 0L) startedAt = SystemClock.elapsedRealtime()" in host)
        assertTrue("旋屏不重置计时（saveable）", "rememberSaveable { mutableLongStateOf(0L) }" in host)
        assertTrue("正文走 ProgressNote.text", "val text = ProgressNote.text(state, elapsed)" in host)
        val changedAt = host.indexOf("if (ProgressNote.changed(prevState, prevText, state, text)) {")
        val showAt = host.indexOf("RunProgressNotifier.show(context, state, text)")
        assertTrue("同文不重发：changed 判过才调 show", changedAt >= 0 && showAt > changedAt)
        assertTrue("等用户时不设唤醒（awaitCancellation 挂到状态变化）", "if (!ProgressNote.needsTicker(state)) awaitCancellation()" in host)
        assertTrue("节拍走 ProgressNote.refreshDelayMs", "delay(ProgressNote.refreshDelayMs(elapsed))" in host)
        assertTrue("宿主自己不算文案/状态（只转调）", "\"已进行" !in host && "\"北辰" !in host)
    }

    check("P-10 组装根接线：五态进宿主、与光带共用等待判定、挂在 BoxWithConstraints 内 BackHandler 之前") {
        val app = read("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
        assertTrue("等用户由审批/提问/计划/接力四张卡合成", "val haloWaiting = haloApproval != null || haloAsk != null || haloPlan != null || haloRelay != null" in app)
        assertTrue("光带与通知共用同一个等待判定", "val haloMode = RunningHalo.modeOf(haloRunning, haloWaiting)" in app)
        val callAt = app.indexOf("        RunProgressHost(haloRunning, haloWaiting)")
        assertTrue("挂在组装根上（读的是五态，不是只读运行态）", callAt >= 0)
        val boxAt = app.indexOf("BoxWithConstraints(")
        val backAt = app.indexOf("        BackHandler {")
        assertTrue("在 BoxWithConstraints 根内、BackHandler 之前", boxAt >= 0 && backAt > callAt && callAt > boxAt)
        assertEquals("全文件只挂一次", 1, countOf(app, "RunProgressHost("))
        assertTrue("读运行态", "vm.isRunning.collectAsStateWithLifecycle()" in app)
        assertTrue("读审批待定", "vm.pendingApproval.collectAsStateWithLifecycle()" in app)
        assertTrue("读提问待定", "vm.askUserPending.collectAsStateWithLifecycle()" in app)
        assertTrue("读计划待定", "vm.planPending.collectAsStateWithLifecycle()" in app)
        assertTrue("读接力待定", "vm.relayPending.collectAsStateWithLifecycle()" in app)
    }

    println("\nPROGRESS-NOTE: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
