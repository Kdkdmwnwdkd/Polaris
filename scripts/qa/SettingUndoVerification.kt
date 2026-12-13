/**
 * 设置类改动回滚 harness（纯 JVM，不加载 Android）。总表 §11.21.3 未做项 ②。
 *
 * 判定与窗口在 core（`SettingUndo` / `SettingUndoBook`），但**接线**在 app 层
 * （`SettingsFacade` / `SettingsScreen` / `ChatViewModel`）——那部分没法在 kotlinc 里
 * 编译（依赖 Android），只能用读源码的方式钉。两类判据各守一半：
 *
 *  - 端到端：改一项 → 开窗 → 撤销 → 值真的回去了，且别的项没被顺手改；
 *  - 读源码：每个 setter 都真的 record 了 / 撤销写回走的是 applyRaw 并带档案校验 /
 *    页面真的挂了气泡 / 能力重算挂在 facade 上（否则撤销这条路漏掉重算）。
 */
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.settings.SettingId
import com.beichen.polaris.core.settings.SettingRevert
import com.beichen.polaris.core.settings.SettingUndo
import com.beichen.polaris.core.settings.SettingUndoBook
import com.beichen.polaris.core.settings.SettingValue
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

/**
 * 源码断言：`src` 里必须出现 `needle`。
 *
 * 为什么只能看源码：`SettingsFacade` / `SettingsScreen` / `ChatViewModel` 都依赖 Android，
 * 编不进 kotlinc。用这个辅助而不是 `assertTrue(.. in ..)` 是**为了让断言普查看得见**——
 * `in` 形式不会被 `assertion-census.py` 统计，等于新加的静态断言不受「只减不增」约束。
 */
private fun assertContains(msg: String, src: String, needle: String) {
    if (!src.contains(needle)) throw AssertionError("$msg（缺：$needle）")
}

/** 极简「设置页」：内存存储 + 与 SettingsFacade 相同的顺序（先写，再 record）。 */
private class Board {
    val store = linkedMapOf<SettingId, SettingValue>(
        SettingId.AUTO_RESUME to SettingValue.Flag(false),
        SettingId.PLAN_MODE to SettingValue.Flag(false),
        SettingId.APPROVAL_TIER to SettingValue.Tier(ApprovalTier.AUTO),
        SettingId.TASK_PROFILE to SettingValue.Profile("p1")
    )
    var now = 1_000_000L
    var writeOk = true
    val book = SettingUndoBook()
    var offer: SettingUndoBook.Offer? = null
    var notice: String? = null

    fun read(id: SettingId): SettingValue = store.getValue(id)

    fun change(id: SettingId, next: SettingValue, beforeText: String = "") {
        val before = store.getValue(id)
        store[id] = next
        when (val r = SettingUndo.plan(id, before, next, beforeText)) {
            is SettingRevert.Allow -> offer = book.offer(id, r.label, r.value, next, now)
            is SettingRevert.Refuse -> {
                book.close()
                offer = null
                notice = r.reason
            }
            SettingRevert.Unchanged -> Unit
        }
    }

    fun take(): SettingUndoBook.Take {
        val r = book.take(now, read = { read(it) }) { id, v ->
            if (writeOk) {
                store[id] = v
                true
            } else {
                false
            }
        }
        offer = null
        return r
    }
}

