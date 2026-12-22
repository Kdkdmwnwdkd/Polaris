/**
 * §11.17.5 第三格 harness：技能草稿落盘（SkillDraftStore + SkillDraftBox.attach/save 接线）。
 *
 * 单测钉逐条判定；这里钉端到端与「代码在、接线不在」：
 *  - 行为：四种状态落盘后重启认回、id 接着发；每次变动（offer/accept/recordUse/restore/
 *    dismiss/sweep）都写盘；30 天边界与过期待收下不复活；坏文件 / 版本 / 坏记录 / 读回打码；
 *    待收下 20 与总量 80 的上限；写盘失败不崩。
 *  - 接线（读源码）：SkillDraftStore 零 Android 且经 AtomicJsonFile（不裸 writeText）；
 *    SkillDraftBox 每次变动后 saveLocked、reset 断开不删文件；ChatViewModel 构造期 attach
 *    到 filesDir/skill-drafts.json 且仍 2785 行；草稿页文案说清落盘 / 重启仍在 / 不进备份；
 *    AppGraph 仍登记草稿箱与采集器（store 是无状态 class，不新增单例）。
 */
import com.beichen.polaris.core.agent.PiiMask
import com.beichen.polaris.core.agent.SkillDraft
import com.beichen.polaris.core.agent.SkillDraftBox
import com.beichen.polaris.core.agent.SkillDraftStore
import java.io.File
import java.nio.file.Files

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

