/**
 * §11.17.4 (2) harness：按住一秒才停止（HoldStop + ChatStopButton 接线）。
 *
 * 单测钉纯判定的口径；这里钉**组件行为与「代码在、接线不在」**：
 *  - 行为：整 1 秒阈值（差 1ms 不算）/ 进度 0..1 与封顶、负耗时归零 / 画圈 0..360 /
 *    短按提示说清「按住 1 秒」「松手取消」；
 *  - 接线（读源码）：HoldStopButton 用 detectTapGestures + tryAwaitRelease，松手取消计时、
 *    满一秒才调 currentOnClick、按住时 drawArc 画整圈与进度弧、短按只 Toast 提示不动作、
 *    rememberUpdatedState + pointerInput(Unit) 防重组打断、ChatScreen 改用新组件且旧内联已删、
 *    HoldStop 零 Android 零依赖零 import、不加工具、不落盘。
 */
import com.beichen.polaris.core.agent.HoldStop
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
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("H-01 阈值整整 1 秒：999ms 不算、1000ms 才算、负耗时不算") {
        assertEquals("按住阈值必须是整整 1000ms", 1000L, HoldStop.HOLD_MS)
        assertTrue("999ms 不该完成", !HoldStop.completed(999L))
        assertTrue("1000ms 必须完成", HoldStop.completed(1000L))
        assertTrue("1500ms 已完成", HoldStop.completed(1500L))
        assertTrue("负耗时绝不能算按满", !HoldStop.completed(-5L))
        assertTrue("0ms 不该完成", !HoldStop.completed(0L))
    }

    check("H-02 进度 0..1 与画圈：负值归零、封顶 1、半秒半圈、到点整圈") {
        assertEquals(0f, HoldStop.progress(-1L))
        assertEquals(0f, HoldStop.progress(0L))
        assertEquals(0.25f, HoldStop.progress(250L))
        assertEquals(0.5f, HoldStop.progress(500L))
        assertEquals(1f, HoldStop.progress(1500L))
        assertEquals(360f, HoldStop.RING_DEGREES)
        assertEquals(180f, HoldStop.sweepDegrees(500L))
        assertEquals(360f, HoldStop.sweepDegrees(1000L))
        assertEquals(360f, HoldStop.sweepDegrees(9_999L))
        assertEquals(0f, HoldStop.sweepDegrees(-250L))
    }

    check("H-03 短按提示：写清按住 1 秒、松手取消，不冒充已停止") {
        val hint = HoldStop.hint()
        assertTrue("缺「按住 1 秒」：$hint", "按住 1 秒" in hint)
        assertTrue("缺「松手取消」：$hint", "松手取消" in hint)
        assertTrue("短按没停，不能说已停止：$hint", "已停止" !in hint)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("H-04 组件手势：detectTapGestures + tryAwaitRelease，松手取消计时") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/HoldStopButton.kt")
        assertTrue("要用 pointerInput 识别按压", "pointerInput(Unit)" in ui)
        assertTrue("要用 detectTapGestures(onPress=…)", "detectTapGestures(" in ui)
        assertTrue("要等松手事件", "tryAwaitRelease()" in ui)
        val releaseAt = ui.indexOf("tryAwaitRelease()")
        val cancelAt = ui.indexOf("job.cancel()")
        val resetAt = ui.indexOf("heldMs = 0L", releaseAt)
        assertTrue("松手后必须取消计时器", releaseAt in 1 until cancelAt)
        assertTrue("松手后进度必须归零", cancelAt in 1 until resetAt)
        assertEquals("取消计时器只能有一处", 1, countOf(ui, "job.cancel()"))
    }

    check("H-05 满一秒才触发停止：currentOnClick 只在 completed 分支里调用一次") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/HoldStopButton.kt")
        val compAt = ui.indexOf("if (HoldStop.completed(elapsed))")
        val fireAt = ui.indexOf("currentOnClick()")
        val loopSetAt = ui.indexOf("heldMs = elapsed")
        assertTrue("必须有 completed(elapsed) 判定", compAt >= 0)
        assertTrue("currentOnClick 必须在 completed 分支之后", fireAt > compAt)
        assertTrue("进度更新在 completed 判定之后（未满才记进度）", loopSetAt > compAt)
        assertEquals("停止回调只能有一个触发点", 1, countOf(ui, "currentOnClick()"))
        assertTrue("停止键不再用 clickable 点一下就停", ".clickable(" !in ui)
        assertTrue("计时要按约 16ms 一帧推进", "while (isActive)" in ui && "delay(16)" in ui)
    }

    check("H-06 按住时画圈：轨道整圈 + 进度弧按 sweptDegrees，且只在按住时出现") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/HoldStopButton.kt")
        assertTrue("按住状态要进入画圈分支", "if (heldMs > 0L) {" in ui)
        assertTrue("要有 Canvas 画圈", "Canvas(Modifier.fillMaxSize())" in ui)
        assertEquals("要画两条弧（轨道 + 进度）", 2, countOf(ui, "drawArc("))
        assertTrue("进度弧角度必须走 HoldStop.sweepDegrees", "sweepAngle = HoldStop.sweepDegrees(heldMs)" in ui)
        assertTrue("画圈弧度常量与判定同源", "sweepAngle = HoldStop.RING_DEGREES" in ui)
        assertTrue("弧从正上方开始", countOf(ui, "startAngle = -90f") == 2)
        assertTrue("进度弧用圆头", "StrokeCap.Round" in ui)
        assertTrue("未满一秒时触发完要清进度，别挂在屏上", "fired = true" in ui && countOf(ui, "heldMs = 0L") >= 2)
    }

    check("H-07 短按只提示不动作：未按满走 !fired 分支，Toast 用 HoldStop.hint") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/HoldStopButton.kt")
        val hintAt = ui.indexOf("if (!fired)")
        assertTrue("松手后要判断是否已触发", hintAt >= 0)
        val toastAt = ui.indexOf("Toast.makeText(context, HoldStop.hint(), Toast.LENGTH_SHORT).show()", hintAt)
        assertTrue("未触发才弹提示，且文案取自 HoldStop.hint()", toastAt > hintAt)
        val tail = ui.substring(hintAt)
        assertTrue("提示分支里不得再调停止回调", "currentOnClick()" !in tail)
        assertTrue("提示走 Toast（用户看得见的反馈）", "Toast.makeText(" in ui)
    }

    check("H-08 防重组打断按住：rememberUpdatedState 取最新回调 + pointerInput(Unit)") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/HoldStopButton.kt")
        assertTrue("要用 rememberUpdatedState(onClick) 捕获最新回调", "rememberUpdatedState(onClick)" in ui)
        assertTrue("pointerInput 的 key 必须是 Unit，不能挂 onClick", "pointerInput(Unit)" in ui)
        assertTrue("不能把 onClick 当 pointerInput key（流式更新会打断按住）", "pointerInput(onClick)" !in ui)
        assertEquals("按压手势只该挂一处", 1, countOf(ui, "pointerInput("))
        assertTrue("回调更新后要调用 currentOnClick()", "currentOnClick()" in ui)
    }

    check("H-09 ChatScreen 接线：改用新组件，旧内联停止按钮已移走") {
        val screen = read("app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt")
        val ui = read("app/src/main/java/com/beichen/polaris/ui/HoldStopButton.kt")
        assertTrue("ChatScreen 运行中仍在用停止键", "ChatStopButton(onClick = onStop)" in screen)
        assertTrue("ChatScreen 不该再内联旧停止按钮（两份会分叉）", "private fun ChatStopButton" !in screen)
        assertTrue("ChatScreen 不该再直接引用旧停止图标（已搬到组件）", "Icons.Filled.Stop" !in screen)
        assertTrue("新组件文件里要有 ChatStopButton 定义", "internal fun ChatStopButton(onClick: () -> Unit)" in ui)
        assertTrue("停止键可访问文案要说清按住 1 秒", "contentDescription = \"停止（按住 1 秒）\"" in ui)
    }

    check("H-10 边界：HoldStop 零 Android / 零依赖 / 零 import、不落盘、不加工具") {
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/HoldStop.kt")
        assertTrue("HoldStop 不许引 android", "import android" !in core)
        assertTrue("HoldStop 不许引 androidx", "import androidx" !in core)
        assertTrue("HoldStop 必须零 import（独立可编译）", "import " !in core)
        assertTrue("HoldStop 不许写盘", "File(" !in core && "SharedPreferences" !in core)
        val catalog = read("core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt")
        assertTrue("按住停止是界面手势，不该变成新工具", "hold_stop" !in catalog.lowercase())
    }

    println("\nHOLD-STOP: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
