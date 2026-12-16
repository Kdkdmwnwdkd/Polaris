/**
 * 「标注入库」harness（§11.19.2 ③，纯 JVM）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、入口不在」：
 *  - 用户在过程流点一步 → 键 → 账本 → 审批卡那一行 → 记忆库的负知识；
 *  - 接线：过程流聚合有没有算键、展开详情里有没有入口、点下去是不是走
 *    ViewModel 的 markStep、审批卡是不是合成两份提醒；
 *  - 边界：标注只提醒不拦截（不碰审批判定）、core 零 Android。
 */
import com.beichen.polaris.core.agent.StepMark
import com.beichen.polaris.core.agent.StepMarkBook
import com.beichen.polaris.memory.MemoryStore
import com.beichen.polaris.stepmark.StepMarkStore
import com.beichen.polaris.ui.StepMarkActions
import com.beichen.polaris.ui.StepMarkCard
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

private fun assertNotNull(value: Any?) {
    if (value == null) throw AssertionError("期望非 null，实际 null")
}

private fun assertNotNull(msg: String, value: Any?) {
    if (value == null) throw AssertionError("$msg：期望非 null，实际 null")
}

private fun tmpDir(name: String): File =
    File(System.getProperty("java.io.tmpdir"), "qa-stepmark-$name-${System.nanoTime()}").apply { mkdirs() }

private fun read(path: String): String = File(path).readText()

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

