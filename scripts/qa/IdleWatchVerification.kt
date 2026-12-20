/**
 * §11.17.4 (4) harness：连续 3 分钟没有新操作自动结束（IdleEnd + IdleWatch 接线）。
 *
 * 单测钉纯判定的口径；这里钉**定时器行为与「代码在、接线不在」**：
 *  - 行为：整整 3 分钟阈值（差 1ms 不算）/ 无锚点不算 / 时钟回拨不算 / 空闲差值 /
 *    自动结束文案说清原因、不是模型出错、怎么继续；
 *  - 接线（读源码）：IdleWatch 按回合事件起停表、等待用户四态重置计时、到点只调一次
 *    onIdle 并 break；ChatViewModel 用 wrap 包 production()、接等待用户四态与 stop()、
 *    停止文案认领 consumeAutoEnded 并拼 IdleEnd.notice()；GenerationRunController 的
 *    正文/思考增量各 touch 一次；IdleEnd 零 Android 零依赖零 import、不落盘、不加工具、
 *    AppGraph 登记 IdleWatch。
 */
import com.beichen.polaris.core.agent.IdleEnd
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
    val t0 = 1_000_000L

    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("W-01 阈值整整 3 分钟：差 1ms 不算、满 180000ms 才算、超了也算") {
        assertEquals("连续 3 分钟必须是 180000 毫秒", 180_000L, IdleEnd.LIMIT_MS)
        assertTrue("差 1 毫秒不算到点", !IdleEnd.shouldEnd(t0, t0 + 179_999L))
        assertTrue("满 3 分钟必须结束", IdleEnd.shouldEnd(t0, t0 + 180_000L))
        assertTrue("超过 3 分钟当然结束", IdleEnd.shouldEnd(t0, t0 + 180_001L))
    }

    check("W-02 没有锚点不算空闲：首轮未开始或锚点被清零都不误杀") {
        assertEquals(0L, IdleEnd.idleMs(0L, t0 + 999_999_999L))
        assertTrue("锚点 0 不算闲了 3 分钟", !IdleEnd.shouldEnd(0L, t0 + 999_999_999L))
        assertTrue("负锚点不算", !IdleEnd.shouldEnd(-1L, t0 + 999_999_999L))
    }

    check("W-03 时钟回拨不算空闲：空闲时长不出现负数、同一时刻不到点") {
        assertEquals("回拨后空闲按 0", 0L, IdleEnd.idleMs(t0, t0 - 50_000L))
        assertTrue("回拨不能当已经等了 3 分钟", !IdleEnd.shouldEnd(t0, t0 - 50_000L))
        assertEquals("同一时刻空闲 0", 0L, IdleEnd.idleMs(t0, t0))
        assertTrue("同一时刻不到点", !IdleEnd.shouldEnd(t0, t0))
        assertEquals(0L, IdleEnd.idleMs(t0, t0 - 1L))
    }

    check("W-04 空闲时长就是差值：到点正好返回阈值") {
        assertEquals(12_345L, IdleEnd.idleMs(t0, t0 + 12_345L))
        assertEquals(180_000L, IdleEnd.idleMs(t0, t0 + 180_000L))
        assertEquals(180_001L, IdleEnd.idleMs(t0, t0 + 180_001L))
    }

    check("W-05 自动结束文案：说清 3 分钟、没有任何新操作、自动结束、不是模型出错、怎么继续") {
        val text = IdleEnd.notice()
        assertTrue("缺 3 分钟：$text", "3 分钟" in text)
        assertTrue("缺「没有任何新操作」：$text", "没有任何新操作" in text)
        assertTrue("缺「自动结束」：$text", "自动结束" in text)
        assertTrue("缺「不是模型出错」：$text", "不是模型出错" in text)
        assertTrue("缺「继续」：$text", "继续" in text)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("W-06 IdleWatch 事件接线：回合开始起表、结束停表、其余事件都算动静、reset 清场") {
        val watch = read("core/src/main/java/com/beichen/polaris/core/agent/IdleWatch.kt")
        val startedAt = watch.indexOf("is TurnEvent.TurnStarted ->")
        val endedAt = watch.indexOf("is TurnEvent.TurnEnded ->")
        val elseAt = watch.indexOf("else -> touch()")
        assertTrue("要有 TurnStarted 分支", startedAt >= 0)
        assertTrue("要有 TurnEnded 分支", endedAt > startedAt)
        assertTrue("其它事件也要 touch", elseAt > endedAt)
        val startBlock = watch.substring(startedAt, endedAt)
        assertTrue("新回合先清 ending", "ending = false" in startBlock)
        assertTrue("新回合先清 autoEnded", "autoEnded = false" in startBlock)
        assertTrue("新回合记一次活动", "touch()" in startBlock)
        assertTrue("新回合要起表", "arm(scope, waitingForUser, onIdle)" in startBlock)
        val endBlock = watch.substring(endedAt, elseAt)
        assertTrue("回合结束停表", "disarm()" in endBlock)
        assertTrue("事件更新后必须转给真实观察者", "delegate.onEvent(event)" in watch)
        val resetAt = watch.indexOf("fun reset()")
        assertTrue("必须有 reset()", resetAt >= 0)
        val resetBlock = watch.substring(resetAt)
        assertTrue("reset 要停表", "disarm()" in resetBlock)
        assertTrue("reset 要清活动时刻", "lastActivityMs = 0L" in resetBlock)
        assertTrue("reset 要清自动结束标记", "autoEnded = false" in resetBlock)
    }

    check("W-07 IdleWatch 计时器：5 秒一拍、等用户时重置、到点只触发一次再 break") {
        val watch = read("core/src/main/java/com/beichen/polaris/core/agent/IdleWatch.kt")
        assertTrue("常量 TICK_MS 必须 5000ms", "const val TICK_MS: Long = 5_000L" in watch)
        assertTrue("循环按 delay(TICK_MS) 推进", "delay(TICK_MS)" in watch)
        val waitAt = watch.indexOf("if (waitingForUser())")
        val touchWaitAt = watch.indexOf("touch()", waitAt)
        val contAt = watch.indexOf("continue", waitAt)
        assertTrue("等用户时先判 waitingForUser", waitAt >= 0)
        assertTrue("等用户时重置计时", touchWaitAt in waitAt until contAt)
        val endAt = watch.indexOf("IdleEnd.shouldEnd(lastActivityMs, System.currentTimeMillis())")
        assertTrue("到点判定必须走 IdleEnd.shouldEnd", endAt > waitAt)
        val guardAt = watch.indexOf("!ending &&", waitAt)
        assertTrue("触发前要看 ending 防止重复", guardAt in waitAt until endAt)
        val endingAt = watch.indexOf("ending = true", endAt)
        val flagAt = watch.indexOf("autoEnded = true", endAt)
        val logAt = watch.indexOf("AgentLogger.w(", endAt)
        val idleAt = watch.indexOf("runCatching { onIdle() }", endAt)
        val breakAt = watch.indexOf("break", endAt)
        assertTrue("先置 ending 再回调", endingAt > endAt)
        assertTrue("标记 autoEnded 供停止文案认领", flagAt > endingAt)
        assertTrue("写一条日志留痕", logAt > flagAt)
        assertTrue("回调要包 runCatching 不拖垮看门", idleAt > logAt)
        assertTrue("调完就退出循环", breakAt > idleAt)
        assertEquals("onIdle 只能有一个触发点", 1, countOf(watch, "onIdle()"))
        assertTrue("consumeAutoEnded 取一次即清", "val v = autoEnded" in watch && "autoEnded = false" in watch)
        assertTrue("isArmed 供测试/调用方看表在不在跑", "fun isArmed()" in watch)
    }

    check("W-08 ChatViewModel 接线：wrap 包住 production()、等用户四态、回调 stop()") {
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        val wrapAt = vm.indexOf("IdleWatch.wrap(TurnObservers.production(), viewModelScope,")
        assertTrue("观察者要用 IdleWatch.wrap 包住 production() 并传 viewModelScope", wrapAt >= 0)
        val lineEnd = vm.indexOf("\n", wrapAt)
        val line = vm.substring(wrapAt, lineEnd)
        assertTrue("审批卡挂着要算等用户", "pendingApproval.value != null" in line)
        assertTrue("提问卡挂着要算等用户", "askUserPending.value != null" in line)
        assertTrue("计划卡挂着要算等用户", "planPending.value != null" in line)
        assertTrue("接力卡挂着要算等用户", "relayPending.value != null" in line)
        assertTrue("到点回调必须走 stop()（复用既有停止收尾）", "{ stop() }" in line)
        val stopAt = vm.indexOf("IdleWatch.consumeAutoEnded()")
        assertTrue("停止文案必须认领自动结束标记", stopAt >= 0)
        val noticeAt = vm.indexOf("IdleEnd.notice()", stopAt)
        assertTrue("认领后拼上 IdleEnd.notice()", noticeAt > stopAt)
        val noticeTextAt = vm.indexOf("notice.text", noticeAt)
        assertTrue("自动结束说明要在常规停止摘要之前", noticeTextAt > noticeAt)
    }

    check("W-09 流式增量算新操作：正文与思考各调一次 onDelta，ChatViewModel 把它接到 IdleWatch.touch") {
        val gen = read("app/src/main/java/com/beichen/polaris/ui/GenerationRunController.kt")
        assertTrue("控制器不该直接依赖 IdleWatch（保持只依赖协程与 stdlib）", "IdleWatch" !in gen)
        assertTrue("要有 onDelta 回调参数（默认空）", "private val onDelta: () -> Unit = {}" in gen)
        assertEquals("正文与思考两个增量入口各调一次 onDelta", 2, countOf(gen, "onDelta()"))
        val textAt = gen.indexOf("fun appendText(")
        val reasonAt = gen.indexOf("fun appendReasoning(")
        val call1 = gen.indexOf("onDelta()", textAt)
        val call2 = gen.indexOf("onDelta()", reasonAt)
        val buf1 = gen.indexOf("val buf", textAt)
        val buf2 = gen.indexOf("val buf", reasonAt)
        assertTrue("appendText 里要调 onDelta", call1 in textAt until buf1)
        assertTrue("appendReasoning 里要调 onDelta", call2 in reasonAt until buf2)
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue("ChatViewModel 要把 onDelta 接到 IdleWatch.touch()", "onDelta = { com.beichen.polaris.core.agent.IdleWatch.touch() }" in vm)
    }

    check("W-10 边界：IdleEnd 零 Android 零依赖零 import、不落盘、不加工具、AppGraph 登记") {
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/IdleEnd.kt")
        assertTrue("IdleEnd 不许引 android", "import android" !in core)
        assertTrue("IdleEnd 不许引 androidx", "import androidx" !in core)
        assertTrue("IdleEnd 必须零 import（独立可编译）", "import " !in core)
        assertTrue("IdleEnd 不许写盘", "File(" !in core && "SharedPreferences" !in core)
        val watch = read("core/src/main/java/com/beichen/polaris/core/agent/IdleWatch.kt")
        assertTrue("IdleWatch 不许写盘", "File(" !in watch && "SharedPreferences" !in watch)
        assertTrue("IdleWatch 不许引 Android", "import android" !in watch && "import androidx" !in watch)
        val catalog = read("core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt")
        assertTrue("空闲自动结束是界面/运行机制，不该变成新工具", "idle_end" !in catalog.lowercase())
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 要登记 IdleWatch", "name = \"IdleWatch\"" in graph)
        assertTrue("登记要带 reset 钩子", "reset = { IdleWatch.reset() }" in graph)
    }

    println("\nIDLE-WATCH: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
