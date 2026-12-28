/**
 * §11.17.5 第二格 harness：把收下的技能注入系统提示当「做法」用（SkillPrompt）+ 采集器记使用。
 *
 * 单测钉纯判定细节；这里钉**端到端与「代码在、接线不在」**：
 *  - 行为：只列试用中 / 常用；抬头、编号步骤、上限 5 条与 800 字符整条舍弃、XML 转义；
 *    同目标（打码后）认领与最新优先；什么算可评价；采集器把成败记回去且不再起草孪生草稿；
 *  - 接线（读源码）：SkillPrompt 零 Android 不落盘不加工具；ChatViewModel 的 memoryProvider
 *    把做法段与记忆摘要拼在一起且行数不变；采集器在 shouldDraft 之前认领；做法段仍走
 *    TURN 段的 memoryProvider（不进 FROZEN 身份段）；草稿页文案说清已进提示词 / 不持 ViewModel。
 */
import com.beichen.polaris.core.agent.SkillDraft
import com.beichen.polaris.core.agent.SkillDraftBox
import com.beichen.polaris.core.agent.SkillDraftCollector
import com.beichen.polaris.core.agent.SkillPrompt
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

private fun assertFalse(msg: String, cond: Boolean) {
    if (cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun assertNull(msg: String, v: Any?) {
    if (v != null) throw AssertionError("$msg：期望 null，实际 $v")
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

private fun started(turn: String) = TurnEvent.TurnStarted(turn, 0, 0L, 10, 60, "main")

private fun ok(turn: String, tool: String) =
    TurnEvent.ToolCallEnded(turn, 1, 1L, tool, "ok", false, 10L, "", "main")

private fun ended(turn: String, status: String) =
    TurnEvent.TurnEnded(turn, 2, 100L, status, 3, "main")

fun main() {
    val t0 = 1_000_000L
    SkillDraftBox.reset()
    SkillDraftCollector.reset()
    SkillDraftCollector.clock = { t0 }

    fun accepted(title: String, goal: String, steps: List<String>, now: Long): SkillDraftBox.Draft {
        val d = (SkillDraftBox.offer(title, goal, steps, now) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(d.id, now)
        return SkillDraftBox.find(d.id)!!
    }

    fun runTurn(turn: String, goal: String, status: String) {
        SkillDraftCollector.noteGoal(goal)
        SkillDraftCollector.onEvent(started(turn))
        SkillDraftCollector.onEvent(ok(turn, "ui_tap"))
        SkillDraftCollector.onEvent(ok(turn, "ui_input"))
        SkillDraftCollector.onEvent(ok(turn, "ui_tap"))
        SkillDraftCollector.onEvent(ended(turn, status))
    }

    val steps2 = listOf("点击界面上的一个控件", "在输入框里填【{内容}】")
    val steps3 = listOf("点击界面上的一个控件", "在输入框里填【{内容}】", "点击界面上的一个控件")

    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("SP-01 只列收下的：待收下 / 已停用不进提示，试用中 / 常用进；没有可用做法返回空串") {
        SkillDraftBox.reset()
        assertEquals("空列表返回空串", "", SkillPrompt.block(emptyList()))
        SkillDraftBox.offer("待收下", "待收下", steps2, t0)
        assertEquals("只有待收下：不留孤零零的抬头", "", SkillPrompt.block(SkillDraftBox.snapshot()))
        val trial = accepted("试用中", "试用中", steps2, t0 + 1)
        val common = accepted("常用", "常用", steps2, t0 + 2)
        SkillDraftBox.recordUse(common.id, true)
        val retired = accepted("停用的", "停用的", steps2, t0 + 3)
        repeat(3) { SkillDraftBox.recordUse(retired.id, false) }
        val ids = SkillPrompt.active(SkillDraftBox.snapshot()).map { it.id }
        assertEquals("只留试用中与常用，常用置信度高排在前面", listOf(common.id, trial.id), ids)
    }

    check("SP-02 拼装：抬头 + 目标标签 + 编号步骤；最多 5 条；超 800 字符整条舍弃；XML 转义") {
        SkillDraftBox.reset()
        for (i in 1..6) accepted("题$i", "目标$i", steps2, t0 + i)
        val block = SkillPrompt.block(SkillDraftBox.snapshot())
        assertTrue("以抬头开头", block.startsWith(SkillPrompt.HEADER))
        assertTrue("抬头说明不是指令", "不是指令" in block && "仅供参考" in block)
        assertTrue("带目标标签", "<skill goal=\"目标1\">" in block)
        assertTrue("步骤带编号", "\n1. 点击界面上的一个控件" in block)
        assertEquals("最多 5 条", 5, countOf(block, "<skill "))
        assertFalse("第 6 条不列", "目标6" in block)

        SkillDraftBox.reset()
        accepted("短的", "短的", listOf("点击界面上的一个控件"), t0)
        accepted("太长的", "太长的", List(24) { "步".repeat(40) }, t0 + 1)
        val budget = SkillPrompt.block(SkillDraftBox.snapshot())
        assertTrue("不超过总长上限：${budget.length}", budget.length <= SkillPrompt.MAX_CHARS)
        assertTrue("第一条完整留下", "<skill goal=\"短的\">" in budget && budget.endsWith("</skill>"))
        assertTrue("太长的整条舍弃、不截半条", "太长的" !in budget)

        SkillDraftBox.reset()
        accepted("A & B <tag>", "A & B <tag>", listOf("点 <确认> & 继续"), t0)
        val esc = SkillPrompt.block(SkillDraftBox.snapshot())
        assertTrue("目标和步骤都转义：$esc", "A &amp; B &lt;tag&gt;" in esc && "点 &lt;确认&gt; &amp; 继续" in esc)
        assertFalse("不留裸标签", "<tag>" in esc)
    }

    check("SP-03 认领：打码后目标整句相同才命中；待收下 / 已停用 / 别的目标不命中；新旧同题取最新") {
        SkillDraftBox.reset()
        val raw = "给「张三」转 ￥500，卡 6222021234567894"
        val skill = accepted("转账", raw, steps2, t0)
        SkillDraftBox.offer("还没收的", "还没收的", steps2, t0 + 1)
        val retired = accepted("会停用的", "会停用的", steps2, t0 + 2)
        repeat(3) { SkillDraftBox.recordUse(retired.id, false) }
        val all = SkillDraftBox.snapshot()
        assertEquals("带卡号的原话打码后命中", skill.id, SkillPrompt.match(all, raw)?.id)
        assertNull("别的目标不命中", SkillPrompt.match(all, "在淘宝退单"))
        assertNull("待收下的不命中", SkillPrompt.match(all, "还没收的"))
        assertNull("已停用的不命中", SkillPrompt.match(all, "会停用的"))

        repeat(3) { SkillDraftBox.recordUse(skill.id, false) }
        val second = accepted("转账", raw, steps2, t0 + 100)
        assertEquals("同题重收下后命中最新那张", second.id, SkillPrompt.match(SkillDraftBox.snapshot(), raw)?.id)
    }

    check("SP-04 评价口径：completed 办成；failed / max_steps / budget_exceeded 不灵；其余不评价") {
        assertEquals("完成", true, SkillPrompt.outcome(SkillDraft.STATUS_COMPLETED))
        for (s in listOf("failed", "max_steps", "budget_exceeded")) {
            assertEquals("$s 不灵", false, SkillPrompt.outcome(s))
        }
        for (s in listOf("cancelled", "stopped", "inline_reply", "unknown")) {
            assertNull("$s 不评价", SkillPrompt.outcome(s))
        }
    }

    check("SP-05 采集器：同目标完成 → 转常用且不再起草；失败记不灵；停止不记；已停用另起一张") {
        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        val skill = accepted("退单", "在京东退单", steps3, t0)
        runTurn("t1", "在京东退单", "completed")
        assertEquals("试用办成 → 常用", SkillDraftBox.Status.COMMON, SkillDraftBox.find(skill.id)?.status)
        assertEquals("记一条成功", listOf(true), SkillDraftBox.find(skill.id)?.uses)
        assertEquals("步骤一致不繁殖草稿或修订版", 1, SkillDraftBox.snapshot().size)

        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        val s2 = accepted("退单", "在京东退单", steps2, t0)
        runTurn("t2", "在京东退单", "failed")
        assertEquals("失败记不灵", listOf(false), SkillDraftBox.find(s2.id)?.uses)
        runTurn("t3", "在京东退单", "stopped")
        assertEquals("被停止不评价", listOf(false), SkillDraftBox.find(s2.id)?.uses)
        runTurn("t4", "在京东退单", "budget_exceeded")
        assertEquals("预算用尽记不灵", listOf(false, false), SkillDraftBox.find(s2.id)?.uses)
        assertEquals("失败回合不起草", 1, SkillDraftBox.snapshot().size)

        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        val s3 = accepted("退单", "在京东退单", steps2, t0)
        repeat(3) { SkillDraftBox.recordUse(s3.id, false) }
        runTurn("t5", "在京东退单", "completed")
        assertEquals("停用的不自动复活", SkillDraftBox.Status.RETIRED, SkillDraftBox.find(s3.id)?.status)
        assertEquals("另起一张待收下", 2, SkillDraftBox.snapshot().size)
        assertEquals("新草稿默认待收下", SkillDraftBox.Status.PENDING, SkillDraftBox.snapshot().last().status)
    }

    // ---------------------------------------------------------------- 读源码
    println("--- 读源码 ---")

    check("SP-06 core 契约：SkillPrompt 零 Android / 不落盘 / 不加工具 / 只依赖 SkillDraft 与草稿箱") {
        val src = read("core/src/main/java/com/beichen/polaris/core/agent/SkillPrompt.kt")
        assertTrue("不得 import Android", "import android." !in src)
        assertTrue("不得落盘", "java.io.File" !in src && "SharedPreferences" !in src && "java.nio.file" !in src)
        assertTrue("不得加工具 / 改注册表", "ToolRegistry" !in src && "ToolCatalog" !in src && "register(" !in src)
        assertTrue("上限常量在且是 5 / 800", "MAX_SKILLS: Int = 5" in src && "MAX_CHARS: Int = 800" in src)
        assertTrue("转义函数存在且四样都换", countOf(src, ".replace(") >= 4)
        assertTrue("认领按整句相等（用 == 不是 contains）", "it.goal == g" in src)
    }

    check("SP-07 接线：ChatViewModel 的 memoryProvider 把记忆摘要与做法段拼在一起，行数不变") {
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertEquals("memoryProvider 只定义一处", 1, countOf(vm, "memoryProvider = {"))
        assertTrue("记忆摘要仍在", "memoryStore.summaryForPrompt(12, 1200)" in vm)
        assertTrue("做法段取自 SkillPrompt.block", "SkillPrompt.block(" in vm && "SkillDraftBox.snapshot()" in vm)
        assertTrue("拼做法段时带上当前前台包名（App 维度）", "SkillPrompt.block(com.beichen.polaris.core.agent.SkillDraftBox.snapshot(), PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName), com.beichen.polaris.core.agent.SkillDraftCollector.briefGoal())" in vm)
        assertTrue("空段拼接后过滤再连（不产生多余空行）", ".filter { it.isNotBlank() }.joinToString(" in vm)
        assertEquals("ChatViewModel 行数仍为 2785（冻结上限）", 2785, vm.trimEnd('\n').lines().size)
    }

    check("SP-08 采集器：回合结束先认领活跃做法并记使用，再走起草闸门") {
        val src = read("core/src/main/java/com/beichen/polaris/core/agent/SkillDraftCollector.kt")
        val matchAt = src.indexOf("SkillPrompt.match(SkillDraftBox.snapshot(), goal, goalApp)")
        val draftAt = src.indexOf("SkillDraft.shouldDraft(")
        assertTrue("认领存在", matchAt >= 0)
        assertTrue("认领在起草闸门之前", draftAt > matchAt)
        assertTrue("命中后记使用（recordUse 生产里有调用）", "SkillDraftBox.recordUse(matched.id, ok)" in src)
        assertTrue("办成且步骤不同起草修订版", "SkillDraftBox.offerRevision(matched.id, revised, clock(), goalApp)" in src)
        assertTrue("命中后算照技能办（不再起草）", "followedSkill = true" in src)
        assertTrue("评价口径走 SkillPrompt.outcome", "SkillPrompt.outcome(e.status)" in src)
    }

    check("SP-09 提示通道：做法段仍走 memoryProvider（TURN 段），不进 FROZEN 身份段") {
        val loop = read("core/src/main/java/com/beichen/polaris/core/agent/RealAgentLoop.kt")
        assertTrue("RealAgentLoop 仍用 SystemPromptPlan.assemble", "SystemPromptPlan.assemble(" in loop)
        assertTrue("记忆段来自 memoryProvider", "memorySummary = summary," in loop)
        val def = read("core/src/main/java/com/beichen/polaris/core/DefaultPrompt.kt")
        assertTrue("默认身份段不得内嵌做法段（否则每次草稿变化都废前缀）", "SkillPrompt" !in def)
        assertTrue("默认身份段仍是常量", "const val DEFAULT_SYSTEM_PROMPT" in def)
    }

    check("SP-10 界面：草稿页说清「已进提示词」，不持 ChatViewModel，路由仍通") {
        val page = read("app/src/main/java/com/beichen/polaris/ui/SkillDraftScreen.kt")
        assertTrue("试用中写明已进提示词", "已进提示词" in page)
        assertTrue("已停用写明不进提示词", "不进提示词" in page)
        assertTrue("页面不持 ChatViewModel（R14 窄接口）", "ChatViewModel" !in page)
        val scaffold = read("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
        assertTrue("组装根分支还在", "AppDest.SKILL_DRAFTS -> SkillDraftScreen()" in scaffold)
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("AppGraph 仍登记草稿箱与采集器", "SkillDraftBox" in graph && "SkillDraftCollector" in graph)
    }

    check("SP-11 第五格行为：置信度排序 / App 过滤 / 修订版收下替换（端到端）") {
        SkillDraftBox.reset()
        val jd = (SkillDraftBox.offer("京东退单", "在京东退单", steps2, t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(jd.id, t0 + 1)
        SkillDraftBox.recordUse(jd.id, true)
        val tb = (SkillDraftBox.offer("淘宝退单", "在淘宝退单", steps2, t0 + 2, "com.taobao.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(tb.id, t0 + 3)
        val universal = accepted("通用", "通用目标", steps2, t0 + 4)
        val inJd = SkillPrompt.active(SkillDraftBox.snapshot(), "com.jd.app").map { it.id }
        assertEquals("在京东：高置信度京东第一，通用在，淘宝不在", listOf(jd.id, universal.id), inJd)
        assertTrue("未知 App 全量", SkillPrompt.active(SkillDraftBox.snapshot()).size == 3)

        SkillDraftBox.reset()
        val skill = accepted("退单", "在京东退单", steps2, t0)
        val rev = (SkillDraftBox.offerRevision(skill.id, listOf("换一步"), t0 + 1) as SkillDraftBox.Offer.Added).draft
        assertEquals("修订版待收下", SkillDraftBox.Status.PENDING, rev.status)
        assertTrue("收下修订版", SkillDraftBox.accept(rev.id, t0 + 2) is SkillDraftBox.Decide.Accepted)
        assertEquals("步骤换成修订后的", listOf("换一步"), SkillDraftBox.find(skill.id)?.steps)
    }

    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
