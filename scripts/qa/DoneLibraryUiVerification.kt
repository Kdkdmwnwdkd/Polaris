/**
 * §11.21.8 未做项 ③ 判据库界面 harness（纯 JVM，不加载 Android）。
 *
 * 单测（`DoneDigestTest`）钉的是措辞与排序；这里钉三件只有串起来才看得见的事：
 *  1. **「界面说还会提示」与「提计划时真的会给」是同一个判定**——分两处写，某天一处
 *     改了另一处没改，用户就会看到一页说「还在提示」而卡片上永远没有那一行；
 *  2. **忘掉这一类只删这一类**，而且删完提示立刻不再给（不是等重启才生效）；
 *  3. **接线**（`DoneLibraryScreen` / `AppDest` / `SettingsScreen` 依赖 Compose，
 *     编不进 kotlinc 门禁）：必须走单例、必须刷新本地状态、空态必须说清门槛。
 *
 * 这一组守的坏法全都不报错：页面能打开、数据也在，只是**意思反了**（把「核对过 5 次」
 * 写成「错过 5 次」）、**说过期了却还在提示**、或者**清了但没刷新**。
 */
import com.beichen.polaris.core.agent.DoneBook
import com.beichen.polaris.core.agent.DoneDigest
import com.beichen.polaris.core.agent.DoneLibrary
import com.beichen.polaris.core.agent.DoneNote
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

private val day = 24L * 60 * 60 * 1000
private val now = 1_800_000_000_000L

private fun tempBook(name: String): Pair<File, DoneBook> {
    val dir = java.nio.file.Files.createTempDirectory("doneui-$name").toFile()
    val file = File(dir, "done.json")
    return file to DoneBook(file) { now }
}

private val screenSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/DoneLibraryScreen.kt").readText() }
private val destSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/AppDest.kt").readText() }
private val scaffoldSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt").readText() }
private val settingsSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt").readText() }

