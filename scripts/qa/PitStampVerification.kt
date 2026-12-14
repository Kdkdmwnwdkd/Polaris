/**
 * 坑图结构指纹 harness（§11.21.8 最后一格：单 Activity 的页面特征，纯 JVM）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、入口不在」：
 *  - 数据源（无障碍树 JSON）→ 指纹 → 键 → 回退链 → 熔断文案 → 界面人话；
 *  - 指纹段的接线：ui_tree / runOnService 有没有真的记、ToolExecutor 有没有真的传；
 *  - 单 Activity App 的首页与支付页必须分成两个坑，但界面不许露出十六进制指纹。
 */
import com.beichen.polaris.automation.PageStamp
import com.beichen.polaris.core.FailureGuard
import com.beichen.polaris.core.GuardVerdict
import com.beichen.polaris.core.pit.Pit
import com.beichen.polaris.core.pit.PitBook
import com.beichen.polaris.core.pit.PitDigest
import com.beichen.polaris.core.pit.PitSite
import com.beichen.polaris.core.pit.PitStamp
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

private fun assertEquals(expected: Any?, actual: Any?) {
    assertEquals("值不符", expected, actual)
}

private fun confirm(): JsonObject = JsonObject(mapOf("text" to JsonPrimitive("确认")))

private fun tree(vararg ids: String): String =
    ids.joinToString(prefix = "[", postfix = "]") { """{"text":"x","id":"$it"}""" }

private fun tmpDir(name: String): File =
    File(System.getProperty("java.io.tmpdir"), "qa-pitstamp-$name-${System.nanoTime()}").apply { mkdirs() }

private const val HOME_STAMP = "11111111"
private const val PAY_STAMP = "22222222"
private const val SITE_STAMP = "33333333"

