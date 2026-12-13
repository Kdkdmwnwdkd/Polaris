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

private fun assertNull(msg: String, v: Any?) {
    if (v != null) throw AssertionError("$msg：期望 null，实际 $v")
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

    // ---------------- 按页面分小节（§11.21.2 未做项） ----------------

    check("同一应用的两页各成一节，次数各自相加") {
        val g = PitDigest.group(
            listOf(
                pit("com.x/a:Pay/ui_tap#确认", 5),
                pit("com.x/a:Pay/ui_tap#提交", 2),
                pit("com.x/a:Home/ui_tap#确认", 4)
            ),
            NOW
        ) { null }.single()
        val secs = PitDigest.pages(g.lines)
        assertEquals("两页 = 两节", 2, secs.size)
        assertEquals("次数多的页在前", "Pay", secs[0].page)
        assertEquals("次数相加", 7, secs[0].hits)
        assertEquals("次数少的页在后", "Home", secs[1].page)
    }

    check("应用整体永远最后一节，哪怕它次数最高") {
        val g = PitDigest.group(
            listOf(
                pit("com.x/ui_tap#确认", 99),
                pit("com.x/a:Pay/ui_tap#确认", 1)
            ),
            NOW
        ) { null }.single()
        val secs = PitDigest.pages(g.lines)
        assertEquals("粗一级的信息不能顶到第一屏", "Pay", secs.first().page)
        assertEquals("应用整体这一节的标题", PitDigest.APP_WIDE_LABEL, secs.last().label)
    }

    check("只有一个页面时只有一节——界面据此不显示筛选") {
        val g = PitDigest.group(listOf(pit("com.x/ui_tap#确认", 3)), NOW) { null }.single()
        assertEquals("给只有一页的应用加筛选等于凭空多一次点击", 1, PitDigest.pages(g.lines).size)
    }

    check("筛选值失效时回退到全部，不显示空白卡片") {
        val g = PitDigest.group(listOf(pit("com.x/a:Pay/ui_tap#确认", 3)), NOW) { null }.single()
        val secs = PitDigest.pages(g.lines)
        assertNull("没选就是不筛", PitDigest.resolvePick(secs, null))
        assertEquals("还在的页保留", "Pay", PitDigest.resolvePick(secs, "Pay"))
        assertNull(
            "页面没了还按旧值筛会得到空列表——用户以为这个应用没有坑",
            PitDigest.resolvePick(secs, "Gone")
        )
    }

    check("分小节后行标题用纯动作，不重复页面名") {
        val g = PitDigest.group(listOf(pit("com.x/a:Pay/ui_tap#确认", 3)), NOW) { null }.single()
        val line = PitDigest.pages(g.lines).single().lines.single()
        assertEquals("纯动作", "点了「确认」", line.action)
        assertEquals("平铺时仍要前缀", "「Pay」页 · 点了「确认」", line.title)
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

    check("坑图页真的按页面分了组，而不是只把页名塞进行标题") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/PitScreen.kt").readText()
        assertTrue(
            "页面必须用 PitDigest.pages 切小节，否则筛选没有数据来源",
            "PitDigest.pages(" in s
        )
        assertTrue(
            "分小节后行标题要用纯动作，否则每行都重复「「Pay」页」",
            "line.action" in s
        )
        assertTrue(
            "只有一种页面时不许给筛选（凭空多一次点击）",
            "sections.size >= 2" in s
        )
        assertTrue(
            "筛选状态必须按应用隔离：remember(group.appKey)",
            "remember(group.appKey)" in s
        )
        assertTrue(
            "失效的筛选值必须收敛，不能按旧值筛成空白卡片",
            "PitDigest.resolvePick(" in s
        )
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
