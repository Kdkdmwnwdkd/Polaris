/**
 * R9 坑图 harness（纯 JVM，不加载 Android）。
 *
 * 断言口径（每条都要能被一句代码改动杀死）：
 *  - 同位置累加、不同位置分开（删掉 `old.hits + 1` 立刻红）；
 *  - `warnFor` 到阈值才提（把 `>=` 改成 `>` 或去掉阈值立刻红）；
 *  - 落盘可读回（删掉 persist 立刻红）；
 *  - 容量淘汰「错得少且久未出现」的，而不是最老的；
 *  - **坑图绝不回流熔断**——这是本次改动最重要的一条边界，见下；
 *  - 位置键（`PitSite`）把「同一按钮的不同坐标」合成一条——否则永远攒不到阈值。
 */
import com.beichen.polaris.core.FailureGuard
import com.beichen.polaris.core.GuardVerdict
import com.beichen.polaris.core.pit.Pit
import com.beichen.polaris.core.pit.PitBook
import com.beichen.polaris.core.pit.PitDigest
import com.beichen.polaris.core.pit.PitPage
import com.beichen.polaris.core.pit.PitSite
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

private fun tmpDir(tag: String): File =
    File(System.getProperty("java.io.tmpdir"), "r9-pit-$tag-${System.nanoTime()}")