fun main() {
    println("== 判据库界面（§11.21.8 未做项 ③）")

    // —— 端到端：记 → 落盘 → 界面形态 ——

    check("U-01 做完一次，这一页就多一张卡（记 → 落盘 → 新实例读回 → 翻人话）") {
        val (file, book) = tempBook("basic")
        book.remember(listOf("refund"), listOf("出现：退款成功"), at = now - 2 * day)
        val reopened = DoneBook(file) { now }
        val tasks = DoneDigest.digest(reopened.snapshot(), now)
        assertEquals("要有一类", 1, tasks.size)
        assertEquals("要是中文的类名", "退款", tasks.single().label)
        assertEquals("判据要翻成整句", listOf("屏幕上出现「退款成功」"), tasks.single().lines)
    }

    check("U-02 次数说的是「核对过」，绝不是「错过」") {
        val (_, book) = tempBook("hits")
        book.remember(listOf("refund"), listOf("出现：退款成功"), at = now)
        book.remember(listOf("refund"), listOf("出现：退款成功"), at = now)
        val task = DoneDigest.digest(book.snapshot(), now).single()
        assertEquals("两次都核过", 2, task.hits)
        val text = DoneDigest.hitsText(task.hits)
        assertTrue("要说核对过：$text", text.contains("核对过 2 次"))
        assertTrue("说成「错过」意思正好反了：$text", !text.contains("错过"))
    }

    check("U-03 过期了：界面标出来，提示同时不再给（同一个判定）") {
        val (_, book) = tempBook("stale")
        book.remember(listOf("refund"), listOf("出现：退款成功"), at = now - (DoneLibrary.KEEP_DAYS + 1) * day)
        val task = DoneDigest.digest(book.snapshot(), now).single()
        assertTrue("过期记录不能从界面消失：用户会以为记录丢了", !task.fresh)
        assertTrue("界面说要过期，提示却还给——两处判定走偏了", book.hint(listOf("refund"), now) == null)
        assertTrue("过期说明要带「不再提示」：${DoneDigest.staleText(task.age)}", DoneDigest.staleText(task.age).contains("不再提示"))
    }

    check("U-04 忘掉这一类：只删这一类，别的照留，提示立刻不再给") {
        val (_, book) = tempBook("forget")
        book.remember(listOf("refund"), listOf("出现：退款成功"), at = now)
        book.remember(listOf("pay"), listOf("出现：支付成功"), at = now)
        book.forget("refund")
        val tasks = DoneDigest.digest(book.snapshot(), now)
        assertEquals("只该剩付款那一类", listOf("pay"), tasks.map { it.id })
        assertTrue("忘掉之后提示不许再给", book.hint(listOf("refund"), now) == null)
        assertTrue("没忘的那一类还得给", book.hint(listOf("pay"), now) != null)
    }

    check("U-05 全部忘掉之后是空库（不是清掉别的）") {
        val (_, book) = tempBook("clear")
        book.remember(listOf("refund"), listOf("出现：退款成功"), at = now)
        book.clear()
        assertEquals("清完就没有了", 0, DoneDigest.digest(book.snapshot(), now).size)
        assertEquals("空库的汇总必须是空串（界面自己写空态）", "", DoneDigest.summary(emptyList(), now))
    }

    check("U-06 另一台机器时钟快五天：说「刚刚」，不说「明天」/「-5 天前」") {
        val (_, book) = tempBook("future")
        book.mergeAll(listOf(DoneNote("refund", listOf("出现：退款成功"), 1, now + 5 * day)), now)
        val task = DoneDigest.digest(book.snapshot(), now).single()
        assertEquals("未来时间夹到现在", now, task.lastAt)
        assertTrue("不能出现负天数：${task.age}", !task.age.contains("-"))
        assertTrue("不能说明天：${task.age}", !task.age.contains("明天"))
    }

    check("U-07 脏数据不上屏：未知任务类、没有判据的记录") {
        val notes = listOf(
            DoneNote("unknown", listOf("出现：X"), 1, now),
            DoneNote("refund", emptyList(), 1, now),
            DoneNote("pay", listOf("出现：支付成功"), 1, now)
        )
        assertEquals("两张空卡比不显示更糟", listOf("pay"), DoneDigest.digest(notes, now).map { it.id })
    }

    check("U-08 判据翻人话用的是判定时的同一个解析器") {
        // 「不出现」翻错方向（说成「出现」）会让用户以为系统在核相反的东西。
        assertEquals(
            "「不出现」要翻成不出现",
            listOf("屏幕上不出现「请输入支付密码」"),
            DoneDigest.describe(listOf("不出现：请输入支付密码"))
        )
    }

    check("U-09 汇总说几类、最近一次多久以前") {
        val notes = listOf(
            DoneNote("refund", listOf("出现：退款成功"), 2, now - 3 * day),
            DoneNote("pay", listOf("出现：支付成功"), 1, now - day)
        )
        val text = DoneDigest.summary(DoneDigest.digest(notes, now), now)
        assertTrue("要带类数：$text", text.contains("2 类"))
        assertTrue("要带最近一次：$text", text.contains("1 天前"))
    }

    // —— 接线：Compose 层编不进来，读源码钉一遍 ——

    check("U-10 页面走单例（自己 new 一个 DoneBook，忘掉会被下次记判据覆盖写回）") {
        assertTrue("要走 DoneLibraryStore.of", screenSrc.contains("DoneLibraryStore.of(ctx.filesDir)"))
        assertTrue("不许自己 new DoneBook", !screenSrc.contains("DoneBook("))
    }

    check("U-11 忘掉之后刷新本地状态（不刷新，用户点完还看得见，以为没生效）") {
        val body = screenSrc.substringAfter("book.forget(t.id)")
        assertTrue("要重读快照", body.contains("notes = book.snapshot()"))
        val clearBody = screenSrc.substringAfter("book.clear()")
        assertTrue("全部忘掉也要重读", clearBody.contains("notes = book.snapshot()"))
    }

    check("U-12 空态说清门槛，不说「暂无数据」") {
        assertTrue("要有空态", screenSrc.contains("AkEmptyState"))
        assertTrue("要说清什么时候才会有：${screenSrc.contains("全部核过")}", screenSrc.contains("全部核过"))
        assertTrue("「暂无数据」用户会以为坏了", !screenSrc.contains("暂无数据"))
    }

    check("U-13 判据行不设 maxLines（截成半句比不显示更误导）") {
        // 只查判据那一段：页面别处的 Text 可能有 maxLines，这里不许有。
        val block = screenSrc.substringAfter("task.lines.forEach").substringBefore("忘掉这一类")
        // 查参数本身（`maxLines =`），不查「maxLines」这个词：这一段的注释里就写着
        // 「不设 maxLines」，第一版按词判把它自己判红了——检测器把描述现象的文字当成了现象。
        assertTrue("判据行不许截断", !block.contains("maxLines ="))
    }

    check("U-14 路由与设置入口都接上了") {
        assertTrue("要有目的地", destSrc.contains("DONE_LIBRARY(\"done-library\""))
        assertTrue("要有页面分支", scaffoldSrc.contains("AppDest.DONE_LIBRARY -> DoneLibraryScreen()"))
        assertTrue("设置里要有入口", settingsSrc.contains("onNavigate(AppDest.DONE_LIBRARY)"))
    }

    check("U-15 只读 + 忘掉：不提供编辑判据的入口") {
        // 让用户手写一条判据，就有可能与判定用的解析器理解不一致——那比没有更坏。
        assertTrue("不许有输入框", !screenSrc.contains("TextField"))
        assertTrue("不许有保存动作", !screenSrc.contains("book.remember("))
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
