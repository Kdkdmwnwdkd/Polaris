/**
 * §11.17.4 (1) harness：屏幕四周亮一圈光带（RunningHalo 纯口径 + 绘制层/组装根接线）。
 *
 * 编译闭包只有 RunningHalo（零 Android、零依赖、零 import）——谁往里塞依赖这个 runner 会先编译失败。
 * 单测钉口径；这里钉**行为边界与「代码在、接线不在」**：
 *  - 行为：三态判定（没在跑不亮 / 等用户常亮 / 在跑呼吸）/ 常量口径 / OFF 恒 0 与 WAITING 不呼吸 /
 *    三角波五个相位 / 周期重复·对称·负耗时归零·全周期有界；
 *  - 接线（读源码）：组件 OFF 早退、只有 RUNNING 跑帧循环、alpha 必须走 alphaAt；Canvas 四边各两层
 *    且不挂任何手势；AppScaffold 五态进 modeOf、光带挂在 BoxWithConstraints 内 BackHandler 之前；
 *    core 零 Android 零依赖零 import、不落盘、不加工具、不登记单例。
 */
import com.beichen.polaris.core.agent.RunningHalo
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

private fun assertNear(msg: String, expected: Float, actual: Float, eps: Float = 1e-4f) {
    if (kotlin.math.abs(expected - actual) > eps) throw AssertionError("$msg：期望 $expected，实际 $actual")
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

    check("H-01 三态判定：没在跑一律 OFF、在跑等用户 WAITING、在跑且没人等 RUNNING") {
        assertEquals("没在跑也没有等待：不亮", RunningHalo.Mode.OFF, RunningHalo.modeOf(false, false))
        assertEquals("没在跑（即使等待标记残留）：仍然不亮", RunningHalo.Mode.OFF, RunningHalo.modeOf(false, true))
        assertEquals("在跑、没人等：呼吸", RunningHalo.Mode.RUNNING, RunningHalo.modeOf(true, false))
        assertEquals("在跑、挂着等待卡：常亮", RunningHalo.Mode.WAITING, RunningHalo.modeOf(true, true))
    }

    check("H-02 常量口径：周期 1.6 秒、谷峰不透明度、边带厚度、外晕比例") {
        assertEquals("呼吸周期必须是 1600 毫秒", 1_600L, RunningHalo.PERIOD_MS)
        assertNear("谷值不透明度 0.28", 0.28f, RunningHalo.MIN_ALPHA)
        assertNear("峰值不透明度 0.78", 0.78f, RunningHalo.MAX_ALPHA)
        assertNear("贴边实带 3dp", 3f, RunningHalo.EDGE_DP)
        assertNear("外晕 12dp", 12f, RunningHalo.GLOW_DP)
        assertNear("外晕接边处是实带的 35%", 0.35f, RunningHalo.GLOW_ALPHA_RATIO)
    }

    check("H-03 OFF 恒为 0，WAITING 恒为谷值且不随耗时呼吸") {
        for (t in listOf(0L, 1L, 400L, 800L, 1_600L, 99_999L)) {
            assertNear("OFF 在 ${t}ms 必须为 0", 0f, RunningHalo.alphaAt(RunningHalo.Mode.OFF, t), 0f)
            assertNear("WAITING 在 ${t}ms 必须恒为谷值（不呼吸）", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.WAITING, t), 0f)
        }
    }

    check("H-04 RUNNING 三角波：0 谷、四分之一中点、半周期峰、四分之三中点、整周期回谷") {
        assertNear("0ms 在谷值", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 0L))
        assertNear("400ms 升到中点", 0.53f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 400L))
        assertNear("800ms 到峰值", 0.78f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 800L))
        assertNear("1200ms 回落到中点", 0.53f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_200L))
        assertNear("1600ms 回到谷值", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_600L))
    }

    check("H-05 周期重复、升降沿对称、负耗时按 0、全周期有界且两端真的走到") {
        for (t in listOf(0L, 123L, 400L, 799L, 1_234L)) {
            assertNear(
                "${t}ms 与 ${t + 1_600}ms 必须在同一相位",
                RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, t),
                RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, t + RunningHalo.PERIOD_MS),
                1e-6f
            )
        }
        assertNear(
            "上升沿与下降沿对称",
            RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 300L),
            RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_300L)
        )
        assertTrue(
            "1234ms 不能塌成谷值（否则相位没在循环，只是常量）",
            RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_234L) > 0.28f
        )
        assertNear("负耗时按谷值", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, -500L))
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        var t = 0L
        while (t <= 3_200L) {
            val a = RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, t)
            assertTrue("${t}ms 的 alpha=$a 越出 [0.28, 0.78]", a >= 0.28f && a <= 0.78f)
            if (a < lo) lo = a
            if (a > hi) hi = a
            t += 25L
        }
        assertNear("谷值必须真的到过", 0.28f, lo)
        assertNear("峰值必须真的到过", 0.78f, hi)
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线（读源码） ---")

    check("H-06 core 纯规则：零 Android 零依赖零 import、无状态、不落盘、不加工具、不登记单例") {
        val core = read("core/src/main/java/com/beichen/polaris/core/agent/RunningHalo.kt")
        assertTrue("RunningHalo 不许引 android", "import android" !in core)
        assertTrue("RunningHalo 不许引 androidx", "import androidx" !in core)
        assertTrue("RunningHalo 必须零 import（独立可编译）", "import " !in core)
        assertTrue("RunningHalo 不写盘", "File(" !in core && "SharedPreferences" !in core)
        assertTrue("RunningHalo 不碰协程/线程（纯函数 + 常量）", "delay(" !in core && "Thread" !in core && "Coroutine" !in core)
        val catalog = read("core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt")
        assertTrue("光带是界面机制，不该变成新工具", "halo" !in catalog.lowercase())
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("光带无单例状态，不该登记 AppGraph", "RunningHalo" !in graph)
    }

    check("H-07 组件呼吸契约：OFF 早退、只有 RUNNING 跑帧循环、alpha 必须走 RunningHalo.alphaAt") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/RunningHaloOverlay.kt")
        assertTrue("OFF 必须直接 return，不组合任何节点", "if (mode == RunningHalo.Mode.OFF) return" in ui)
        val runAt = ui.indexOf("val running = mode == RunningHalo.Mode.RUNNING")
        val guardAt = ui.indexOf("if (!running) return@LaunchedEffect")
        val frameAt = ui.indexOf("withFrameNanos { }")
        assertTrue("要判 running 才决定跑不跑帧循环", runAt >= 0)
        assertTrue("WAITING 不跑帧回调（省电且不呼吸）", guardAt > runAt)
        assertTrue("呼吸用逐帧推进而不是固定 sleep", frameAt > guardAt && "delay(" !in ui)
        assertTrue("每帧耗时来自 System.nanoTime 起表", "System.nanoTime()" in ui)
        val alphaAt = ui.indexOf("val alpha = RunningHalo.alphaAt(mode,")
        val canvasAt = ui.indexOf("Canvas(")
        assertTrue("alpha 必须走 RunningHalo.alphaAt(mode, …) 而不是自己算波形", alphaAt >= 0)
        assertTrue("alphaAt 的结果要在 Canvas 之前算好", canvasAt > alphaAt)
        assertTrue("外晕比例必须来自 GLOW_ALPHA_RATIO（不写死数字）", "RunningHalo.GLOW_ALPHA_RATIO" in ui)
        assertTrue("不重画时 WAITING 传 0L（alphaAt 对 WAITING 本来也忽略耗时）", "if (running) elapsedMs else 0L" in ui)
    }

    check("H-08 组件绘制契约：全屏 Canvas、四边各两层（共 8 个 drawRect）、不挂手势、不持 ViewModel") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/RunningHaloOverlay.kt")
        assertTrue("Canvas 必须铺满全屏", "Canvas(Modifier.fillMaxSize())" in ui)
        assertEquals("四条边 ×（外晕 + 实带）= 8 个 drawRect", 8, countOf(ui, "drawRect("))
        assertEquals("顶/底各两层 = 4 个纵向渐变", 4, countOf(ui, "Brush.verticalGradient("))
        assertEquals("左/右各两层 = 4 个横向渐变", 4, countOf(ui, "Brush.horizontalGradient("))
        assertTrue("光带只是提示，不许拦触摸", "pointerInput" !in ui && "clickable" !in ui && "pointerInteropFilter" !in ui)
        assertTrue("组件不持 ChatViewModel（R14 窄接口）", "ChatViewModel" !in ui && "vm." !in ui)
        assertTrue("组件签名只接 RunningHalo.Mode", "internal fun RunningHaloOverlay(mode: RunningHalo.Mode)" in ui)
        assertTrue("实带、外晕、渐隐都从同一个底色派生", "base.copy(alpha = alpha)" in ui && "base.copy(alpha = alpha * RunningHalo.GLOW_ALPHA_RATIO)" in ui)
        assertTrue("渐隐色用同色零 alpha（clear）而不是 Color.Transparent", "base.copy(alpha = 0f)" in ui)
    }

    check("H-09 组装根接线：五态进 modeOf、RunningHaloOverlay 挂在 BoxWithConstraints 内 BackHandler 之前") {
        val app = read("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
        assertTrue("要引入 RunningHalo", "import com.beichen.polaris.core.agent.RunningHalo" in app)
        assertTrue("读运行态", "vm.isRunning.collectAsStateWithLifecycle()" in app)
        assertTrue("读审批待定", "vm.pendingApproval.collectAsStateWithLifecycle()" in app)
        assertTrue("读提问待定", "vm.askUserPending.collectAsStateWithLifecycle()" in app)
        assertTrue("读计划待定", "vm.planPending.collectAsStateWithLifecycle()" in app)
        assertTrue("读接力待定", "vm.relayPending.collectAsStateWithLifecycle()" in app)
        val waitAt = app.indexOf("val haloWaiting = ")
        assertTrue("等用户判定要单独成行（光带与进度通知共用）", waitAt >= 0)
        val waitLine = app.substring(waitAt, app.indexOf("\n", waitAt))
        assertTrue("审批卡挂着要算等用户", "haloApproval != null" in waitLine)
        assertTrue("提问卡挂着要算等用户", "haloAsk != null" in waitLine)
        assertTrue("计划卡挂着要算等用户", "haloPlan != null" in waitLine)
        assertTrue("接力卡挂着要算等用户", "haloRelay != null" in waitLine)
        val modeAt = app.indexOf("val haloMode = RunningHalo.modeOf(haloRunning, haloWaiting)")
        assertTrue("要经 RunningHalo.modeOf 算三态（第一参运行态、第二参等用户）", modeAt >= 0)
        val boxAt = app.indexOf("BoxWithConstraints(")
        val haloAt = app.indexOf("        RunningHaloOverlay(haloMode)")
        val backAt = app.indexOf("        BackHandler {")
        assertTrue("要找得到 BoxWithConstraints 根", boxAt >= 0)
        assertTrue("要挂 RunningHaloOverlay(haloMode)", haloAt > boxAt)
        assertTrue("光带在根容器里、BackHandler 之前（不依赖返回键顺序）", backAt > haloAt)
        assertEquals("全文件只挂一次光带", 1, countOf(app, "RunningHaloOverlay("))
    }

    check("H-10 边界：只在应用界面内画（不碰系统窗口/服务/通知）、不落盘、不新增单例") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/RunningHaloOverlay.kt")
        assertTrue("组件不写盘", "File(" !in ui && "SharedPreferences" !in ui)
        assertTrue("不做悬浮窗/系统窗口（只在应用界面内）", "SYSTEM_ALERT_WINDOW" !in ui && "WindowManager" !in ui && "addView(" !in ui && "Service" !in ui)
        assertTrue("不发通知、不走广播", "Notification" !in ui && "BroadcastReceiver" !in ui && "sendBroadcast" !in ui)
        assertTrue("组件本身不设单例/全局状态", "object RunningHaloOverlay" !in ui && "companion object" !in ui)
        assertTrue("AppGraph 未新增登记", "RunningHalo" !in read("app/src/main/java/com/beichen/polaris/AppGraph.kt"))
    }

    println("\nRUNNING-HALO: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
