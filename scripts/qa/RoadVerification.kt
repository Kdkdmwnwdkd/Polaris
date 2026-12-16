/**
 * 「路口预警」harness（§11.19.2 ①，纯 JVM）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、接线不在」：
 *  - 写：同一步三个回合失败 → 第四次 advance 有预警 → 挂在工具结果第一行 → 模型与用户同看；
 *  - 读：不到门槛 / 闸门拒绝 / 换应用 / 换步号都不提醒；
 *  - 边界：只记不拦（不碰审批/执行判定）、core 零 Android、单例落盘清空不复活。
 */
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.agent.Road
import com.beichen.polaris.core.agent.RoadBook
import com.beichen.polaris.core.agent.RoadHook
import com.beichen.polaris.road.RoadStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

private fun assertNotNull(msg: String, value: Any?) {
    if (value == null) throw AssertionError("$msg：期望非 null，实际 null（null）")
}

private fun assertNull(msg: String, value: Any?) {
    if (value != null) throw AssertionError("$msg：期望 null，实际 $value")
}

private fun tmpDir(name: String): File =
    File(System.getProperty("java.io.tmpdir"), "qa-road-$name-${System.nanoTime()}").apply { mkdirs() }

private fun read(path: String): String = File(path).readText()

private const val PKG = "com.tencent.mm"
private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

private fun args(text: String): JsonObject =
    JsonObject(mapOf("text" to JsonPrimitive(text)))

private fun call(name: String = "ui_tap", text: String = "确认"): ToolCall =
    ToolCall("c1", name, args(text))

private fun msg(ok: Boolean, content: String = "没找到那个按钮"): ToolMessage =
    ToolMessage("c1", "ui_tap", args("确认"), content, isError = !ok)

