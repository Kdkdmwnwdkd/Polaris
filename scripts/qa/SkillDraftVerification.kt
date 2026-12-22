/**
 * §11.17.5 harness：从办成的事里起草技能（SkillDraft 触发 / 抽象动作 / 打码 + SkillDraftBox 状态机 +
 * SkillDraftCollector 采集器 + 接线）。
 *
 * 单测钉纯判定细节；这里钉**端到端与「代码在、接线不在」**：
 *  - 行为：正常结束 + 三步动作 + 目标原话 → 起草一张；拒绝 / 照技能 / 子作用域 / 非 completed 不起草；
 *    抽象动作不含参数、打码幂等、草稿箱收下→试用→常用→停用→恢复、过期与上限；
 *    同步骤合并（留先起草的标题目标、合并记录按三次重算）、一次合并重复组、任意状态删除；
 *  - 接线（读源码）：core 三件零 Android 不落盘不加工具、采集器不读参数摘要；
 *    TurnObservers.production 装了采集器；ChatViewModel 的 send / regenerate 都递了目标原话；
 *    路由 / 组装根分支 / 设置入口 / 页面动作（含合并 / 删除）/ AppGraph 登记。
 */
import com.beichen.polaris.core.agent.PiiMask
import com.beichen.polaris.core.agent.SkillDraft
import com.beichen.polaris.core.agent.SkillDraftBox
import com.beichen.polaris.core.agent.SkillDraftCollector
import com.beichen.polaris.core.agent.TurnEvent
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

private fun started(turn: String, scope: String = "main") =
    TurnEvent.TurnStarted(turn, 0, 0L, 10, 60, scope)

private fun ok(turn: String, tool: String, scope: String = "main") =
    TurnEvent.ToolCallEnded(turn, 1, 1L, tool, "ok", false, 10L, "", scope)

private fun err(turn: String, tool: String, code: String = "boom") =
    TurnEvent.ToolCallEnded(turn, 1, 1L, tool, code, true, 10L, "", "main")

private fun ended(turn: String, status: String = "completed") =
    TurnEvent.TurnEnded(turn, 2, 100L, status, 3, "main")