private fun assertFalse(msg: String, cond: Boolean) {
    if (cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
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

private val steps = listOf("打开应用【{应用}】", "点击界面上的一个控件", "在输入框里填【{内容}】")

private fun rec(
    id: Long,
    status: String = "PENDING",
    title: String = "题$id",
    goal: String = "目标$id",
    stepsJson: String = "\"点击界面上的一个控件\"",
    createdAt: Long = 1_000_000L,
    expiresAt: Long = 1_000_000L + SkillDraft.TTL_MS,
    usesJson: String = "[]",
    ever: Boolean = false
): String =
    """{"id":$id,"title":"$title","goal":"$goal","steps":[$stepsJson],""" +
        """"createdAtMs":$createdAt,"expiresAtMs":$expiresAt,"status":"$status",""" +
        """"uses":$usesJson,"everSucceeded":$ever}"""

fun main() {
    val t0 = 1_000_000L
    val ttl = SkillDraft.TTL_MS
    val dir = Files.createTempDirectory("qa-skill-store").toFile()
    var seq = 0
    fun freshFile(): File = File(dir, "store-${seq++}.json")
    fun offer(title: String, at: Long = t0): SkillDraftBox.Draft =
        (SkillDraftBox.offer(title, "目标是$title", steps, at) as SkillDraftBox.Offer.Added).draft

    println("--- 行为 ---")

    check("SS-01 往返：四种状态落盘后重启认回，目标/步骤/记录都在，id 接着最大 id 发") {
        val file = freshFile()
        SkillDraftBox.reset()
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        val p = offer("待收下")
        val trial = offer("试用中", t0 + 1)
        SkillDraftBox.accept(trial.id, t0 + 2)
        val common = offer("常用", t0 + 3)
        SkillDraftBox.accept(common.id, t0 + 4)
        SkillDraftBox.recordUse(common.id, true)
        val retired = offer("已停用", t0 + 5)
        SkillDraftBox.accept(retired.id, t0 + 6)
        repeat(3) { SkillDraftBox.recordUse(retired.id, false) }

        assertTrue("文件写出且非空", file.isFile && file.length() > 0)
        SkillDraftBox.reset()
        assertEquals("reset 只清内存", 0, SkillDraftBox.snapshot().size)
        val n = SkillDraftBox.attach(SkillDraftStore(file), t0 + 10)
        assertEquals("认回四张", 4, n)
        val all = SkillDraftBox.snapshot()
        assertEquals("按 id 升序", listOf(1L, 2L, 3L, 4L), all.map { it.id })
        assertEquals(
            "状态都回来",
            listOf(
                SkillDraftBox.Status.PENDING,
                SkillDraftBox.Status.TRIAL,
                SkillDraftBox.Status.COMMON,
                SkillDraftBox.Status.RETIRED
            ),
            all.map { it.status }
        )
        assertEquals("步骤原样", steps, all[0].steps)
        assertEquals("目标原样", "目标是待收下", all[0].goal)
        assertEquals("过期时刻原样", p.expiresAtMs, all[0].expiresAtMs)
        assertEquals("常用记着办成", listOf(true), all[2].uses)
        assertEquals("停用记着三次失败", listOf(false, false, false), all[3].uses)
        assertTrue("曾办成", all[2].everSucceeded && !all[3].everSucceeded)
        assertEquals("新草稿 id 接着发", 5L, offer("重启后的新草稿", t0 + 11).id)
    }

    check("SS-02 每次变动在重启后都成立：offer/accept/recordUse/restore/dismiss 落盘、sweep 由读回同条件丢") {
        val file = freshFile()
        fun load(now: Long = t0): List<SkillDraftBox.Draft> {
            SkillDraftBox.reset()
            SkillDraftBox.attach(SkillDraftStore(file), now)
            return SkillDraftBox.snapshot()
        }
        SkillDraftBox.reset()
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        val a = offer("甲")
        assertEquals("offer 落盘", 1, load().size)
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        SkillDraftBox.accept(a.id, t0 + 1)
        assertEquals("accept 落盘", SkillDraftBox.Status.TRIAL, load()[0].status)
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        SkillDraftBox.recordUse(a.id, true)
        assertEquals("recordUse 落盘", listOf(true), load()[0].uses)
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        repeat(3) { SkillDraftBox.recordUse(a.id, false) }
        assertEquals("退役落盘", SkillDraftBox.Status.RETIRED, load()[0].status)
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        SkillDraftBox.restore(a.id)
        assertEquals("恢复落盘", SkillDraftBox.Status.COMMON, load()[0].status)

        SkillDraftBox.attach(SkillDraftStore(file), t0)
        val b = offer("乙", t0 + 2)
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        SkillDraftBox.dismiss(b.id, t0 + 3)
        assertEquals("不要的那张落盘也移除", listOf(a.id), load().map { it.id })

        SkillDraftBox.attach(SkillDraftStore(file), t0)
        val c = offer("丙", t0 + 4)
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        assertEquals("扫掉一张过期的待收下", 1, SkillDraftBox.sweep(t0 + 4 + ttl))
        val after = load(t0 + 4 + ttl)
        assertEquals("sweep 后重读：过期的丙没了、常用还在", listOf(a.id), after.map { it.id })
        assertTrue("被移走的不是刚收下的那张", c.id != a.id)
    }

    check("SS-03 30 天边界：过期待收下重启不复活（差 1ms 可读），试用与常用不看过期") {
        val file = freshFile()
        SkillDraftBox.reset()
        SkillDraftBox.attach(SkillDraftStore(file), t0)
        val p = offer("待收下")
        val trial = offer("试用中", t0 + 1)
        SkillDraftBox.accept(trial.id, t0 + 2)

        SkillDraftBox.reset()
        SkillDraftBox.attach(SkillDraftStore(file), p.expiresAtMs - 1)
        assertEquals("差 1ms 两张都在", listOf(p.id, trial.id), SkillDraftBox.snapshot().map { it.id })
        SkillDraftBox.reset()
        SkillDraftBox.attach(SkillDraftStore(file), p.expiresAtMs)
        assertEquals("到点即过期，只剩试用中", listOf(trial.id), SkillDraftBox.snapshot().map { it.id })
    }

    check("SS-04 坏文件不挡 / 坏记录逐条丢 / 读回重新打码：裸卡号进不了内存") {
        val bad = freshFile().apply { writeText("not json") }
        SkillDraftBox.reset()
        assertEquals("坏 JSON 当空表", 0, SkillDraftBox.attach(SkillDraftStore(bad), t0))
        assertTrue("内存为空", SkillDraftBox.snapshot().isEmpty())
        assertEquals("坏文件不替用户删", "not json", bad.readText())

        val wrongVer = freshFile().apply { writeText("""{"version":9,"drafts":[${rec(1)}]}""") }
        SkillDraftBox.reset()
        assertEquals("版本不对当空表", 0, SkillDraftBox.attach(SkillDraftStore(wrongVer), t0))

        val card = "6222021234567894"
        val mixed = freshFile().apply {
            writeText(
                """{"version":1,"drafts":[""" +
                    listOf(
                        rec(5, "COMMON", usesJson = "[true]"),
                        rec(1, "FUTURE_STATUS"),
                        rec(0, "PENDING"),
                        rec(2, "PENDING", title = "   "),
                        rec(3, "PENDING", stepsJson = "\"   \""),
                        rec(4, "PENDING", title = "转卡$card", goal = "给「张三」转 ￥500，卡 $card",
                            stepsJson = "\"在输入框里填【$card】\""),
                        rec(4, "TRIAL")
                    ).joinToString(",") +
                    "]}"
            )
        }
        SkillDraftBox.reset()
        assertEquals("只留 4 与 5，按 id 排", 2, SkillDraftBox.attach(SkillDraftStore(mixed), t0))
        val all = SkillDraftBox.snapshot()
        assertEquals("合法两条", listOf(4L, 5L), all.map { it.id })
        assertEquals("重复 id 留第一条（待收下）", SkillDraftBox.Status.PENDING, all[0].status)
        val d = all[0]
        assertFalse("标题裸卡号被遮", card in d.title)
        assertFalse("目标裸卡号被遮", card in d.goal)
        assertFalse("步骤裸卡号被遮", card in d.steps.joinToString())
        assertFalse("引号里的姓名被遮", "张三" in d.goal)
        assertTrue("用的是 PiiMask 同一遮法", PiiMask.CARD_MASK in d.goal)
        assertEquals("与手算 scrub 一致", SkillDraft.scrub("给「张三」转 ￥500，卡 $card", SkillDraft.GOAL_MAX), d.goal)
    }

    check("SS-05 上限与写失败：待收下留早的 20；总量先丢旧停用；写盘失败照常起草") {
        val manyPending = freshFile().apply {
            writeText("""{"version":1,"drafts":[${(1L..23L).joinToString(",") { rec(it, "PENDING") }}]}""")
        }
        SkillDraftBox.reset()
        assertEquals("待收下最多 20 张", 20, SkillDraftBox.attach(SkillDraftStore(manyPending), t0))
        assertEquals("留早的 1..20", (1L..20L).toList(), SkillDraftBox.snapshot().map { it.id })
        assertTrue("没被收下的一律不改状态", SkillDraftBox.snapshot().all { it.status == SkillDraftBox.Status.PENDING })

        val huge = freshFile().apply {
            val rows = (1L..30L).map { rec(it, "COMMON") } + (31L..90L).map { rec(it, "RETIRED") }
            writeText("""{"version":1,"drafts":[${rows.joinToString(",")}]}""")
        }
        SkillDraftBox.reset()
        assertEquals("总量截到 80", 80, SkillDraftBox.attach(SkillDraftStore(huge), t0))
        val kept = SkillDraftBox.snapshot()
        assertTrue("在用的 30 张全保住", (1L..30L).all { id -> kept.any { it.id == id } })
        assertFalse("最旧的已停用被丢", kept.any { it.id == 31L })
        assertEquals("最新的已停用保住", 90L, kept.last().id)

        // 写盘失败（目标是目录）：不崩，内存态照常
        val asDir = File(dir, "not-a-file").apply { mkdirs() }
        SkillDraftBox.reset()
        assertEquals("指向目录当空表", 0, SkillDraftBox.attach(SkillDraftStore(asDir), t0))
        val d = offer("照常起草")
        assertTrue("照常收下", SkillDraftBox.accept(d.id, t0 + 1) is SkillDraftBox.Decide.Accepted)
        assertEquals("内存状态照常推进", SkillDraftBox.Status.TRIAL, SkillDraftBox.snapshot().single().status)
    }

    // ---------------------------------------------------------------- 读源码
    println("--- 读源码 ---")

    check("SS-06 core 契约：SkillDraftStore 零 Android、走 AtomicJsonFile、版本与上限常量在") {
        val src = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraftStore.kt")
        assertTrue("不得 import Android", "import android." !in src)
        assertTrue("不碰 SharedPreferences / java.nio", "SharedPreferences" !in src && "java.nio" !in src)
        assertTrue("原子写走 AtomicJsonFile", "AtomicJsonFile.write(file, payload)" in src)
        assertTrue("读源码里不得出现 writeText 写盘", "writeText" !in src)
        assertTrue("版本常量存在（2）且兼容最旧 1", "const val VERSION: Int = 2" in src && "const val MIN_VERSION: Int = 1" in src)
        assertTrue("读回也打码（题/步/目标三处都在）", "val title = SkillDraft.scrub(r.title, SkillDraft.TITLE_MAX)" in src &&
            "goal = SkillDraft.scrub(r.goal, SkillDraft.GOAL_MAX)" in src &&
            "SkillDraft.scrub(it, SkillDraft.STEP_MAX)" in src)
        assertTrue("写盘前也打码（题/步/目标三处都在）", "title = SkillDraft.scrub(d.title, SkillDraft.TITLE_MAX)" in src &&
            "goal = SkillDraft.scrub(d.goal, SkillDraft.GOAL_MAX)" in src)
        assertTrue("两处合计 6 处 scrub", countOf(src, "SkillDraft.scrub(") >= 6)
        assertTrue("读回按版本范围校验（兼容 v1 旧档）", "parsed.version !in MIN_VERSION..VERSION" in src)
        assertTrue("新字段读回校准", "SkillDraft.cleanPkg(r.appPkg)" in src && "r.revisionOf > 0L && r.revisionOf != r.id" in src)
        assertTrue("过期待收下丢弃", "SkillDraftBox.Status.PENDING && nowMs >= r.expiresAtMs" in src)
        assertTrue("总量封顶复用草稿箱规则", "SkillDraftBox.capTotal(" in src)
        assertTrue("上限常量来自 SkillDraft", "MAX_KEPT" in read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraft.kt"))
    }

    check("SS-07 SkillDraftBox 接线：attach 幂等且推进 nextId，每次变动后 saveLocked，sweep 不写盘，reset 只断开") {
        val src = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraftBox.kt")
        assertTrue("attach 存在且按实例幂等", "fun attach(store: SkillDraftStore, nowMs: Long): Int" in src && "if (this.store === store) return items.size" in src)
        assertTrue("attach 推进 nextId", "nextId = maxOf(nextId, (loaded.maxOfOrNull { it.id } ?: 0L) + 1)" in src)
        assertTrue("saveLocked 覆盖所有变动（offer 含修订/accept 含修订/dismiss/recordUse/restore/merge/delete + 定义）", countOf(src, "saveLocked()") >= 16)
        assertTrue("offer 加了新草稿后写盘", "publish()\n        saveLocked()\n        Offer.Added(d)" in src)
        assertTrue("accept 后写盘", "publish()\n        saveLocked()\n        Decide.Accepted(u)" in src)
        assertTrue("dismiss 后写盘", "publish()\n        saveLocked()\n        Decide.Dismissed(d)" in src)
        assertTrue("recordUse 后写盘", "publish()\n        saveLocked()\n        evolved" in src)
        assertTrue("restore 后写盘", "publish()\n        saveLocked()\n        back" in src)
        assertTrue("sweep 不单独写盘（读回同条件会丢）", "fun sweep(nowMs: Long): Int = synchronized(lock) { sweepLocked(nowMs) }" in src)
        assertTrue("reset 断开落盘（store = null）", "store = null" in src)
        assertTrue("reset 不碰磁盘（无 delete() 调用、不引 File）", ".delete()" !in src && "java.io.File" !in src)
        assertTrue("reset 的 KDoc 仍含 AppGraph", "AppGraph" in src.substringBefore("fun reset()"))
    }

    check("SS-08 应用接线：ChatViewModel 构造期 attach 到 filesDir/skill-drafts.json，行数仍 2785") {
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue("attach 被调用", "SkillDraftBox.attach(" in vm)
        assertTrue("文件落在 filesDir/skill-drafts.json", "SkillDraftStore(File(app.filesDir, \"skill-drafts.json\"))" in vm)
        assertTrue("attach 在属性初始化期（构造即接盘，不等打开草稿页）", "private val skillDraftLoaded = com.beichen.polaris.core.agent.SkillDraftBox.attach(" in vm)
        assertEquals("ChatViewModel 行数仍为 2785（冻结上限）", 2785, vm.trimEnd('\n').lines().size)
    }

    check("SS-09 草稿页文案：说清落盘 / 重启仍在 / 不进备份 / 总量 80，不持 ViewModel") {
        val page = read("app/src/main/java/com/beichen/polaris/ui/SkillDraftScreen.kt")
        assertTrue("页尾文案说重启后仍在", "重启后仍在" in page)
        assertTrue("说清不进备份", "不进备份" in page)
        assertTrue("说清总量 80", "总量最多 80 张" in page)
        assertFalse("不再说只在本次打开期间存在", "只在这次打开 App 期间存在" in page)
        assertFalse("页面不持 ChatViewModel（R14 窄接口）", "ChatViewModel" in page)
    }

    check("SS-10 登记与单例边界：AppGraph 仍登记草稿箱/采集器，落盘 Store 是不持状态的 class") {
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 仍登记草稿箱", "name = \"SkillDraftBox\"" in graph)
        assertTrue("AppGraph 仍登记采集器", "name = \"SkillDraftCollector\"" in graph)
        val storeSrc = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraftStore.kt")
        assertTrue("Store 是 class（无状态、每实例指文件，不必进 AppGraph）", "class SkillDraftStore(private val file: File)" in storeSrc)
        assertFalse("Store 不是 object", "object SkillDraftStore" in storeSrc)
        val boxSrc = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraftBox.kt")
        assertTrue("capTotal 是草稿箱的纯函数", "fun capTotal(drafts: List<Draft>): List<Draft>" in boxSrc)
    }

    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
