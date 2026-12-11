/**
 * R9 坑图·人话层 harness（纯 JVM，不加载 Android）。
 *
 * 单测（`PitDigestTest`）钉的是每个函数的边界值；这里钉的是**整页读起来的结论**，
 * 以及两条只有「代码在、入口不在」时才会坏的事：
 *
 *  - 页面自己 new 一个 `PitBook`（而不是走 `PitStore` 单例）→ 用户点了「忘掉」，
 *    下一次记坑又整表写回，清了没用。这个坏法不报错、不崩溃，只能读源码钉；
 *  - 页面写好了但**路由与入口没接**——用户永远到不了这一页。同类的「写了没人调」
 *    在本项目已经发生过几次（第一个真实守卫在 `productionSeams` 里零调用）。
 */
import com.beichen.polaris.core.pit.Pit
import com.beichen.polaris.core.pit.PitDigest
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

private const val NOW = 1_800_000_000_000L
private const val DAY = 86_400_000L

private fun pit(key: String, hits: Int, code: String = "click_not_found", lastAt: Long = NOW) =
    Pit(key = key, tool = key.substringAfter('/').substringBefore('#'), code = code, sample = "", hits = hits, lastAt = lastAt)

fun main() {
    println("=== R9 坑图·人话层（PitDigest）===")

    check("同一个 App 的坑聚成一组，应用名是用户认得的那个") {
        val g = PitDigest.group(
            listOf(
                pit("com.tencent.mm/ui_tap#确认", 3),
                pit("com.tencent.mm/ui_tap#发送", 5),
                pit("com.taobao.taobao/ui_tap#结算", 1)
            ),
            NOW
        ) { if (it == "com.tencent.mm") "微信" else "淘宝" }

        assertEquals("两组", 2, g.size)
        assertEquals("组标题是人话", "微信", g[0].appLabel)
        assertEquals("组内按次数降序", "点了「发送」", g[0].lines[0].title)
        assertEquals("组次数是组内之和", 8, g[0].hits)
    }

    check("没有包名的坑归「通用」，且永远排在最后（哪怕次数最高）") {
        val g = PitDigest.group(
            listOf(pit("write_file#", 99), pit("com.a.b/ui_tap#确认", 1)),
            NOW
        ) { "A" }
        assertEquals("具体应用在前", "A", g[0].appLabel)
        assertEquals("通用在后", PitDigest.GENERIC_LABEL, g[1].appLabel)
        assertTrue("高次数也不许插队", g[1].hits == 99)
    }

    check("界面文案里不许出现内部 code，也不许出现原始坐标") {
        val g = PitDigest.group(
            listOf(
                pit("com.a.b/ui_tap#确认", 4, code = "click_not_found"),
                pit("com.a.b/ui_tap#@500,1200", 2, code = "timeout")
            ),
            NOW
        ) { "A" }
        val text = g.joinToString(" ") { it.appLabel + it.lines.joinToString(" ") { l -> "${l.title} ${l.reason} ${l.age}" } }
        assertTrue("原始 code 漏到界面上了：$text", "click_not_found" !in text)
        assertTrue("原始坐标漏到界面上了：$text", "@500,1200" !in text)
        assertTrue("原因没翻译：$text", "没找到那个按钮" in text)
    }

    check("未知 code 原样露出，不统一成「出错了」") {
        val g = PitDigest.group(listOf(pit("com.a.b/ui_tap#确认", 1, code = "weird_thing")), NOW) { "A" }
        assertEquals(
            "把所有未知原因写成同一句，用户就没法判断要不要管",
            "weird_thing",
            g[0].lines[0].reason
        )
    }

    check("键坏了也不许让整页打不开，且每行都得有标题") {
        val g = PitDigest.group(listOf(pit("这是一个没有井号的坏键", 2), pit("", 1)), NOW) { null }
        assertTrue("至少要能渲染出分组", g.isNotEmpty())
        assertTrue(
            "空标题会让整行只剩「没找到那个按钮」，用户不知道在哪儿",
            g.flatMap { it.lines }.all { it.title.isNotBlank() }
        )
    }

    check("查不到应用名就显示包名，不写「未知应用」") {
        val g = PitDigest.group(listOf(pit("com.gone.app/ui_tap#确认", 1)), NOW) { null }
        assertEquals("查不到名字就显示包名", "com.gone.app", g[0].appLabel)
    }

    check("空坑图 → 空分组（页面据此走空态）") {
        assertTrue("空输入必须返回空列表", PitDigest.group(emptyList(), NOW) { "A" }.isEmpty())
    }

    check("时间按「多久以前」说，时钟回拨不许出现负数") {
        assertEquals("未来时间说刚刚", "刚刚", PitDigest.age(NOW, NOW + 5 * DAY))
        assertEquals("三天前", "3 天前", PitDigest.age(NOW, NOW - 3 * DAY))
    }

    // ---------------- 源码级：入口与单例 ----------------

    check("坑图页必须走 PitStore 单例，不许自己 new PitBook") {
        val src = File("app/src/main/java/com/beichen/polaris/ui/PitScreen.kt")
        assertTrue("找不到 PitScreen.kt", src.exists())
        val s = src.readText()
        assertTrue(
            "自己 new 一个 PitBook 会与对话页那份各持一份内存，清空后又被整表写回",
            "PitStore.of(" in s && "PitBook(" !in s
        )
        assertTrue("清空必须落盘（book.clear() 才写文件）", "book.clear()" in s)
    }

    check("坑图页有路由、有入口，用户真的到得了") {
        val dest = File("app/src/main/java/com/beichen/polaris/ui/AppDest.kt").readText()
        val scaffold = File("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt").readText()
        val settings = File("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt").readText()
        assertTrue("路由表里没有 PITS", "PITS(\"pits\"" in dest)
        assertTrue("when 分支里没有 PitScreen", "AppDest.PITS -> PitScreen()" in scaffold)
        assertTrue("设置页没有入口：页面写了也进不去", "onNavigate(AppDest.PITS)" in settings)
    }

    check("对话页也必须用同一份单例，否则清空会被它写回") {
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        assertTrue("ChatViewModel 必须用 PitStore.of", "pits = PitStore.of(" in vm)
        assertTrue("不许再内联 new PitBook", "PitBook(File(" !in vm)
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