fun main() {
    println("=== §11.19.2 ③ 标注入库（StepMark）===")
    val now = System.currentTimeMillis()

    // ---------------------------------------------------------------- 链路
    check("S-01 步骤键复用坑图口径：抹数字变量、坐标按网格；坏参数返回 null") {
        assertEquals("ui_tap#确认", StepMark.keyOf("ui_tap", """{"text":"确认"}"""))
        assertEquals("ui_tap#订单 #", StepMark.keyOf("ui_tap", """{"text":"订单 20261127001"}"""))
        assertEquals("ui_tap#@500,1200", StepMark.keyOf("ui_tap", """{"x":540,"y":1200}"""))
        assertEquals(null, StepMark.keyOf("ui_tap", "{坏了"))
        val hint = StepMark.hintOf(
            com.beichen.polaris.core.agent.StepMarkNote(key = "ui_tap#确认", hits = 1, lastAt = now - HOUR),
            now
        )
        assertTrue("提醒应说标过什么：$hint", StepMark.NOTE in hint)
        assertTrue("提醒必须声明仍由用户决定：$hint", "仍由你决定" in hint)
    }

    check("S-02 标一步落盘并累加次数，重开还在") {
        val d = tmpDir("s02")
        val key = "ui_tap#确认"
        assertTrue("应记下", StepMarkActions.mark(d, key, MemoryStore(File(d, "memory"))))
        assertTrue("应落盘", File(d, "stepmark/marks.json").exists())
        assertTrue("再标一次应记下", StepMarkActions.mark(d, key, MemoryStore(File(d, "memory"))))
        StepMarkStore.reset()
        val note = StepMarkStore.of(d).latestAt(key)
        assertNotNull(note)
        assertEquals("次数应累加", 2, note!!.hits)
    }

    check("S-03 第一次标注写成负知识记忆，重复标同一步不再写") {
        val d = tmpDir("s03")
        val memory = MemoryStore(File(d, "memory"))
        StepMarkActions.mark(d, "ui_tap#确认", memory)
        val first = memory.activeContents().filter { "不该这么做" in it }
        assertEquals("应写一条负知识", 1, first.size)
        assertTrue("负知识应带动作与工具：${first.first()}", "点了「确认」" in first.first() && "ui_tap" in first.first())
        StepMarkActions.mark(d, "ui_tap#确认", memory)
        val again = memory.activeContents().filter { "不该这么做" in it }
        assertEquals("重复标只累加次数", 1, again.size)
    }

    check("S-04 审批卡那一行：没标过为空，标过带提醒且仍由用户决定") {
        val d = tmpDir("s04")
        val args = JsonObject(mapOf("text" to JsonPrimitive("确认")))
        assertEquals("", StepMarkCard.lineFor(d, "ui_tap", args))
        StepMarkActions.mark(d, StepMark.keyOf("ui_tap", args.toString())!!, MemoryStore(File(d, "memory")))
        val line = StepMarkCard.lineFor(d, "ui_tap", args)
        assertTrue("应带标注提醒：$line", StepMark.NOTE in line)
        assertTrue("应声明仍由用户决定：$line", "仍由你决定" in line)
    }

    check("S-05 超过 90 天过期、上限 200 淘汰次数少且最久没出现的") {
        val f = File(tmpDir("s05"), "marks.json")
        val t = 100 * DAY
        val book = StepMarkBook(f, now = { t })
        book.record("ui_tap#老", at = t)
        assertNotNull("回拨不误判过期", book.latestAt("ui_tap#老", at = t - DAY))
        assertEquals("过期应查不到", null, book.latestAt("ui_tap#老", at = t + 90 * DAY + 1))

        val book2 = StepMarkBook(File(tmpDir("s05b"), "marks.json"), now = { t })
        repeat(5) { book2.record("ui_tap#常标", at = t + it) }
        book2.record("ui_tap#冷门", at = t + 10)
        for (i in 2 until StepMark.MAX_MARKS) book2.record("ui_tap#k$i", at = t + 20 + i)
        book2.record("ui_tap#新来的", at = t + 1000)
        assertEquals("上限应生效", StepMark.MAX_MARKS, book2.size())
        assertEquals("冷门的被淘汰", null, book2.latestAt("ui_tap#冷门", at = t + 1000))
        assertNotNull("常标的留着", book2.latestAt("ui_tap#常标", at = t + 1000))
    }

    check("S-06 主文件写坏回退到 .bak，两个都坏当空表") {
        val f = File(tmpDir("s06"), "marks.json")
        val t = 10 * DAY
        val book = StepMarkBook(f, now = { t })
        book.record("ui_tap#确认", at = t)
        book.record("ui_tap#下一步", at = t + 1)
        assertTrue(".bak 应存在", File(f.path + ".bak").exists())
        f.writeText("{ 不是 JSON")
        val fallback = StepMarkBook(f, now = { t })
        assertEquals("坏主文件应回退到上一版", 1, fallback.size())
        File(f.path + ".bak").writeText("也不是")
        val empty = StepMarkBook(f, now = { t })
        assertEquals("两个都坏当空表", 0, empty.size())
    }

    check("S-07 非法键不写账本也不写记忆") {
        val d = tmpDir("s07")
        val memory = MemoryStore(File(d, "memory"))
        assertEquals("空键应拒", false, StepMarkActions.mark(d, "", memory))
        assertEquals("没有锚点符号的键应拒", false, StepMarkActions.mark(d, "ui_tap", memory))
        assertEquals(0, StepMarkStore.of(d).size())
        assertTrue("不应写记忆", memory.activeContents().none { "不该这么做" in it })
    }

    // ---------------------------------------------------------------- 接线（源码）
    println("\n--- 接线（源码）---")
    fun has(path: String, needle: String): Boolean = needle in read(path)
    val trace = "app/src/main/java/com/beichen/polaris/ui/TraceFlow.kt"
    val tool = "app/src/main/java/com/beichen/polaris/ui/ChatToolTrace.kt"
    val screen = "app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt"
    val contracts = "app/src/main/java/com/beichen/polaris/ui/contract/ChatContracts.kt"
    val vm = "app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"
    val actions = "app/src/main/java/com/beichen/polaris/ui/StepMarkActions.kt"
    val hints = "app/src/main/java/com/beichen/polaris/ui/ApprovalHints.kt"
    val page = "app/src/main/java/com/beichen/polaris/ui/NotDoneScreen.kt"
    val core = "core/src/main/java/com/beichen/polaris/core/agent/StepMark.kt"

    check("L-01 过程流聚合时给工具步骤算键，思考步骤没有键") {
        val t = read(trace)
        assertTrue("应调 StepMark.keyOf", "StepMark.keyOf(t.call.name, t.call.arguments.toString())" in t)
        assertTrue("TraceStep 应有 markKey 字段", "val markKey: String? = null" in t)
        // 键算在 toolStep 里（思考步骤走 thinkingStep，不带 markKey）
        val toolStep = t.substringAfter("private fun toolStep(").substringBefore("private fun summarizeCall")
        assertTrue("keyOf 应在 toolStep 里", "StepMark.keyOf(" in toolStep)
    }

    check("L-02 过程流展开有入口：非思考且键非空才显示，点了走回调并变「已记下」") {
        assertTrue("缺按钮文案", has(tool, "这步不该这么点"))
        assertTrue("缺思考步骤排除", has(tool, "if (!step.isThinking && key != null)"))
        assertTrue("点了应回调", has(tool, "onMark(key)"))
        assertTrue("应读单例判断是否已标", has(tool, "StepMarkStore.of(ctx.filesDir).latestAt(key) != null"))
        assertTrue("已标应显示已记下", has(tool, "已记下：不该这么点"))
    }

    check("L-03 对话页把回调接到 ViewModel 的 markStep") {
        assertTrue("MessageRow 缺 onMarkStep 参数", has(screen, "onMarkStep: (String) -> Unit = {}"))
        assertTrue("调用处没接 vm.markStep", has(screen, "onMarkStep = { vm.markStep(it) }"))
        assertTrue("ToolTraceRow 调用没透传", has(screen, "ToolTraceRow(it, traceLive, onMarkStep)"))
    }

    check("L-04 契约有 markStep，ViewModel 一处实现：写账本 + 写记忆库；审批卡走 ApprovalHints") {
        assertTrue("契约缺方法", has(contracts, "fun markStep(key: String)"))
        assertTrue(
            "实现没接上",
            has(vm, "override fun markStep(key: String) { StepMarkActions.mark(app.filesDir, key, memoryStore) }")
        )
        assertTrue("审批卡应走合成", has(vm, "ApprovalHints.lineFor(app.filesDir, toolName, args, fgPkg)"))
        val h = read(hints)
        assertTrue("合成应含没做那一行", "NotDoneCard.lineFor(filesDir, toolName, args, fgPkg)" in h)
        assertTrue("合成应含标注那一行", "StepMarkCard.lineFor(filesDir, toolName, args)" in h)
    }

    check("L-05 标注动作只写一次记忆（pinned 偏好），页面能看能清（走单例）") {
        val a = read(actions)
        assertTrue("应只在第一次写记忆", "if (note.hits == 1)" in a)
        assertTrue("记忆应钉住", "pinned = true" in a)
        assertTrue("记忆类型应为 preference", "kind = \"preference\"" in a)
        assertTrue("应写负知识文案", "StepMark.memoryContent(note)" in a)
        val p = read(page)
        assertTrue("页面应读标注单例", "StepMarkStore.of(ctx.filesDir)" in p)
        assertTrue("页面应能清标注", "marksBook.clear()" in p && "清掉这些标注" in p)
    }

    check("L-06 core 零 Android，且不碰任何审批/执行判定") {
        val c = read(core)
        assertTrue("core 不能引 Android", "import android" !in c && "import androidx" !in c)
        for (banned in listOf("ApprovalTier", "shouldSkipDialog", "Consent.Decision", "GuardDecision")) {
            assertTrue("只提醒不拦截，不应出现 $banned", banned !in c)
        }
        val a = read(actions)
        assertTrue("写入点也不该碰审批判定", "ApprovalTier" !in a && "shouldSkipDialog" !in a)
    }

    println("\nRESULT PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
