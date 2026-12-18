/**
 * §11.19.1 Action IR 第二格 harness（纯 JVM，不加载 Android）。
 *
 * 第二格要解决的事：负知识（坑图 / 标注 / 没做的事）里 `ui_tap` 只有一对坐标，
 * 于是锚点是「100px 网格」——换手机、换分辨率、页面改版就认不出来了。
 * 这一格让坐标点击顺手带一个语义锚点 `label`（该处控件的文案）：
 * `ui_tap` 的键从 `ui_tap#@500,1200` 变成 `ui_tap#确认`，回放从「点击 (540, 1200)」
 * 变成「点击「确认」」，审批卡的高危词也能从 label 判。
 *
 * 单测（PitSiteTest / IntentEchoTest）钉函数边界；这里钉**整条口径**与接线：
 *  - 行为：label → 文案锚点 / 空白或缺省 → 退坐标网格 / label 里变量照样抹 /
 *    label 也享受包名·页面·指纹前缀 / 回声按文案说；
 *  - 接线：两个工具的参数表里有 label、高危判定读 label、小模型提示提到 label、
 *    计划守门 actionOf 认 label（否则带了文案也拦不住计划外动作）。
 */
import com.beichen.polaris.core.agent.IntentEcho
import com.beichen.polaris.core.pit.PitSite
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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

private fun toPrim(v: Any): JsonPrimitive = if (v is Int) JsonPrimitive(v) else JsonPrimitive(v.toString())

private fun args(vararg kv: Pair<String, Any>): JsonObject =
    JsonObject(kv.associate { (k, v) -> k to toPrim(v) })

private fun tap(x: Int = 540, y: Int = 1200, label: String? = null): JsonObject =
    if (label == null) args("x" to x, "y" to y)
    else args("x" to x, "y" to y, "label" to label)

private fun read(path: String): String = File(path).readText()

fun main() {
    println("--- 行为 ---")

    check("TA-01 带 label：位置键按文案算，换几个像素还是同一个位置") {
        val a = PitSite.of("ui_tap", tap(540, 1200, "确认"))
        val b = PitSite.of("ui_tap", tap(547, 1209, "确认"))
        assertEquals("键该是文案锚点", "ui_tap#确认", a)
        assertEquals("抖动不换位置", a, b)
    }

    check("TA-02 label 空白或缺省：退回一百像素网格（老行为一字不改）") {
        assertEquals("空白 label", "ui_tap#@500,1200", PitSite.of("ui_tap", tap(540, 1200, "   ")))
        assertEquals("缺 label", "ui_tap#@500,1200", PitSite.of("ui_tap", tap(540, 1200)))
    }

    check("TA-03 label 里的变量照样抹掉（订单号不把同一位置拆成两条）") {
        assertEquals(
            "订单号抹成 #",
            "ui_tap#订单 #",
            PitSite.of("ui_tap", tap(540, 1200, "订单 20261127001"))
        )
        assertEquals(
            "两个单号同一位置",
            PitSite.of("ui_tap", tap(540, 1200, "订单 20261127001")),
            PitSite.of("ui_tap", tap(540, 1200, "订单 20261127002"))
        )
    }

    check("TA-04 label 也享受包名·页面·指纹前缀（与文案锚点同一口径）") {
        val key = PitSite.of(
            "ui_tap", tap(540, 1200, "确认"),
            "com.x", "com.x.PayActivity", "s:1a2b3c4d"
        )
        assertEquals("三段前缀都要在", "com.x/a:Pay/s:1a2b3c4d/ui_tap#确认", key)
    }

    check("TA-05 回声：带 label 说「点击「确认」」，空白 label 退回坐标；长按同理") {
        assertEquals(
            "带 label 的点击",
            "点击「确认」",
            IntentEcho.lineOf("ui_tap", """{"x":540,"y":1200,"label":"确认"}""")
        )
        assertEquals(
            "带 label 的长按",
            "长按「确认」",
            IntentEcho.lineOf("ui_long_press", """{"x":540,"y":1200,"label":"确认"}""")
        )
        assertEquals(
            "空白 label 退回坐标",
            "点击 (540, 1200)",
            IntentEcho.lineOf("ui_tap", """{"x":540,"y":1200,"label":"  "}""")
        )
    }

    println("--- 读源码钉接线 ---")

    check("TA-06 ui_tap 与 ui_long_press 的参数表都有 label，描述里也点了名") {
        val t = read("app/src/main/java/com/beichen/polaris/automation/UiAutomationTools.kt")
        assertTrue(
            "ui_tap 缺 label 参数",
            "JsonSchema.prop(\"label\", \"string\", \"该处控件文案（可省）\")" in t
        )
        assertTrue("描述没提 label", "带 label" in t)
    }

    check("TA-07 高危判定读 label（坐标点「确认支付」照样命中）") {
        val t = read("app/src/main/java/com/beichen/polaris/ui/ApprovalDangerStep.kt")
        assertTrue("textArg 没接 label", "?: (args[\"label\"] as? JsonPrimitive)?.contentOrNull" in t)
    }

    check("TA-08 本地小模型提示的 ui_tap 行提到 label") {
        assertTrue(
            "提示没提 label",
            "label = widget text" in read("core/src/main/java/com/beichen/polaris/core/llm/local/LocalAgentPrompt.kt")
        )
    }

    check("TA-09 回声的 ui_tap / ui_long_press 分支走 anchorLabel") {
        val t = read("core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt")
        assertTrue("ui_tap 没走 anchorLabel", "\"ui_tap\" -> a.anchorLabel()?.let { \"点击「" in t)
        assertTrue("ui_long_press 没走 anchorLabel", "\"ui_long_press\" -> a.anchorLabel()?.let { \"长按「" in t)
    }

    check("TA-10 计划守门 actionOf 认 label（否则带文案的越界点击拦不住）") {
        val t = read("core/src/main/java/com/beichen/polaris/core/agent/Playbook.kt")
        assertTrue(
            "ACTION_KEYS 缺 label",
            "listOf(\"text\", \"label\", \"target\", \"title\", \"name\", \"query\", \"keyword\", \"desc\")" in t
        )
    }

    check("TA-11 两个 core 文件不引 Android（换设备和分辨率时锚点照样可算）") {
        val echo = read("core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt")
        val site = read("core/src/main/java/com/beichen/polaris/core/pit/PitSite.kt")
        assertTrue("IntentEcho 引了 android", "import android" !in echo)
        assertTrue("PitSite 引了 android", "import android" !in site)
    }

    println()
    println("TAP-ANCHOR: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