fun main() {
    val t0 = 1_000_000L
    SkillDraftBox.reset()
    SkillDraftCollector.reset()
    SkillDraftCollector.clock = { t0 }

    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("SD-01 触发：正常结束 + 三步成功动作 + 目标原话 → 起草一张抽象草稿") {
        SkillDraftCollector.noteGoal("帮我在京东退掉订单 20261127001")
        SkillDraftCollector.onEvent(started("t1"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tree"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ended("t1", "completed"))
        val all = SkillDraftBox.snapshot()
        assertEquals("应起草一张", 1, all.size)
        assertEquals("标题来自目标原话（打码截断）", SkillDraft.titleOf("帮我在京东退掉订单 20261127001"), all[0].title)
        assertTrue("目标里的订单号已抹：${all[0].goal}", "20261127001" !in all[0].goal && "{数字}" in all[0].goal)
        assertEquals("步骤是抽象模板", listOf("点击界面上的一个控件", "在输入框里填【{内容}】", "点击界面上的一个控件"), all[0].steps)
        assertEquals("默认状态待收下", SkillDraftBox.Status.PENDING, all[0].status)
        assertEquals("30 天后过期", t0 + 2_592_000_000L, all[0].expiresAtMs)
    }

    check("SD-02 不起草的四种情形：不够三步 / 被拒确认 / 照技能办 / 没正常结束（含子作用域不算步）") {
        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        SkillDraftCollector.noteGoal("目标甲")
        SkillDraftCollector.onEvent(started("t2"))
        SkillDraftCollector.onEvent(ok("t2", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t2", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t2", "ui_tap", scope = "skill:foo"))
        SkillDraftCollector.onEvent(ended("t2", "completed"))
        assertTrue("两步动作 + 一步子作用域：不够三步不起草", SkillDraftBox.snapshot().isEmpty())

        SkillDraftCollector.noteGoal("目标乙")
        SkillDraftCollector.onEvent(started("t3"))
        repeat(3) { SkillDraftCollector.onEvent(ok("t3", "ui_tap")) }
        SkillDraftCollector.onEvent(err("t3", "ui_tap", SkillDraft.DENIED_CODE))
        SkillDraftCollector.onEvent(ended("t3", "completed"))
        assertTrue("被拒过确认：不起草", SkillDraftBox.snapshot().isEmpty())

        SkillDraftCollector.noteGoal("目标丙")
        SkillDraftCollector.onEvent(started("t4"))
        repeat(3) { SkillDraftCollector.onEvent(ok("t4", "ui_tap")) }
        SkillDraftCollector.onEvent(ok("t4", "use_skill"))
        SkillDraftCollector.onEvent(ended("t4", "completed"))
        assertTrue("照着已有技能办成：不起草（防自我繁殖）", SkillDraftBox.snapshot().isEmpty())

        SkillDraftCollector.noteGoal("目标丁")
        SkillDraftCollector.onEvent(started("t5"))
        repeat(3) { SkillDraftCollector.onEvent(ok("t5", "ui_tap")) }
        SkillDraftCollector.onEvent(ended("t5", "cancelled"))
        assertTrue("被停止：不起草", SkillDraftBox.snapshot().isEmpty())
    }

    check("SD-03 抽象动作：看一眼就走的返回 null；动作只给占位符；打码换掉卡号/金额/引号/数字且幂等") {
        assertEquals("ui_tree 不算动作", null, SkillDraft.abstractStep("ui_tree"))
        assertEquals("ui_input 只留占位符", "在输入框里填【{内容}】", SkillDraft.abstractStep("ui_input"))
        assertTrue("未知工具兜底带工具名", "mystery_x" in SkillDraft.abstractStep("mystery_x").orEmpty())
        val once = SkillDraft.scrub("给「张三」转 ￥500 卡 6222021234567894")
        assertTrue("引号值已换：$once", "张三" !in once && "{值}" in once)
        assertTrue("金额已换：$once", "500" !in once && "{金额}" in once)
        assertTrue("卡号已换：$once", "6222021234567894" !in once && PiiMask.CARD_MASK in once)
        assertEquals("打码幂等", once, SkillDraft.scrub(once))
    }

    check("SD-04 草稿箱：收下→试用→办成一次→常用；最近三次两次不灵自动停用；恢复后重新计数") {
        SkillDraftBox.reset()
        val a = (SkillDraftBox.offer("退单", "退单", listOf("打开应用【{应用}】", "点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        assertTrue("待收下不记使用", SkillDraftBox.recordUse(a.id, true) == null)
        assertEquals("收下进试用中", SkillDraftBox.Status.TRIAL, (SkillDraftBox.accept(a.id, t0 + 1) as SkillDraftBox.Decide.Accepted).draft.status)
        assertEquals("办成一次转常用", SkillDraftBox.Status.COMMON, SkillDraftBox.recordUse(a.id, true)?.status)
        SkillDraftBox.recordUse(a.id, false)
        SkillDraftBox.recordUse(a.id, false)
        SkillDraftBox.recordUse(a.id, false)
        val retired = SkillDraftBox.find(a.id)
        assertEquals("最近三次两次不灵 → 停用", SkillDraftBox.Status.RETIRED, retired?.status)
        assertEquals("停用后不记使用", null, SkillDraftBox.recordUse(a.id, true))
        val back = SkillDraftBox.restore(a.id)
        assertEquals("恢复回常用（曾办成过）", SkillDraftBox.Status.COMMON, back?.status)
        assertEquals("恢复清空使用计数", 0, back?.uses?.size)
    }

    check("SD-05 草稿箱：30 天过期边界、满了不收新的、同名去重") {
        SkillDraftBox.reset()
        val first = (SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        assertTrue("同名未停用判重", SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0 + 1) is SkillDraftBox.Offer.Duplicate)
        assertTrue("差 1 毫秒还能收下", SkillDraftBox.accept(first.id, first.expiresAtMs - 1) is SkillDraftBox.Decide.Accepted)
        val second = (SkillDraftBox.offer("乙", "乙", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        assertTrue("到点就过期", SkillDraftBox.accept(second.id, second.expiresAtMs) is SkillDraftBox.Decide.Expired)
        assertEquals("过期那张移出列表", null, SkillDraftBox.find(second.id))
        SkillDraftBox.reset()
        for (i in 1..SkillDraft.MAX_DRAFTS) {
            assertTrue("第 $i 张能进", SkillDraftBox.offer("目标$i", "目标$i", listOf("点击界面上的一个控件"), t0 + i) is SkillDraftBox.Offer.Added)
        }
        assertTrue("第 21 张被拒", SkillDraftBox.offer("目标21", "目标21", listOf("点击界面上的一个控件"), t0 + 21) is SkillDraftBox.Offer.Full)
        assertEquals("旧的 20 张一张不少", 20, SkillDraftBox.snapshot().size)
    }

    check("SD-11 合并：步骤逐条相同才合并、留先起草的标题目标；步骤不同拒绝") {
        SkillDraftBox.reset()
        val a = (SkillDraftBox.offer("退单甲", "帮我退单甲", listOf("点A", "点B"), t0) as SkillDraftBox.Offer.Added).draft
        val b = (SkillDraftBox.offer("退单乙", "帮我退单乙", listOf("点A", "点B"), t0 + 5) as SkillDraftBox.Offer.Added).draft
        assertEquals("同步骤两张算一组重复", 1, SkillDraftBox.duplicateGroups().size)
        val m = SkillDraftBox.merge(a.id, b.id)
        assertTrue("步骤相同能合并", m is SkillDraftBox.Merge.Merged)
        val kept = (m as SkillDraftBox.Merge.Merged).kept
        assertEquals("保留先起草的 id", a.id, kept.id)
        assertEquals("标题取早的", "退单甲", kept.title)
        assertEquals("目标取早的", "帮我退单甲", kept.goal)
        assertEquals("只剩一张", 1, SkillDraftBox.snapshot().size)
        assertEquals("重复组清空", 0, SkillDraftBox.duplicateGroups().size)
        val c = (SkillDraftBox.offer("另一件", "另一件", listOf("点C"), t0 + 6) as SkillDraftBox.Offer.Added).draft
        assertTrue("步骤不同不能合并", SkillDraftBox.merge(a.id, c.id) is SkillDraftBox.Merge.NotSame)
        assertEquals("拒绝后两张都在", 2, SkillDraftBox.snapshot().size)
    }

    check("SD-12 合并重复与删除：所有重复组一次并掉、任何状态都能永久删除、不存在返回 false") {
        SkillDraftBox.reset()
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点A"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.offer("乙", "乙", listOf("点A"), t0 + 1)
        SkillDraftBox.offer("丙", "丙", listOf("点A"), t0 + 2)
        val d = (SkillDraftBox.offer("丁", "丁", listOf("点D"), t0 + 3) as SkillDraftBox.Offer.Added).draft
        assertEquals("一次并掉 2 张", 2, SkillDraftBox.mergeDuplicates(t0 + 4))
        assertEquals("剩最早的甲与另一件事丁", listOf("甲", "丁"), SkillDraftBox.snapshot().map { it.title })
        assertEquals("再点返回 0", 0, SkillDraftBox.mergeDuplicates(t0 + 5))
        SkillDraftBox.accept(a.id, t0 + 6)
        SkillDraftBox.recordUse(a.id, true)
        assertTrue("已收下的也能删", SkillDraftBox.delete(a.id))
        assertEquals("删掉不在了", null, SkillDraftBox.find(a.id))
        assertTrue("不存在的返回 false", !SkillDraftBox.delete(99999L))
        assertEquals("剩下的不受影响", listOf(d.id), SkillDraftBox.snapshot().map { it.id })
    }

    check("SD-13 用中修正与 App 维度：同 App 办成但步骤不同 → 修订版待收下；收下才替换并保留记录") {
        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        val skill = (SkillDraftBox.offer("退单", "在京东退单", listOf("点击界面上的一个控件", "在输入框里填【{内容}】"), t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(skill.id, t0 + 1)
        SkillDraftCollector.noteGoal("在京东退单", "com.jd.app")
        SkillDraftCollector.onEvent(started("tr1"))
        SkillDraftCollector.onEvent(ok("tr1", "ui_tap"))
        SkillDraftCollector.onEvent(ok("tr1", "ui_input"))
        SkillDraftCollector.onEvent(ok("tr1", "ui_input"))
        SkillDraftCollector.onEvent(ended("tr1", "completed"))
        val all = SkillDraftBox.snapshot()
        assertEquals("多一张修订版", 2, all.size)
        val rev = all.first { it.id != skill.id }
        assertEquals("修订版待收下", SkillDraftBox.Status.PENDING, rev.status)
        assertEquals("指向原技能", skill.id, rev.revisionOf)
        assertEquals("归属原 App", "com.jd.app", rev.appPkg)
        assertEquals("原技能办成转常用", SkillDraftBox.Status.COMMON, SkillDraftBox.find(skill.id)?.status)
        assertTrue("收下修订版", SkillDraftBox.accept(rev.id, t0 + 2) is SkillDraftBox.Decide.Accepted)
        val replaced = SkillDraftBox.snapshot().single()
        assertEquals("原 id 不动", skill.id, replaced.id)
        assertEquals("步骤已换", rev.steps, replaced.steps)
        assertEquals("记录保留", listOf(true), replaced.uses)
    }

    // ---------------------------------------------------------------- 读源码
    println("--- 读源码 ---")

    check("SD-06 core 契约：三件零 Android / 状态机不直接碰文件（落盘在 SkillDraftStore）/ 不加工具 / 采集器不读参数摘要") {
        for (f in listOf("SkillDraft.kt", "SkillDraftBox.kt", "SkillDraftCollector.kt")) {
            val src = read("core/src/main/java/com/beichen/polaris/core/agent/$f")
            assertTrue("$f 不得 import Android：有 android. 引用", "import android." !in src && "android.content" !in src)
            assertTrue("$f 不得直接碰文件：出现 File/SharedPreferences", "java.io.File" !in src && "SharedPreferences" !in src && "java.nio.file" !in src)
            assertTrue("$f 不得加工具/改注册表", "ToolRegistry" !in src && "ToolCatalog" !in src && "register(" !in src)
            assertTrue("$f 须为零 import 或仅白名单依赖（不引 IntentEcho/tools）", "IntentEcho" !in src)
        }
        val collector = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraftCollector.kt")
        assertTrue("采集器不许读参数摘要（argsSummary 不在输入里）", "argsSummary" !in collector)
        assertTrue("采集器只认主执行线（scope 过滤）", "RunScope.MAIN" in collector)
        val box = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraftBox.kt")
        assertTrue("offer 里强制打码（标题 + 步骤 + 目标，至少 3 处 scrub 调用）", countOf(box, "SkillDraft.scrub(") >= 3)
        val draft = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraft.kt")
        assertTrue("scrub 必须复用 PiiMask 的卡号/身份证口径", "PiiMask.mask(s)" in draft)
    }

    check("SD-07 装配：TurnObservers.production 把采集器装进复合观察者") {
        val src = read("core/src/main/java/com/beichen/polaris/core/agent/TurnObservers.kt")
        assertTrue("production 必须装 SkillDraftCollector", "CompositeTurnObserver(LoggingTurnObserver(), NdjsonTurnObserver(), SkillDraftCollector)" in src)
        assertEquals("装配点只出现一次", 1, countOf(src, "SkillDraftCollector"))
    }

    check("SD-08 入口：send 与 regenerate 都把目标原话与前台包名递给采集器，且在起跑之前") {
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertEquals("两处入口各递一次", 2, countOf(vm, "SkillDraftCollector.noteGoal("))
        val sendAt = vm.indexOf("override fun send()")
        val sendNote = vm.indexOf("SkillDraftCollector.noteGoal(text, PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName))")
        assertTrue("send 里有 noteGoal(text, 前台包名)", sendAt >= 0 && sendNote > sendAt)
        val sendStart = vm.indexOf("generation.start(", sendAt)
        assertTrue("noteGoal 必须在起跑（generation.start）之前", sendStart > sendNote)
        val regenAt = vm.indexOf("override fun regenerate()")
        val regenNote = vm.indexOf("SkillDraftCollector.noteGoal(userText, PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName))")
        assertTrue("regenerate 里也有 noteGoal(userText, 前台包名)", regenAt >= 0 && regenNote > regenAt)
    }

    check("SD-09 界面：路由、组装根分支、设置入口、页面动作（收下 / 不要 / 恢复 / 合并 / 删除）、不持 ViewModel") {
        val dest = read("app/src/main/java/com/beichen/polaris/ui/AppDest.kt")
        assertTrue("路由枚举有 SKILL_DRAFTS", "SKILL_DRAFTS(\"skill-drafts\"" in dest)
        val scaffold = read("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
        assertTrue("组装根有 SKILL_DRAFTS 分支", "AppDest.SKILL_DRAFTS -> SkillDraftScreen()" in scaffold)
        val settings = read("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt")
        assertTrue("设置页有入口", "onNavigate(AppDest.SKILL_DRAFTS)" in settings)
        val page = read("app/src/main/java/com/beichen/polaris/ui/SkillDraftScreen.kt")
        assertTrue("页面能收下", "SkillDraftBox.accept(" in page)
        assertTrue("页面能不要", "SkillDraftBox.dismiss(" in page)
        assertTrue("页面能恢复", "SkillDraftBox.restore(" in page)
        assertTrue("页面能合并重复", "SkillDraftBox.mergeDuplicates(" in page)
        assertTrue("页面能删除", "SkillDraftBox.delete(" in page)
        assertTrue("进页面先扫过期", "SkillDraftBox.sweep(" in page)
        assertTrue("页面说明修订版与 App 归属", "修订版" in page && "appPkg" in page)
        assertTrue("页面不持 ChatViewModel（R14 窄接口）", "ChatViewModel" !in page)
    }

    check("SD-10 登记：AppGraph 把草稿箱与采集器都登记成 Global（resetAll 才清得掉）") {
        val g = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("SkillDraftBox 登记", "name = \"SkillDraftBox\"" in g && "reset = { SkillDraftBox.reset() }" in g)
        assertTrue("SkillDraftCollector 登记", "name = \"SkillDraftCollector\"" in g && "reset = { SkillDraftCollector.reset() }" in g)
    }

    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