fun main() {
    val now = 10 * DAY

    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("R-01 同一步三个不同回合失败后，第四次到达门槛；同回合重试不重复计") {
        val b = RoadBook(File(tmpDir("r01"), "roads.json")) { now }
        b.record("t1", "refund", PKG, 3, "ui_tap", "click_not_found", at = now)
        b.record("t1", "refund", PKG, 3, "ui_tap", "click_not_found", at = now + 1)
        assertEquals("同回合只算一个", 1, b.snapshot(now + 2).single().turns)
        assertEquals("未到门槛不提醒", "", RoadHook.advice(b, "refund", PKG, 3))
        b.record("t2", "refund", PKG, 3, "ui_tap", "click_not_found", at = now + 2)
        assertEquals("两个回合仍不提醒", "", RoadHook.advice(b, "refund", PKG, 3))
        b.record("t3", "refund", PKG, 3, "ui_tap", "click_not_found", at = now + 3)
        val line = RoadHook.advice(b, "refund", PKG, 3)
        assertTrue("三个回合应提醒：$line", line.startsWith(RoadHook.PREFIX))
        assertTrue("应说清哪步：$line", "第 4 步" in line)
        assertTrue("应说清几次：$line", "3 个回合" in line)
        assertTrue("必须写明只提醒：$line", "只提醒，不拦你" in line)
    }

    check("R-02 闸门类失败不算路不通：审批拒绝 / 环境未就绪记不进去") {
        val b = RoadBook(File(tmpDir("r02"), "roads.json")) { now }
        for (i in 1..4) {
            assertNull("审批拒绝不记", b.record("t$i", "refund", PKG, 1, "ui_tap", "approval_denied", at = now))
            assertNull("环境未就绪不记", b.record("t$i", "refund", PKG, 1, "ui_tap", "service_not_ready", at = now))
        }
        assertEquals("一条都不该有", 0, b.size())
        b.record("t1", "refund", PKG, 1, "ui_tap", "exception", at = now)
        assertNotNull("执行异常才算", b.record("t2", "refund", PKG, 1, "ui_tap", "exception", at = now))
    }

    check("R-03 接缝：失败自动记进账簿，预警只挂在第一条结果前面且不改错误标记") {
        val b = RoadBook(File(tmpDir("r03"), "roads.json")) { now }
        for (i in 1..3) {
            RoadHook.after(b, msg(ok = false), "", "click_not_found", "refund", PKG, 3, "old$i", call())
        }
        assertEquals("应记成三个回合", 3, b.warn("refund", PKG, 3, now)!!.turns)
        val advice = RoadHook.advice(b, "refund", PKG, 3)
        val out = RoadHook.after(b, msg(ok = false, "没找到那个按钮"), advice, "click_not_found", "refund", PKG, 3, "t4", call())
        assertTrue("应挂预警在最前", out.content.startsWith(RoadHook.PREFIX))
        assertTrue("原结果正文不能丢", "没找到那个按钮" in out.content)
        assertTrue("仍是错误消息", out.isError)
        assertEquals("调用 id 不能变", "c1", out.id)
        assertTrue("判据识别已挂", RoadHook.hasAdvice(out))
        assertEquals("这一回合的失败也记进去", 4, b.warn("refund", PKG, 3, now)!!.turns)
        val second = RoadHook.after(b, msg(ok = false, "第二个工具"), "", "click_not_found", "refund", PKG, 3, "t4", call())
        assertEquals("非第一条不挂预警", "第二个工具", second.content)
    }

    check("R-04 没书或没任务类时原样返回，不记不报") {
        val b = RoadBook(File(tmpDir("r04"), "roads.json")) { now }
        for (i in 1..3) b.record("t$i", "refund", PKG, 3, "ui_tap", "click_not_found", at = now)
        val m = msg(ok = false)
        assertEquals("无书不挂", m, RoadHook.after(null, m, "x", "exception", "refund", PKG, 3, "t9", call()))
        assertEquals("无任务类不查", "", RoadHook.advice(b, "", PKG, 3))
        assertEquals("未知任务类不查", "", RoadHook.advice(b, "chat", PKG, 3))
        assertEquals("换应用不查", "", RoadHook.advice(b, "refund", "com.eg.android.AlipayGphone", 3))
        assertEquals("换步号不查", "", RoadHook.advice(b, "refund", PKG, 4))
        val out = RoadHook.after(b, m, "手工一句话", "exception", "", PKG, 3, "t9", call())
        assertTrue("没有任务类时只挂提醒不记账", out.content.startsWith("手工一句话"))
    }

    check("R-05 落盘、坏文件回退、清空后重开不复活") {
        val f = File(tmpDir("r05"), "roads.json")
        val b = RoadBook(f) { now }
        for (i in 1..3) b.record("t$i", "pay", PKG, 0, "ui_tap", "exception", at = now + i)
        val reopened = RoadBook(f) { now }
        assertEquals("重开还在", 3, reopened.warn("pay", PKG, 0, now + 10)!!.turns)
        f.writeText("{ 坏 JSON")
        val fallback = RoadBook(f) { now }
        assertTrue("应回退 .bak", fallback.size() == 1)
        fallback.clear()
        assertEquals("清空后重开为空", 0, RoadBook(f) { now }.size())
    }

    check("R-06 任务类：本轮优先，短句「继续」沿用最近两条用户消息") {
        assertEquals("退款", "refund", Road.taskOf("把这单退掉", emptyList()))
        assertEquals("继续沿用", "refund", Road.taskOf("继续", listOf("帮我退款")))
        assertEquals("判不出不猜", "", Road.taskOf("继续", listOf("今天天气不错", "嗯")))
    }

    check("R-07 过期不再提醒、时钟回拨不改旧") {
        val b = RoadBook(File(tmpDir("r07"), "roads.json")) { now }
        for (i in 1..3) b.record("t$i", "delete", PKG, 2, "ui_tap", "exception", at = now)
        assertTrue("到期前一天仍提醒", RoadHook.advice(b, "delete", PKG, 2).isNotEmpty())
        assertTrue("时钟回拨仍提醒", b.warn("delete", PKG, 2, now - 5 * DAY) != null)
        val later = RoadBook(File(tmpDir("r07b"), "roads.json")) { now + Road.KEEP_MS + 1 }
        for (i in 1..3) later.record("t$i", "delete", PKG, 2, "ui_tap", "exception", at = now - Road.KEEP_MS - 10)
        assertEquals("过期不提醒", "", RoadHook.advice(later, "delete", PKG, 2))
    }

    check("R-08 单例接线：同目录同一账本、写 road/roads.json、清空后重开不复活") {
        val d = tmpDir("r08")
        val s1 = RoadStore.of(d)
        assertTrue("同一目录应同一个实例", s1 === RoadStore.of(d))
        for (i in 1..3) s1.record("t$i", "refund", PKG, 1, "ui_tap", "exception", at = now + i)
        assertTrue("文件应在 road/roads.json", File(d, "road/roads.json").exists())
        RoadStore.reset()
        val s2 = RoadStore.of(d)
        assertNotNull("重开应查得到", s2.warn("refund", PKG, 1, now + 20))
        s2.clear()
        RoadStore.reset()
        assertEquals("清掉后重开为空", 0, RoadStore.of(d).size())
    }

    // ---------------------------------------------------------------- 接线（源码）
    println("\n--- 接线（源码）---")
    fun has(path: String, needle: String): Boolean = needle in read(path)
    val loop = "core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt"
    val hook = "core/src/main/java/com/beichen/polaris/core/agent/RoadHook.kt"
    val road = "core/src/main/java/com/beichen/polaris/core/agent/Road.kt"
    val factory = "core/src/main/java/com/beichen/polaris/core/runtime/AgentLoopFactory.kt"
    val vm = "app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"
    val graph = "app/src/main/java/com/beichen/polaris/AppGraph.kt"
    val page = "app/src/main/java/com/beichen/polaris/ui/NotDoneScreen.kt"

    check("L-01 主循环：任务类从用户输入判、回合令牌按回合生成、预警按步查") {
        val l = read(loop)
        assertTrue("构造函数缺 road 参数", "private val road: RoadBook? = null" in l)
        assertTrue("缺任务类提取", "Road.taskOf(userInput" in l)
        assertTrue("缺按步查预警", "RoadHook.advice(road, roadTask, foregroundPackage(), step)" in l)
        assertTrue("缺结果挂载与记账", "RoadHook.after(road, outcome.message, roadAdvice, outcome.code, roadTask, roadPkg, step, roadTurn, call)" in l)
        assertTrue("前台包名应在调用发起时取", "val roadPkg = foregroundPackage()" in l)
        assertTrue("同回合令牌应是每回合新生成", "java.util.UUID.randomUUID()" in l)
    }

    check("L-02 工厂与对话页把单例接进 loop；AppGraph 登记单例") {
        val f = read(factory)
        assertTrue("工厂缺 road 参数", "road: com.beichen.polaris.core.agent.RoadBook? = null" in f)
        assertTrue("工厂没往下传", "notDone = notDone,\n            road = road," in f)
        assertTrue("对话页没接单例", "road = com.beichen.polaris.road.RoadStore.of(app.filesDir)" in read(vm))
        val g = read(graph)
        assertTrue("AppGraph 缺 RoadStore", "name = \"RoadStore\"" in g && "reset = { RoadStore.reset() }" in g)
        assertTrue("AppGraph 缺 import", "import com.beichen.polaris.road.RoadStore" in g)
    }

    check("L-03 页面能看能清（走单例），且说明只提醒不拦") {
        val p = read(page)
        assertTrue("页面缺单例读取", "RoadStore.of(ctx.filesDir)" in p)
        assertTrue("页面缺清空", "roadsBook.clear()" in p && "清掉这些路线" in p)
        assertTrue("页面缺人话列表", "Road.describe(note, now)" in p)
        assertTrue("页面应说明只提醒不拦", "只提醒，不拦" in p)
    }

    check("L-04 只提醒不拦截：Road / RoadHook 不出现审批与守卫判定词") {
        for ((path, src) in listOf("Road.kt" to read(road), "RoadHook.kt" to read(hook))) {
            for (banned in listOf("ApprovalTier", "shouldSkipDialog", "Consent.Decision", "GuardDecision", "GuardVerdict", "ToolApproval")) {
                assertTrue("$path 只提醒不拦截，不应出现 $banned", banned !in src)
            }
            assertTrue("$path 不能引 Android", "import android" !in src && "import androidx" !in src)
        }
    }

    check("L-05 预警文案唯一前缀：Road 与 RoadHook 同源") {
        assertTrue("Road.advice 应以固定前缀开头", "⚠️ 路口预警：" in read(road))
        assertTrue("RoadHook.PREFIX 应同句", "const val PREFIX: String = \"⚠️ 路口预警：\"" in read(hook))
        assertTrue("Road.advice 应写明只提醒不拦", "只提醒，不拦你" in read(road))
    }

    check("L-06 单例只缓存不删文件，路径固定 road/roads.json") {
        val store = read("app/src/main/java/com/beichen/polaris/road/RoadStore.kt")
        assertTrue("缺缓存", "cached" in store && "@Volatile" in store)
        assertTrue("路径应固定", "File(filesDir, \"road\")" in store && "\"roads.json\"" in store)
        assertTrue("reset 只丢缓存", "cached = null" in store && "delete" !in store)
    }

    println("\nRESULT PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