fun main() {
    println("=== §11.21.8 坑图结构指纹（PitStamp）===")

    check("指纹形态：s: 加八位小写十六进制，同屏两次一致") {
        val a = PitStamp.of(tree("home_title", "home_btn", "home_tab"))
        assertEquals("同输入同输出", a, PitStamp.of(tree("home_title", "home_btn", "home_tab")))
        assertTrue("形态不对：$a", PitStamp.isStamp(a))
        assertEquals(PitStamp.MAX_STAMP, a.length)
    }

    check("节点顺序不影响指纹") {
        assertEquals(
            PitStamp.of(tree("a_one", "b_two", "c_three")),
            PitStamp.of(tree("c_three", "a_one", "b_two"))
        )
    }

    check("数字归一：列表滚动/新增不换屏") {
        assertEquals(
            PitStamp.of(tree("msg_item_3", "btn_send", "tab_0")),
            PitStamp.of(tree("msg_item_9", "btn_send", "tab_1"))
        )
    }

    check("全数字 id 不当地标，至少 3 个不同地标才发指纹") {
        assertEquals("", PitStamp.of(tree("1", "2", "3")))
        assertEquals("两个地标宁可退回 Activity 级", "", PitStamp.of(tree("btn_a", "btn_b")))
        assertTrue("三个地标就够", PitStamp.of(tree("btn_a", "btn_b", "btn_c")).isNotEmpty())
        assertEquals("重复 id 只算一个", "", PitStamp.of(tree("btn_a", "btn_a", "btn_a", "btn_a")))
    }

    check("不同两屏指纹不同；畸形输入返回空串不抛异常") {
        val home = PitStamp.of(tree("home_a", "home_b", "home_c"))
        val pay = PitStamp.of(tree("pay_a", "pay_b", "pay_c"))
        assertTrue("首页与支付页必须分开", home != pay)
        assertEquals("", PitStamp.of(""))
        assertEquals("", PitStamp.of("[]"))
        assertEquals("", PitStamp.of("{"))
        assertEquals("", PitStamp.of("[1,2,3]"))
    }

    check("全限定 resource id 与短 id 算出同一个指纹") {
        assertEquals(
            PitStamp.of(tree("btn_a", "btn_b", "btn_c")),
            PitStamp.of(tree("com.x:id/btn_a", "com.x:id/btn_b", "com.x:id/btn_c"))
        )
    }

    check("单 Activity App：同一个类名、不同指纹 = 两个不同的坑") {
        val activity = "com.x.MainActivity"
        val home = PitSite.of("ui_tap", confirm(), "com.x", activity, "s:$HOME_STAMP")
        val pay = PitSite.of("ui_tap", confirm(), "com.x", activity, "s:$PAY_STAMP")
        assertEquals("com.x/s:$HOME_STAMP/ui_tap#确认", home)
        assertTrue("首页与支付页不能是同一个键：$home / $pay", home != pay)
    }

    check("指纹段必须依附包名，且只在碰屏工具上拼") {
        assertEquals(
            "ui_tap#确认",
            PitSite.of("ui_tap", confirm(), "", "com.x.MainActivity", "s:$PAY_STAMP")
        )
        assertEquals(
            "写文件与屏幕结构无关",
            PitSite.of("write_file", confirm(), "com.x", "", "s:$PAY_STAMP"),
            PitSite.of("write_file", confirm(), "com.x")
        )
        assertEquals(
            "畸形指纹不进键",
            "com.x/ui_tap#确认",
            PitSite.of("ui_tap", confirm(), "com.x", "", "s:nope")
        )
    }

    check("回退链五级：页面+指纹 → 页面 → 指纹 → App → 无 App") {
        val key = "com.x/a:Pay/s:$PAY_STAMP/ui_tap#确认"
        assertEquals(
            listOf(
                key,
                "com.x/a:Pay/ui_tap#确认",
                "com.x/s:$PAY_STAMP/ui_tap#确认",
                "com.x/ui_tap#确认",
                "ui_tap#确认"
            ),
            PitSite.ancestors(key)
        )
        assertEquals(
            "只有指纹的键回退三级",
            listOf("com.x/s:$PAY_STAMP/ui_tap#确认", "com.x/ui_tap#确认", "ui_tap#确认"),
            PitSite.ancestors("com.x/s:$PAY_STAMP/ui_tap#确认")
        )
        assertEquals(
            "老键回退不变",
            listOf("com.x/a:Pay/ui_tap#确认", "com.x/ui_tap#确认", "ui_tap#确认"),
            PitSite.ancestors("com.x/a:Pay/ui_tap#确认")
        )
    }

    check("锚点里的斜杠不会被当成页面或指纹段") {
        val key = "com.x/s:$PAY_STAMP/ui_tap#转账/收款"
        assertEquals(
            listOf(key, "com.x/ui_tap#转账/收款", "ui_tap#转账/收款"),
            PitSite.ancestors(key)
        )
        assertEquals("ui_tap", PitDigest.site(key).tool)
        assertEquals("转账/收款", PitDigest.site(key).anchor)
    }

    check("升级不失忆：指纹级没记录时退回页面级老账并说清精度") {
        val d = tmpDir("pagefall")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val page = PitSite.of("ui_tap", confirm(), "com.x", "com.x.PayActivity")
        repeat(5) { book.record("ui_tap", page, "click_not_found", "确认") }
        repeat(2) { guard.onExecuted("cur", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = "") }
        val stamped = PitSite.of("ui_tap", confirm(), "com.x", "com.x.PayActivity", "s:$PAY_STAMP")
        val hint = (guard.check("cur", false, site = stamped) as GuardVerdict.Blocked).hint
        assertTrue("必须看到页面级 5 次，实际：$hint", "历史累计失败 5 次" in hint)
        assertTrue("必须说清这是页面级、不区分具体界面，实际：$hint", "不区分具体界面" in hint)
        d.deleteRecursively()
    }

    check("指纹级有记录就以指纹级为准，不拿 App 级总数夸大") {
        val d = tmpDir("precise")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val app = PitSite.of("ui_tap", confirm(), "com.x")
        repeat(9) { book.record("ui_tap", app, "click_not_found", "确认") }
        val stamped = PitSite.of("ui_tap", confirm(), "com.x", "com.x.MainActivity", "s:$PAY_STAMP")
        repeat(2) { guard.onExecuted("cur", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = stamped) }
        val hint = (guard.check("cur", false, site = stamped) as GuardVerdict.Blocked).hint
        assertTrue("本屏 2 次就说 2 次，实际：$hint", "历史累计失败 2 次" in hint)
        assertTrue("不能把整个 App 的 9 次算到这一屏，实际：$hint", "9 次" !in hint)
        d.deleteRecursively()
    }

    check("指纹级查询也不跨 App") {
        val d = tmpDir("cross")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        repeat(7) { book.record("ui_tap", PitSite.of("ui_tap", confirm(), "com.b", "", "s:$SITE_STAMP"), "click_not_found", "确认") }
        val q = PitSite.of("ui_tap", confirm(), "com.a", "", "s:$SITE_STAMP")
        repeat(2) { guard.onExecuted("cur", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = q) }
        val hint = (guard.check("cur", false, site = q) as GuardVerdict.Blocked).hint
        assertTrue("只能看到 A 自己的 2 次，实际：$hint", "历史累计失败 2 次" in hint)
        d.deleteRecursively()
    }

    check("界面人话层：指纹段被跳过，工具/锚点正确，不泄漏十六进制") {
        val s = PitDigest.site("com.x/a:Pay/s:$PAY_STAMP/ui_tap#确认")
        assertEquals("com.x", s.pkg)
        assertEquals("ui_tap", s.tool)
        assertEquals("确认", s.anchor)
        assertEquals("Pay", s.page)
        assertEquals(PAY_STAMP, s.stamp)
        val lines = PitDigest.group(
            listOf(Pit(key = "com.x/s:$PAY_STAMP/ui_tap#确认", tool = "ui_tap", code = "click_not_found", sample = "确认", hits = 2, lastAt = 1_800_000_000_000L)),
            1_800_000_000_000L
        ) { "X" }.single().lines
        val text = lines.joinToString(" ") { "${it.title} ${it.action} ${it.reason}" }
        assertTrue("指纹漏到界面上了：$text", "s:" !in text && "22222222" !in text)
        assertEquals("点了「确认」", lines.single().title)
    }

    check("界面按页面+动作+原因合并多屏记录，次数相加且到 3 次才提醒") {
        val now = 1_800_000_000_000L
        val pits = listOf(
            Pit("com.x/s:11111111/ui_tap#确认", "ui_tap", "click_not_found", "", hits = 1, lastAt = now - 60_000),
            Pit("com.x/s:22222222/ui_tap#确认", "ui_tap", "click_not_found", "", hits = 2, lastAt = now),
            Pit("com.x/s:33333333/ui_tap#确认", "ui_tap", "timeout", "", hits = 1, lastAt = now)
        )
        val lines = PitDigest.group(pits, now) { "X" }.single().lines
        assertEquals("同页同动作同原因合并、不同原因保留", 2, lines.size)
        val merged = lines.first()
        assertEquals("次数相加", 3, merged.hits)
        assertTrue("相加到 3 次该提醒", merged.warns)
        assertEquals("时间取最近", now, merged.lastAt)
    }

    check("指纹缓存：绑定包名、拿不到证据清空、过期作废") {
        PageStamp.invalidate()
        PageStamp.remember("com.x", "s:$HOME_STAMP", now = 1_000L)
        assertEquals("s:$HOME_STAMP", PageStamp.fresh("com.x", now = 1_000L))
        assertEquals("换 App 作废", "", PageStamp.fresh("com.y", now = 1_000L))
        PageStamp.remember("com.x", "", now = 2_000L)
        assertEquals("自绘界面/少地标清掉旧指纹", "", PageStamp.fresh("com.x", now = 2_000L))
        PageStamp.remember("com.x", "s:$PAY_STAMP", now = 3_000L)
        assertEquals("超期作废", "", PageStamp.fresh("com.x", defaultMaxAgeForCheck(), now = 3_000L + 60_001L))
        PageStamp.invalidate()
        assertEquals("作废后为空", "", PageStamp.fresh("com.x", now = 3_000L))
    }

    check("接线：读屏/动作处记指纹，执行器真的把它拼进键") {
        val tools = File("app/src/main/java/com/beichen/polaris/automation/UiAutomationTools.kt").readText()
        assertTrue("读屏成功必须记指纹", "PageStamp.remember(snap.rootPackage.orEmpty(), PitStamp.of(snap.json))" in tools)
        assertTrue("调试通道读屏也要记", "PageStamp.remember(tree.rootPackage.orEmpty(), PitStamp.of(tree.json()))" in tools)
        assertTrue("动作前必须记指纹", "PageStamp.remember(beforeSnap.rootPackage.orEmpty(), PitStamp.of(beforeSnap.json))" in tools)
        assertTrue("动作后必须记指纹", "PageStamp.remember(afterSnap.rootPackage.orEmpty(), PitStamp.of(afterSnap.json))" in tools)
        assertTrue("OCR 伪树没有 id 必须清旧指纹", "PageStamp.invalidate()" in tools)

        val executor = File("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt").readText()
        assertTrue("执行器必须传指纹段", "foregroundStamp()" in executor)
        assertTrue("执行器必须有注入点", "private val foregroundStamp: () -> String = { \"\" }" in executor)

        val loop = File("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt").readText()
        assertTrue("loop 必须透传指纹", "foregroundStamp = foregroundStamp" in loop)
        val factory = File("core/src/main/java/com/beichen/polaris/core/runtime/AgentLoopFactory.kt").readText()
        assertTrue("工厂必须透传指纹", "foregroundStamp: () -> String = { \"\" }" in factory && "foregroundStamp = foregroundStamp" in factory)

        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        assertTrue("生产装配点必须注入指纹", "foregroundStamp = {" in vm && "PageStamp.fresh(" in vm)

        val svc = File("app/src/main/java/com/beichen/polaris/automation/AgentAccessibilityService.kt").readText()
        assertTrue("换 App 窗口事件必须作废指纹", "PageStamp.invalidate()" in svc)
    }

    println()
    println("=== 结果：$pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}

private fun defaultMaxAgeForCheck(): Long = 60_000L