fun main() {
    println("=== R9 坑图（PitBook / FailureGuard 单向接入）===")

    // ---------- 聚合 ----------
    check("同位置错 3 次 → 1 条记录，hits=3，保留最近一次的 code") {
        val d = tmpDir("agg")
        val book = PitBook(File(d, "pits.json"))
        book.record("ui_click", "fp1", "click_not_found", "{\"text\":\"确认\"}", at = 1000)
        book.record("ui_click", "fp1", "click_not_found", "{\"text\":\"确认\"}", at = 2000)
        val last = book.record("ui_click", "fp1", "click_timeout", "{\"text\":\"确认\"}", at = 3000)
        assertEquals("条数", 1, book.size())
        assertEquals("hits", 3, last.hits)
        assertEquals("首次时刻不被覆盖", 1000L, last.firstAt)
        assertEquals("最近时刻", 3000L, last.lastAt)
        assertEquals("code 取最近一次", "click_timeout", last.code)
        d.deleteRecursively()
    }

    check("不同位置各自计数（指纹不同就是两个坑）") {
        val d = tmpDir("diff")
        val book = PitBook(File(d, "pits.json"))
        book.record("ui_click", "fpA", "click_not_found", "A")
        book.record("ui_click", "fpB", "click_not_found", "B")
        assertEquals("两个坑", 2, book.size())
        assertEquals("各自 hits=1", listOf(1, 1), book.snapshot().map { it.hits })
        d.deleteRecursively()
    }

    // ---------- 预警阈值 ----------
    check("错 1、2 次不提醒，第 3 次才提醒") {
        val d = tmpDir("warn")
        val book = PitBook(File(d, "pits.json"))
        book.record("ui_click", "fp", "click_not_found", "x")
        assertTrue("第 1 次不该提醒", book.warnFor("fp") == null)
        book.record("ui_click", "fp", "click_not_found", "x")
        assertTrue("第 2 次不该提醒", book.warnFor("fp") == null)
        val third = book.record("ui_click", "fp", "click_not_found", "x")
        val warned = book.warnFor("fp")
        assertTrue("第 3 次必须提醒", warned != null)
        assertEquals("提醒里应带次数", 3, warned!!.hits)
        assertEquals("阈值常量", 3, PitBook.WARN_HITS)
        assertEquals("返回的应是同一条", third.key, warned.key)
        d.deleteRecursively()
    }

    check("完全没记录过的位置不提醒") {
        val d = tmpDir("norec")
        val book = PitBook(File(d, "pits.json"))
        assertTrue("没记录不该提醒", book.warnFor("never-seen") == null)
        d.deleteRecursively()
    }

    // ---------- 落盘 ----------
    check("落盘可读回（进程重启后坑还在）") {
        val d = tmpDir("persist")
        val f = File(d, "pits.json")
        val b1 = PitBook(f)
        b1.record("ui_click", "fp", "click_not_found", "{\"text\":\"确认\"}", at = 500)
        b1.record("ui_click", "fp", "click_not_found", "{\"text\":\"确认\"}", at = 600)
        val b2 = PitBook(f)   // 重新读盘
        assertEquals("重开后条数", 1, b2.size())
        val pit = b2.snapshot().first()
        assertEquals("重开后 hits", 2, pit.hits)
        assertEquals("重开后 sample", "{\"text\":\"确认\"}", pit.sample)
        assertEquals("重开后 firstAt", 500L, pit.firstAt)
        d.deleteRecursively()
    }

    check("sample 截断到 160 字（不存整棵 UI 树）") {
        val d = tmpDir("trunc")
        val book = PitBook(File(d, "pits.json"))
        val pit = book.record("ui_tree", "fp", "ui_tree_error", "x".repeat(500))
        assertEquals("sample 长度", PitBook.MAX_SAMPLE_CHARS, pit.sample.length)
        d.deleteRecursively()
    }

    // ---------- 排序与淘汰 ----------
    check("search 按 hits 排序，不是按匹配度") {
        val d = tmpDir("sort")
        val book = PitBook(File(d, "pits.json"))
        repeat(10) { book.record("ui_click", "fpHot", "click_not_found", "确认按钮", at = 1000L + it) }
        book.record("ui_click", "fpCold", "click_not_found", "确认按钮", at = 2000)
        val r = book.search("确认")
        assertEquals("两条都命中", 2, r.size)
        assertEquals("错得多的在前", "fpHot", r.first().key)
        d.deleteRecursively()
    }

    check("容量上限：超出后淘汰错得最少且最久未出现的") {
        val d = tmpDir("cap")
        val book = PitBook(File(d, "pits.json"))
        // 1 个高频坑（错 50 次，最老）+ 200 个低频新坑
        repeat(50) { book.record("t", "hotkey", "c", "s", at = 1) }
        repeat(PitBook.MAX_PITS) { i -> book.record("t", "k$i", "c", "s", at = 10_000L + i) }
        assertEquals("应被压回上限", PitBook.MAX_PITS, book.size())
        assertTrue(
            "高频坑不该因为「最老」被淘汰",
            book.snapshot().any { it.key == "hotkey" }
        )
        d.deleteRecursively()
    }

    // ---------- 与 FailureGuard 的边界（最重要） ----------
    check("单向：坑图累积不影响熔断判定（跨回合也不影响）") {
        val d = tmpDir("onesided")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val fp = "fingerprint-x"

        // 模拟「同一个位置在 10 个不同回合里各错一次」
        repeat(10) {
            guard.onExecuted(fp, failed = true, tool = "ui_click", code = "click_not_found", sample = "x")
            guard.resetForTurn()   // 每回合结束清熔断状态（W-8 的修复）
        }

        assertTrue("坑图应记住这个位置", book.warnFor(fp) != null)
        assertEquals("坑图次数", 10, book.snapshot().first().hits)

        // 关键：新回合里，熔断器必须是干净的 Allow——坑图不许把它毒化回 W-8 的形态
        assertTrue(
            "坑图不得回流污染熔断（否则就是 W-8 重演：跨会话永久挡死）",
            guard.check(fp, duplicateInBatch = false) is GuardVerdict.Allow
        )
        d.deleteRecursively()
    }

    check("同一按钮换坐标：指纹不同，坑图仍累加（位置键的意义）") {
        val d = tmpDir("site")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        // 同一个「确认」按钮，三次点按落在三个相邻像素上：指纹必然不同，
        // 但用户眼里这是同一个地方——坑图必须合成一条，否则永远到不了 WARN_HITS。
        fun tapArgs(x: Int) = buildJsonObject {
            put("text", "确认")
            put("x", x)
            put("y", 1200)
        }
        val site = PitSite.of("ui_tap", tapArgs(540))
        repeat(3) { i ->
            val fp = guard.fingerprint("ui_tap", tapArgs(540 + i))
            guard.onExecuted(fp, failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = site)
        }
        assertEquals("应是同一条坑", 1, book.size())
        assertEquals("三次都该累加", 3, book.snapshot().first().hits)
        assertTrue("这才是预警能响的前提", book.warnFor(site) != null)
        d.deleteRecursively()
    }

    check("拦截文案按位置键取历史次数（不是按本轮指纹）") {
        val d = tmpDir("hint")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val site = "ui_tap#确认"
        // 历史上这个位置在别的坐标/别的批次错过 5 次
        repeat(5) { i ->
            guard.onExecuted("old-fp-$i", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = site)
        }
        // 本轮同一个指纹错 2 次 → 触发熔断
        repeat(2) {
            guard.onExecuted("cur-fp", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = site)
        }
        val verdict = guard.check("cur-fp", duplicateInBatch = false, site = site)
        assertTrue("应被拦下", verdict is GuardVerdict.Blocked)
        val hint = (verdict as GuardVerdict.Blocked).hint
        // 取数字而不是匹配整句：整句匹配只证明「写了这句话」，取数字才证明
        // 报的是**这个位置**的真实次数（7 = 历史 5 + 本轮 2，不是本轮指纹的 2）。
        val reported = Regex("""历史累计失败 (\d+) 次""").find(hint)?.groupValues?.get(1)?.toIntOrNull()
        assertEquals("文案要报出这个位置的历史累计次数，实际：$hint", 7, reported)
        d.deleteRecursively()
    }

    check("瞬时故障不记坑（环境没就绪不是坑）") {
        val d = tmpDir("transient")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        repeat(5) {
            guard.onExecuted(
                "fp", failed = true, transient = true,
                tool = "ui_tree", code = "service_not_ready", sample = ""
            )
        }
        assertEquals("瞬时故障不该进坑图", 0, book.size())
        d.deleteRecursively()
    }

    check("成功不记坑（只有失败才记）") {
        val d = tmpDir("ok")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        repeat(5) {
            guard.onExecuted("fp", failed = false, tool = "ui_click", code = "click_ok", sample = "")
        }
        assertEquals("成功不该进坑图", 0, book.size())
        d.deleteRecursively()
    }

    check("没给 tool 时不记坑（存量调用点零影响）") {
        val d = tmpDir("notool")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        // 模拟未改造的调用点：只传 fingerprint / failed
        guard.onExecuted("fp", failed = true)
        assertEquals("不该记", 0, book.size())
        // 但熔断计数照旧生效，行为未变
        guard.onExecuted("fp", failed = true)
        assertTrue(
            "熔断行为必须与改造前一致",
            guard.check("fp", duplicateInBatch = false) !is GuardVerdict.Allow
        )
        d.deleteRecursively()
    }

    // ---------- 拦截文案接坑图：把「上次错在哪」带到模型眼前 ----------

    check("pitAt 不设阈值：错过 1 次也读得到（拦截时这是唯一线索）") {
        val d = tmpDir("pitat")
        val book = PitBook(File(d, "pits.json"))
        book.record("ui_click", "fp1", "element_not_found", "{\"text\":\"发送\"}")
        assertEquals("warnFor 要够 3 次才提", null, book.warnFor("fp1"))
        assertTrue("pitAt 必须能读到 1 次的记录", book.pitAt("fp1") != null)
        assertEquals("没记过的位置必须是 null", null, book.pitAt("never"))
        d.deleteRecursively()
    }

    check("拦截文案带上「上次错在哪」：结果码 / 参数摘要 / 换路指引") {
        val d = tmpDir("hint")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        repeat(5) { book.record("ui_click", "fp", "element_not_found", "{\"text\":\"发送\"}") }
        repeat(2) {
            guard.onExecuted(
                "fp", failed = true, tool = "ui_click",
                code = "element_not_found", sample = "{\"text\":\"发送\"}"
            )
        }
        val v = guard.check("fp", duplicateInBatch = false)
        assertTrue("本轮错 2 次应拦截", v is GuardVerdict.Blocked)
        val hint = (v as GuardVerdict.Blocked).hint
        assertTrue("hint 必须带结果码，实际：$hint", "element_not_found" in hint)
        assertTrue("hint 必须带参数摘要，实际：$hint", "发送" in hint)
        assertTrue("hint 必须区分「本轮」与「历史」，实际：$hint", "本轮已失败 2 次" in hint)
        assertTrue("hint 必须给出「换路」而不是「微调」的指引，实际：$hint", "换一条路" in hint)
        d.deleteRecursively()
    }

    check("hint 里的参数摘要被截断（不把 160 字符的 JSON 原样塞回去）") {
        val d = tmpDir("clip")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val long = "A".repeat(200)
        guard.onExecuted("fp", failed = true, tool = "ui_input", code = "bad_args", sample = long)
        guard.onExecuted("fp", failed = true, tool = "ui_input", code = "bad_args", sample = long)
        val hint = (guard.check("fp", false) as GuardVerdict.Blocked).hint
        val run = Regex("A+").find(hint)?.value?.length ?: 0
        assertTrue("摘要要截到 60 以内，实际连续 $run 个", run in 1..60)
        d.deleteRecursively()
    }

    check("没有坑图时 hint 逐字回退到原文案（存量场景零变化）") {
        // pits = null：子代理 / 桌宠 / harness 替身都是这条路径
        val guard = FailureGuard()
        repeat(2) { guard.onExecuted("fp", failed = true) }
        val v = guard.check("fp", duplicateInBatch = false) as GuardVerdict.Blocked
        assertEquals(
            "无坑图必须回退原文案，否则等于凭空改了所有存量场景的用户可见文本",
            "上次相同参数以失败告终，请改变参数或换一个工具后重试。",
            v.hint
        )
    }

    check("坑图再厚也不改判定：本轮没失败就放行（W-8 边界，读口新开也不破）") {
        val d = tmpDir("noreflow")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        repeat(50) { book.record("ui_click", "fp", "element_not_found", "{}") }
        assertTrue(
            "堆了 50 次历史坑，本轮第一次调用仍必须放行",
            guard.check("fp", duplicateInBatch = false) is GuardVerdict.Allow
        )
        guard.resetForTurn()
        assertTrue("回合重置后同样放行", guard.check("fp", false) is GuardVerdict.Allow)
        d.deleteRecursively()
    }

    check("拦截只看本轮次数：历史 50 次 + 本轮 1 次仍放行") {
        val d = tmpDir("turnonly")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        repeat(50) { book.record("ui_click", "fp", "x", "{}") }
        guard.onExecuted("fp", failed = true, tool = "ui_click", code = "x", sample = "{}")
        assertTrue("历史厚不等于该拦", guard.check("fp", false) is GuardVerdict.Allow)
        guard.onExecuted("fp", failed = true, tool = "ui_click", code = "x", sample = "{}")
        assertTrue("本轮到 2 次才拦", guard.check("fp", false) is GuardVerdict.Blocked)
        d.deleteRecursively()
    }

    // ---------- 包名：同一个「确认」不是同一个坑（2026-12-11） ----------
    check("两个 App 里的同名按钮是两个坑，hits 各自累加") {
        val d = tmpDir("pkg")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val wx = PitSite.of("ui_tap", confirm(), "com.tencent.mm")
        val tb = PitSite.of("ui_tap", confirm(), "com.taobao.taobao")
        repeat(2) { i ->
            guard.onExecuted("wx-$i", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = wx)
        }
        repeat(4) { i ->
            guard.onExecuted("tb-$i", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = tb)
        }
        assertEquals("必须是两条坑", 2, book.size())
        assertEquals("微信 2 次", 2, book.pitAt(wx)?.hits)
        assertEquals("淘宝 4 次", 4, book.pitAt(tb)?.hits)
        d.deleteRecursively()
    }

    check("带包名查不到时，绝不拿别的 App 的坑顶（预警宁可少说）") {
        val d = tmpDir("pkgmiss")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val wx = PitSite.of("ui_tap", confirm(), "com.tencent.mm")
        val tb = PitSite.of("ui_tap", confirm(), "com.taobao.taobao")
        repeat(5) { book.record("ui_tap", tb, "click_not_found", "确认") }
        repeat(2) {
            guard.onExecuted("wx-cur", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = wx)
        }
        val hint = (guard.check("wx-cur", false, site = wx) as GuardVerdict.Blocked).hint
        assertTrue("微信只错 2 次，就该说 2 次，实际：$hint", "历史累计失败 2 次" in hint)
        assertTrue("不能把淘宝的 5 次算进来，实际：$hint", "7 次" !in hint)
        d.deleteRecursively()
    }

    check("包名只拼在碰屏工具上：文件类与启动类不拼") {
        val f = JsonObject(emptyMap())
        assertEquals("写文件与前台无关", PitSite.of("write_file", f, "com.tencent.mm"), PitSite.of("write_file", f))
        assertEquals("启动失败时前台还是旧 App", PitSite.of("app_launch", f, "com.tencent.mm"), PitSite.of("app_launch", f))
        assertEquals("碰屏工具才拼", "com.tencent.mm/ui_tree#", PitSite.of("ui_tree", f, "com.tencent.mm"))
    }

    check("脏包名当没有：空串 / 无点 / 换行注入 / 自家包名") {
        val a = confirm()
        assertEquals("空串", "ui_tap#确认", PitSite.of("ui_tap", a, "  "))
        assertEquals("无点", "ui_tap#确认", PitSite.of("ui_tap", a, "android"))
        assertEquals("换行注入", "ui_tap#确认", PitSite.of("ui_tap", a, "com.x\nui_tap#确认"))
        assertEquals("自家包名先被抹掉", "", PitSite.withoutOwner("com.beichen.polaris", "com.beichen.polaris"))
        assertEquals("别家照常", "com.tencent.mm", PitSite.withoutOwner("com.tencent.mm", "com.beichen.polaris"))
    }

    check("超时路径不重算位置键：包名与页面必须是调用发起时那一份") {
        val src = File("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt").readText()
        val at = src.indexOf("val site = PitSite.of(")
        assertTrue("执行器必须算位置键", at >= 0)
        val window = src.substring(at, minOf(at + 240, src.length))
        assertTrue(
            "执行器必须把前台包名传给 PitSite.of——加了参数却不用，等于没改",
            "foregroundPackage()" in window
        )
        assertTrue(
            "页面段同理：算了页面却不传，等于还是 App 级",
            "foregroundPage()" in window
        )
        val start = src.indexOf("private fun timeoutOutcome(")
        assertTrue("找不到 timeoutOutcome", start >= 0)
        val body = src.substring(start).substringBefore("AgentLogger.w(")
        assertTrue(
            "timeoutOutcome 里不得再算位置键：写超时 600 秒后前台早换了，会把坑记到错的 App",
            "PitSite.of(" !in body
        )
        assertTrue(
            "调用点必须把发起时的 site 传进去",
            "System.currentTimeMillis() - start, site" in src
        )
    }

    check("装配点真的接上了：新鲜前台包名 + 自家过滤 + 页面类名") {
        // 这一条只能看源码：`ChatViewModel` 是唯一生产装配点，漏接的后果是坑图静默退回
        // 「跨 App 并坑」——不报错、不崩溃，只是预警又开始指错门牌。
        val wiring = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        assertTrue(
            "必须注入「新鲜」包名并过滤自家界面",
            "PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName)" in wiring
        )
        assertTrue(
            "页面类名必须走同一条新鲜度（foregroundClassFresh），不能读裸字段",
            "foregroundPage = { DeviceContextStore.foregroundClassFresh() }" in wiring
        )
        // 事件侧：类名真的从窗口事件传到 store。断在 store 里、事件不传，页面段永远是空。
        val svc = File("app/src/main/java/com/beichen/polaris/automation/AgentAccessibilityService.kt").readText()
        assertTrue(
            "无障碍事件必须把 className 传给 updateForeground",
            "event.className?.toString().orEmpty()" in svc
        )
    }

    // ---------- 页面特征：同一个 App 的两页不是同一个坑（2026-12-12） ----------
    check("同一 App 两页的同名按钮是两个坑，hits 各自累加") {
        val d = tmpDir("page")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val home = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.ui.LauncherUI")
        val pay = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.plugin.wallet.PayActivity")
        assertEquals("键形态", "com.tencent.mm/a:LauncherUI/ui_tap#确认", home)
        assertTrue("两页不能是同一个键", home != pay)
        repeat(2) { i ->
            guard.onExecuted("h-$i", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = home)
        }
        repeat(4) { i ->
            guard.onExecuted("p-$i", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = pay)
        }
        assertEquals("必须是两条坑", 2, book.size())
        assertEquals("首页 2 次", 2, book.pitAt(home)?.hits)
        assertEquals("支付页 4 次", 4, book.pitAt(pay)?.hits)
        d.deleteRecursively()
    }

    check("升级不失忆：页面级还没记录时，退回 App 级的老账并说明精度") {
        val d = tmpDir("pagefall")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val appLevel = PitSite.of("ui_tap", confirm(), "com.tencent.mm")
        repeat(5) { book.record("ui_tap", appLevel, "click_not_found", "确认") }

        // 本轮两次失败只记在本轮指纹上（site 传空），模拟「页面级记录还没写下」的那一刻：
        // 升级后第一次在同一按钮上出事，用户不该看到一个空坑图。
        repeat(2) {
            guard.onExecuted("cur", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = "")
        }
        val pageLevel = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.plugin.wallet.PayActivity")
        val hint = (guard.check("cur", false, site = pageLevel) as GuardVerdict.Blocked).hint
        assertTrue("必须看到 App 级的 5 次，实际：$hint", "历史累计失败 5 次" in hint)
        assertTrue("必须说清这是 App 级记录，实际：$hint", "不区分页面" in hint)
        d.deleteRecursively()
    }

    check("页面级一旦有记录就以页面级为准：不拿整个 App 的总数夸大") {
        val d = tmpDir("pageprecise")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        val appLevel = PitSite.of("ui_tap", confirm(), "com.tencent.mm")
        repeat(9) { book.record("ui_tap", appLevel, "click_not_found", "确认") }
        val pageLevel = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.plugin.wallet.PayActivity")
        repeat(2) {
            guard.onExecuted("cur", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = pageLevel)
        }
        val hint = (guard.check("cur", false, site = pageLevel) as GuardVerdict.Blocked).hint
        assertTrue("本页 2 次，就该说 2 次，实际：$hint", "历史累计失败 2 次" in hint)
        assertTrue("不能把别的页面的 9 次算到这一页，实际：$hint", "9 次" !in hint)
        d.deleteRecursively()
    }

    check("回退不跨 App：A 的页面查不到，也不能去查 B 的 App 级") {
        val d = tmpDir("pagecross")
        val book = PitBook(File(d, "pits.json"))
        val guard = FailureGuard(book)
        repeat(5) { book.record("ui_tap", PitSite.of("ui_tap", confirm(), "com.taobao.taobao"), "click_not_found", "确认") }
        val wxPage = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.ui.LauncherUI")
        repeat(2) {
            guard.onExecuted("cur", failed = true, tool = "ui_tap", code = "click_not_found", sample = "确认", site = wxPage)
        }
        val hint = (guard.check("cur", false, site = wxPage) as GuardVerdict.Blocked).hint
        assertTrue("只能是微信自己的 2 次，实际：$hint", "历史累计失败 2 次" in hint)
        d.deleteRecursively()
    }

    check("回退链只往粗走：页面 → App → 无 App，绝不加一段") {
        val page = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.plugin.wallet.PayActivity")
        val chain = PitSite.ancestors(page)
        assertEquals("三级", 3, chain.size)
        assertEquals("原键在最前", page, chain[0])
        assertEquals("第二级是 App 级", "com.tencent.mm/ui_tap#确认", chain[1])
        assertEquals("第三级是老键", "ui_tap#确认", chain[2])
        assertEquals("App 级只有两级", 2, PitSite.ancestors("com.tencent.mm/ui_tap#确认").size)
        assertEquals("老键只有一级", 1, PitSite.ancestors("ui_tap#确认").size)
        assertEquals("空键不产生候选", 0, PitSite.ancestors("").size)
    }

    check("锚点里的斜杠不被当成页面段（「转账/收款」不是页面）") {
        val key = "com.tencent.mm/ui_tap#转账/收款"
        val chain = PitSite.ancestors(key)
        assertEquals("只有两级：它本来就没有页面段", 2, chain.size)
        assertEquals("不能把后半截当工具", "ui_tap#转账/收款", chain[1])
        assertEquals("解析器同样不能切错", "ui_tap", PitDigest.site(key).tool)
        assertEquals("锚点完整保留", "转账/收款", PitDigest.site(key).anchor)
    }

    check("没有包名就不拼页面：同名 Activity 跨 App 不合并") {
        val a = confirm()
        assertEquals("无包名时与上一版逐字相同", "ui_tap#确认", PitSite.of("ui_tap", a, "", "com.x.ui.ChatActivity"))
        assertEquals("脏包名同理", "ui_tap#确认", PitSite.of("ui_tap", a, "android", "com.x.ui.ChatActivity"))
        assertEquals("写文件与页面无关", PitSite.of("write_file", a, "com.x", "com.x.ui.ChatActivity"), PitSite.of("write_file", a, "com.x"))
    }

    check("通用名不当页面：MainActivity 让键退回 App 级，而不是造一个假分组") {
        assertEquals("空", "", PitPage.of(""))
        assertEquals("空类名", "", PitPage.of("  "))
        assertEquals("通用名", "", PitPage.of("com.taobao.tao.TBMainActivity"))
        assertEquals("通用名（裸）", "", PitPage.of("MainActivity"))
        assertEquals("对话框也通用", "", PitPage.of("com.x.ui.ConfirmDialog"))
        assertEquals("系统容器", "", PitPage.of("android.widget.FrameLayout"))
        assertEquals("真页面照常", "a:Pay", PitPage.of("com.tencent.mm.plugin.wallet.PayActivity"))
        assertEquals("内部类只看外层", "a:ChattingUI", PitPage.of("com.tencent.mm.ui.ChattingUI\$1"))
        assertEquals("去后缀后与简名归一", PitPage.of("com.x.Pay"), PitPage.of("com.x.PayActivity"))
        assertEquals("脏值不认", "", PitPage.of("com.x" + Char(10) + "ui_tap#确认"))
    }

    check("界面能读懂页面键：tool/page 拆对，标题带上页面") {
        val key = "com.tencent.mm/a:Pay/ui_tap#确认"
        val site = PitDigest.site(key)
        assertEquals("包名", "com.tencent.mm", site.pkg)
        assertEquals("工具名不能把页面段吞进去", "ui_tap", site.tool)
        assertEquals("锚点", "确认", site.anchor)
        assertEquals("页面（不带 a: 前缀）", "Pay", site.page)
        val pit = Pit(key = key, tool = "ui_tap", code = "click_not_found", sample = "确认", hits = 3, firstAt = 0, lastAt = 0)
        val group = PitDigest.group(listOf(pit), 1_000_000L) { "微信" }
        assertEquals("仍按应用分组", "微信", group.first().appLabel)
        assertTrue("标题必须能区分页面，实际：${group.first().lines.first().title}",
            "「Pay」页" in group.first().lines.first().title)
    }

    check("跨设备合并按完整键：页面段参与去重（两页的坑不会并成一条）") {
        val d = tmpDir("pagport")
        val book = PitBook(File(d, "pits.json"))
        val home = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.ui.LauncherUI")
        val pay = PitSite.of("ui_tap", confirm(), "com.tencent.mm", "com.tencent.mm.plugin.wallet.PayActivity")
        repeat(2) { book.record("ui_tap", home, "click_not_found", "确认") }
        repeat(3) { book.record("ui_tap", pay, "click_not_found", "确认") }
        assertEquals("两条", 2, book.size())
        val merged = book.mergeAll(book.snapshot(), at = 5_000L)
        assertEquals("自己跟自己合并不该长出新条目", 2, merged.items.size)
        assertEquals("次数相加", 4, book.pitAt(home)?.hits)
        d.deleteRecursively()
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}

private fun confirm(): JsonObject = buildJsonObject {
    put("text", "确认")
    put("x", 540)
    put("y", 1200)
}