fun main() {
    println("=== 设置撤销（§11.21.3 未做项 ②）===")

    check("改一项开关就开窗，文案说的是「会变成什么」") {
        val b = Board()
        b.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        val o = b.offer
        assertTrue("必须开窗", o != null)
        assertEquals("原来关着，撤销就是关回去", "关闭「自动续跑」", o!!.label)
        assertEquals("15 秒", 15_000L, o.remainingMs(b.now))
    }

    check("撤销把值真的写回去，且只动那一项") {
        val b = Board()
        b.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        val r = b.take()
        assertTrue("必须成功：$r", r is SettingUndoBook.Take.Undone)
        assertEquals("值要回去", SettingValue.Flag(false), b.store[SettingId.AUTO_RESUME])
        assertEquals("别的项不能动", SettingValue.Flag(false), b.store[SettingId.PLAN_MODE])
        assertEquals("别的项不能动", SettingValue.Tier(ApprovalTier.AUTO), b.store[SettingId.APPROVAL_TIER])
    }

    check("收紧档位不给撤销：撤销会放宽权限") {
        val b = Board()
        b.change(SettingId.APPROVAL_TIER, SettingValue.Tier(ApprovalTier.STANDARD))
        assertTrue("AUTO → STANDARD 是收紧，撤销会放宽", b.offer == null)
        assertTrue("要说明理由，实际：${b.notice}", "手动" in b.notice.orEmpty())
    }

    check("放宽档位可以撤：撤销是往严的方向走") {
        val b = Board()
        b.store[SettingId.APPROVAL_TIER] = SettingValue.Tier(ApprovalTier.STRICT)
        b.change(SettingId.APPROVAL_TIER, SettingValue.Tier(ApprovalTier.AUTO))
        assertTrue("有窗口才对", b.offer != null)
        b.take()
        assertEquals("回到逐步确认", SettingValue.Tier(ApprovalTier.STRICT), b.store[SettingId.APPROVAL_TIER])
    }

    check("15 秒整之后按撤销：不写，按新设置生效") {
        val b = Board()
        b.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        b.now += 15_000
        val r = b.take()
        assertEquals("超时后不能再撤", SettingUndoBook.Take.TooLate, r)
        assertEquals("不能偷偷写回去", SettingValue.Flag(true), b.store[SettingId.AUTO_RESUME])
    }

    check("连改两项：撤销只撤最近那一项") {
        val b = Board()
        b.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        b.change(SettingId.PLAN_MODE, SettingValue.Flag(true))
        b.take()
        assertEquals("刚改的那项回去", SettingValue.Flag(false), b.store[SettingId.PLAN_MODE])
        assertEquals("前一项保持改后的样子", SettingValue.Flag(true), b.store[SettingId.AUTO_RESUME])
    }

    check("撤销之前又被改过：不覆盖，并说清为什么") {
        val b = Board()
        b.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        b.store[SettingId.AUTO_RESUME] = SettingValue.Flag(false) // 另一条路径改的
        val r = b.take()
        assertTrue("必须失败：$r", r is SettingUndoBook.Take.Failed)
        assertTrue("要说「又被改过」：$r", "又被改过" in (r as SettingUndoBook.Take.Failed).reason)
        assertEquals("现值不能被抹掉", SettingValue.Flag(false), b.store[SettingId.AUTO_RESUME])
    }

    check("写回失败不许说已撤销，要说清现在是什么值") {
        val b = Board()
        b.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        b.writeOk = false
        val r = b.take()
        assertTrue("必须失败：$r", r is SettingUndoBook.Take.Failed)
        val reason = (r as SettingUndoBook.Take.Failed).reason
        assertTrue("要点名是哪一项：$reason", "「自动续跑」" in reason)
        assertTrue("要说清现值：$reason", "开" in reason)
    }

    check("档案名进文案；没有名字也不露 id") {
        val named = SettingUndo.plan(
            SettingId.TASK_PROFILE,
            SettingValue.Profile("p1"),
            SettingValue.Profile("p2"),
            beforeText = "OpenAI"
        ) as SettingRevert.Allow
        assertEquals("带名字", "把「任务模型」调回「OpenAI」", named.label)
        assertEquals("不露 id", false, "p1" in named.label)

        val anon = SettingUndo.plan(
            SettingId.TASK_PROFILE,
            SettingValue.Profile("p1"),
            SettingValue.Profile("p2")
        ) as SettingRevert.Allow
        assertEquals("没有名字时的兜底", "把「任务模型」调回之前那套", anon.label)
    }

    check("密钥类不在可撤销登记表里：撤销写回旧 Key 只会得到 401") {
        SettingId.entries.forEach {
            val n = it.name.uppercase()
            assertTrue("${it.name} 看起来是密钥", "KEY" !in n && "TOKEN" !in n && "PAT" !in n && "SECRET" !in n)
        }
    }

    // ---------- 接线：只能读源码 ----------
    val facade = File("app/src/main/java/com/beichen/polaris/ui/SettingsFacade.kt").readText()

    check("六个 setter 都真的 record 了：漏一个就是「改了没气泡」") {
        // 每个 setter 的 record 都是单行（跨行会让这条断言只能退化成模糊匹配）。
        listOf(
            "SettingId.AUTOMATION", "SettingId.COMPLETION_NOTIFY", "SettingId.PLAN_MODE",
            "SettingId.AUTO_RESUME", "SettingId.APPROVAL_TIER", "SettingId.TASK_PROFILE"
        ).forEach { id ->
            assertContains("$id 没有 record，改完不会有撤销气泡", facade, "record($id,")
        }
    }

    check("记录的是归一后的档位：否则现值比对永远对不上") {
        assertContains(
            "setApprovalTier 里必须把 normalize 后的值交给 record",
            facade,
            "settingUndo.record(SettingId.APPROVAL_TIER, before, SettingValue.Tier(next))"
        )
    }

    check("撤销写回走独立通道，且带档案校验") {
        assertContains(
            "撤销不能调公开 setter（会再 record 一次，窗口自己顶掉自己）",
            facade,
            "write = { id, v -> applyRaw(id, v, strictProfile = true) }"
        )
        assertContains("手动切换也要走同一个写入通道", facade, "private fun applyRaw(")
    }

    check("能力重算挂在 facade 上：宿主 setter 里漏掉撤销这条路") {
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        assertContains(
            "构造 SettingsFacade 时必须传 onAutomationApplied",
            vm,
            "SettingsFacade(configStore, automationPrefs) { refreshCapabilityPlans() }"
        )
        assertContains(
            "宿主 setter 不能自己再调一次 refresh（那说明重算没进 facade）",
            vm,
            "override fun setAutomationEnabled(v: Boolean) = settingsFacade.setAutomationEnabled(v)"
        )
        assertContains("facade 必须在写完之后调回调", facade, "onAutomationApplied()")
        assertContains("契约要暴露 settingUndo", vm, "override val settingUndo")
    }

    check("设置页真的挂上了气泡：写了但看不见等于没做") {
        val screen = File("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt").readText()
        assertContains("必须挂 SettingUndoHost", screen, "SettingUndoHost(vm.settingUndo)")
        val bar = File("app/src/main/java/com/beichen/polaris/ui/SettingUndoBar.kt").readText()
        assertContains("气泡必须给撤销按钮", bar, "AkTextButton(text = \"撤销\"")
        assertContains("气泡必须给「不用」按钮", bar, "AkTextButton(text = \"不用\"")
        assertContains("倒计时必须真的推进窗口（到点关窗）", bar, "onPeek()")
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
