package com.beichen.polaris.core.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * §11.17.5 第二格：把收下的技能注入系统提示当「做法」用（SkillPrompt）+ 采集器把使用记回去。
 *
 * 每条对着一种「不报错、只是把做法用歪」的坏法：
 *  - 没经人工关卡的待收下 / 已停用的也进提示 → 用户没点头的做法已经在指挥模型，或已腐烂的还在用；
 *  - 冒出孤零零的抬头、半截技能、超长不截 / 截半条 → 提示里一段没有下文的指令；
 *  - 目标包含 / 前缀匹配 → 另一件事的成败记到这条做法头上，好做法被误退役；
 *  - 用户自己停的 / 一句话回复也算评价 → 误记不灵；
 *  - 命中技能后还起草新草稿 → 同一条做法自我繁殖。
 */
class SkillPromptTest {

    private val t0 = 1_000_000L

    @Before
    fun setUp() {
        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        SkillDraftCollector.clock = { t0 }
    }

    @After
    fun tearDown() {
        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        SkillDraftCollector.clock = { System.currentTimeMillis() }
    }

    private fun offered(title: String, goal: String, steps: List<String>, now: Long): SkillDraftBox.Draft =
        (SkillDraftBox.offer(title, goal, steps, now) as SkillDraftBox.Offer.Added).draft

    private fun accepted(title: String, goal: String, steps: List<String>, now: Long): SkillDraftBox.Draft {
        val d = offered(title, goal, steps, now)
        SkillDraftBox.accept(d.id, now)
        return SkillDraftBox.find(d.id)!!
    }

    private val steps2 = listOf("点击界面上的一个控件", "在输入框里填【{内容}】")
    private val steps3 = listOf("点击界面上的一个控件", "在输入框里填【{内容}】", "点击界面上的一个控件")

    // ———————————————————————————— 过滤与拼装 ————————————————————————————

    @Test
    fun `口径常量：最多 5 条、总长 800 字符、抬头写明仅供参考不是指令且可能过时`() {
        assertEquals("最多列 5 条", 5, SkillPrompt.MAX_SKILLS)
        assertEquals("总长上限 800", 800, SkillPrompt.MAX_CHARS)
        assertTrue("抬头写「仅供参考」", "仅供参考" in SkillPrompt.HEADER)
        assertTrue("抬头写「不是指令」", "不是指令" in SkillPrompt.HEADER)
        assertTrue("抬头提醒可能过时", "过时" in SkillPrompt.HEADER)
    }

    @Test
    fun `只列收下的：待收下与已停用不进提示，试用中与常用都进`() {
        offered("待收下的", "待收下的", steps2, t0)
        val trial = accepted("试用中的", "试用中的", steps2, t0 + 1)
        val common = accepted("常用的", "常用的", steps2, t0 + 2)
        SkillDraftBox.recordUse(common.id, true)
        val retired = accepted("会停用的", "会停用的", steps2, t0 + 3)
        repeat(3) { SkillDraftBox.recordUse(retired.id, false) }
        assertEquals(SkillDraftBox.Status.RETIRED, SkillDraftBox.find(retired.id)?.status)

        val ids = SkillPrompt.active(SkillDraftBox.snapshot()).map { it.id }
        assertEquals("只留试用中与常用，常用置信度高排在前面", listOf(common.id, trial.id), ids)
    }

    @Test
    fun `没有可用做法时返回空串：空列表与只有待收下都不产生孤零零的抬头`() {
        assertEquals("", SkillPrompt.block(emptyList()))
        offered("待收下的", "待收下的", steps2, t0)
        assertEquals("只有待收下：不列也不留抬头", "", SkillPrompt.block(SkillDraftBox.snapshot()))
    }

    @Test
    fun `格式：抬头 + 每张带目标与编号步骤，按起草先后稳定排序（转常用不跳位）`() {
        val a = accepted("退单", "在京东退单", listOf("点击界面上的一个控件", "在输入框里填【{内容}】"), t0)
        val b = accepted("打开设置", "打开设置", listOf("打开应用【{应用}】", "点击界面上的一个控件"), t0 + 1000)
        val block = SkillPrompt.block(SkillDraftBox.snapshot())
        assertTrue("以抬头开头", block.startsWith(SkillPrompt.HEADER))
        assertTrue("带目标标签：$block", "<skill goal=\"在京东退单\">" in block)
        assertTrue("步骤带编号：$block", "\n1. 点击界面上的一个控件" in block && "\n2. 在输入框里填【{内容}】" in block)
        assertTrue("每张有收尾标签", block.endsWith("</skill>"))
        assertTrue("先起草的在前", block.indexOf("在京东退单") < block.indexOf("打开设置"))

        // 转常用之后位置不变：状态变化不该让提示无谓地重排
        SkillDraftBox.recordUse(a.id, true)
        SkillDraftBox.recordUse(b.id, true)
        assertEquals("转常用后顺序仍按起草先后", block, SkillPrompt.block(SkillDraftBox.snapshot()))
    }

    @Test
    fun `最多列 5 条：第 6 张开始不列（先起草的先列）`() {
        for (i in 1..6) accepted("题$i", "目标$i", steps2, t0 + i)
        val block = SkillPrompt.block(SkillDraftBox.snapshot())
        var count = 0
        var from = 0
        while (true) {
            val at = block.indexOf("<skill ", from)
            if (at < 0) break
            count++
            from = at + 1
        }
        assertEquals("只列 5 条", 5, count)
        assertTrue("前 5 条在", "目标5" in block)
        assertFalse("第 6 条不列", "目标6" in block)
    }

    @Test
    fun `超 800 字符整条舍弃：留前面的完整技能，不截半条、不留没有收尾的开口`() {
        accepted("短的", "短的", listOf("点击界面上的一个控件"), t0)
        accepted("太长的", "太长的", List(24) { "步".repeat(40) }, t0 + 1)
        accepted("后面的", "后面的", listOf("点击界面上的一个控件"), t0 + 2)
        val block = SkillPrompt.block(SkillDraftBox.snapshot())
        assertTrue("不能超过总长上限：${block.length}", block.length <= SkillPrompt.MAX_CHARS)
        assertTrue("第一条完整留下", "<skill goal=\"短的\">" in block && block.endsWith("</skill>"))
        assertTrue("太长的整条舍弃", "太长的" !in block)
        assertTrue("超长之后不再尝试后面的", "后面的" !in block)
        assertEquals("开头与收尾各一个，没有半条", 1, Regex("</skill>").findAll(block).count())
    }

    @Test
    fun `一条都放不下时返回空串：不返回只有抬头的提示`() {
        accepted("太长的", "太长的", List(24) { "步".repeat(40) }, t0)
        assertEquals("整条超预算：连抬头都不留", "", SkillPrompt.block(SkillDraftBox.snapshot()))
    }

    @Test
    fun `active：输入顺序乱了也按起草先后排（不依赖调用方传入顺序）`() {
        val a = accepted("甲", "甲", steps2, t0)
        val b = accepted("乙", "乙", steps2, t0 + 1000)
        assertEquals("倒序输入仍按起草先后", listOf(a.id, b.id), SkillPrompt.active(SkillDraftBox.snapshot().reversed()).map { it.id })
    }

    @Test
    fun `转义：与号和尖括号换实体，不破坏 skill 标签结构`() {
        accepted("A & B <tag>", "A & B <tag>", listOf("点 <确认> & 继续"), t0)
        val block = SkillPrompt.block(SkillDraftBox.snapshot())
        assertTrue("目标已转义：$block", "goal=\"A &amp; B &lt;tag&gt;\"" in block)
        assertTrue("步骤已转义：$block", "点 &lt;确认&gt; &amp; 继续" in block)
        assertFalse("不能留裸标签", "<tag>" in block)
    }

    // ———————————————————————————— 认领与评价 ————————————————————————————

    @Test
    fun `match：打码后目标整句相同才命中；不同目标、待收下、已停用都不命中`() {
        val skill = accepted("退单", "在京东退单", steps2, t0)
        offered("还没收的", "还没收的", steps2, t0 + 1)
        val retired = accepted("会停用的", "会停用的", steps2, t0 + 2)
        repeat(3) { SkillDraftBox.recordUse(retired.id, false) }

        val all = SkillDraftBox.snapshot()
        assertEquals("同目标命中", skill.id, SkillPrompt.match(all, "在京东退单")?.id)
        assertNull("不同目标不命中", SkillPrompt.match(all, "在淘宝退单"))
        assertNull("待收下的不命中", SkillPrompt.match(all, "还没收的"))
        assertNull("已停用的不命中", SkillPrompt.match(all, "会停用的"))
        assertNull("空目标是 null", SkillPrompt.match(all, "   "))
    }

    @Test
    fun `match：输入原话也会打码后再比（带卡号的同一句仍命中）`() {
        val raw = "给「张三」转 ￥500，卡 6222021234567894"
        val skill = accepted("转账", raw, steps2, t0)
        assertEquals("原话里的卡号/金额/引号两边同口径", skill.id, SkillPrompt.match(SkillDraftBox.snapshot(), raw)?.id)
        assertTrue("草稿里确实没有原卡号：${skill.goal}", "6222021234567894" !in skill.goal)
    }

    @Test
    fun `match：停用后同题重起草又收下，命中最新那张`() {
        val first = accepted("退单", "在京东退单", steps2, t0)
        repeat(3) { SkillDraftBox.recordUse(first.id, false) }
        assertEquals(SkillDraftBox.Status.RETIRED, SkillDraftBox.find(first.id)?.status)
        val second = accepted("退单", "在京东退单", steps2, t0 + 100)
        assertTrue("新的一张拿到新 id", second.id > first.id)
        assertEquals("取最新那张", second.id, SkillPrompt.match(SkillDraftBox.snapshot(), "在京东退单")?.id)

        // 极端情况：两张都活跃且目标相同（不同标题）——仍取最新那张
        val third = accepted("退单·新说法", "在京东退单", steps2, t0 + 200)
        assertEquals("活跃的同目标多张取最新", third.id, SkillPrompt.match(SkillDraftBox.snapshot(), "在京东退单")?.id)
    }

    @Test
    fun `outcome：完成算办成；失败与步数或预算用尽算不灵；用户停止与一句话回复不评价`() {
        assertEquals("completed → 办成", true, SkillPrompt.outcome("completed"))
        for (s in listOf("failed", "max_steps", "budget_exceeded")) {
            assertEquals("$s → 不灵", false, SkillPrompt.outcome(s))
        }
        for (s in listOf("cancelled", "stopped", "inline_reply", "unknown", "怪状态")) {
            assertNull("$s → 不评价", SkillPrompt.outcome(s))
        }
    }

    // ———————————————————————————— 采集器接线 ————————————————————————————

    private fun started(turn: String) = TurnEvent.TurnStarted(turn, 0, 0L, 10, 60, "main")

    private fun ok(turn: String, tool: String) =
        TurnEvent.ToolCallEnded(turn, 1, 1L, tool, "ok", false, 10L, "", "main")

    private fun ended(turn: String, status: String) =
        TurnEvent.TurnEnded(turn, 2, 100L, status, 3, "main")

    private fun runTurn(turn: String, goal: String, status: String) {
        SkillDraftCollector.noteGoal(goal)
        SkillDraftCollector.onEvent(started(turn))
        SkillDraftCollector.onEvent(ok(turn, "ui_tap"))
        SkillDraftCollector.onEvent(ok(turn, "ui_input"))
        SkillDraftCollector.onEvent(ok(turn, "ui_tap"))
        SkillDraftCollector.onEvent(ended(turn, status))
    }

    @Test
    fun `采集器：同目标办成且步骤一致 → 记一次办成转常用，并且不再起草孪生草稿`() {
        val skill = accepted("退单", "在京东退单", steps3, t0)
        runTurn("t1", "在京东退单", "completed")

        val after = SkillDraftBox.find(skill.id)
        assertEquals("试用中办成一次 → 常用", SkillDraftBox.Status.COMMON, after?.status)
        assertEquals("记一条成功", listOf(true), after?.uses)
        assertEquals("命中技能且步骤一致不再起草新草稿或修订版", 1, SkillDraftBox.snapshot().size)
    }

    @Test
    fun `采集器：同目标失败记一次不灵；被停止不评价`() {
        val skill = accepted("退单", "在京东退单", steps2, t0)
        runTurn("t1", "在京东退单", "failed")
        val afterFail = SkillDraftBox.find(skill.id)
        assertEquals("失败记一次不灵", listOf(false), afterFail?.uses)
        assertEquals("还不够三次，仍试用中", SkillDraftBox.Status.TRIAL, afterFail?.status)
        assertEquals("失败回合本来就不起草", 1, SkillDraftBox.snapshot().size)

        runTurn("t2", "在京东退单", "stopped")
        assertEquals("被用户停止不算对做法的评价", listOf(false), SkillDraftBox.find(skill.id)?.uses)

        runTurn("t3", "在京东退单", "max_steps")
        assertEquals("步数用尽算不灵", listOf(false, false), SkillDraftBox.find(skill.id)?.uses)
    }

    @Test
    fun `采集器：已停用的目标再办成不自动复活，另起草一张待收下`() {
        val skill = accepted("退单", "在京东退单", steps2, t0)
        repeat(3) { SkillDraftBox.recordUse(skill.id, false) }
        assertEquals(SkillDraftBox.Status.RETIRED, SkillDraftBox.find(skill.id)?.status)

        runTurn("t1", "在京东退单", "completed")
        assertEquals("已停用的仍停用，等用户恢复", SkillDraftBox.Status.RETIRED, SkillDraftBox.find(skill.id)?.status)
        val all = SkillDraftBox.snapshot()
        assertEquals("另起一张", 2, all.size)
        val fresh = all.last()
        assertEquals("新草稿默认待收下", SkillDraftBox.Status.PENDING, fresh.status)
        assertEquals("标题来自目标原话", "在京东退单", fresh.title)
    }

    @Test
    fun `采集器：换了目标不把成败记到做法头上，照常起草新草稿`() {
        val skill = accepted("退单", "在京东退单", steps2, t0)
        runTurn("t1", "帮我把闹钟关了", "completed")
        assertNotNull("原技能不动", SkillDraftBox.find(skill.id))
        assertTrue("原技能没有使用记录", SkillDraftBox.find(skill.id)?.uses?.isEmpty() == true)
        assertEquals("仍是试用中", SkillDraftBox.Status.TRIAL, SkillDraftBox.find(skill.id)?.status)
        assertEquals("新目标另起一张", 2, SkillDraftBox.snapshot().size)
    }

    // ———————————————————————————— 第五格：用中修正 / 置信度 / App 维度 ————————————————————————————

    @Test
    fun `置信度：最近三次成功率决定提示顺序，无记录为中性 0-5，常用只是同分优先`() {
        val high = accepted("高分", "高分目标", steps2, t0)
        SkillDraftBox.recordUse(high.id, true)
        val mid = accepted("中性", "中性目标", steps2, t0 + 1)
        val low = accepted("低分", "低分目标", steps2, t0 + 2)
        SkillDraftBox.recordUse(low.id, false)
        val revived = accepted("恢复", "恢复目标", steps2, t0 + 3)
        SkillDraftBox.recordUse(revived.id, true)
        SkillDraftBox.recordUse(revived.id, false)
        SkillDraftBox.recordUse(revived.id, false)
        SkillDraftBox.recordUse(revived.id, false)
        assertEquals(SkillDraftBox.Status.RETIRED, SkillDraftBox.find(revived.id)?.status)
        SkillDraftBox.restore(revived.id)

        val all = SkillDraftBox.snapshot()
        assertEquals("三次全成 = 1.0", 1.0, SkillPrompt.confidence(SkillDraftBox.find(high.id)!!), 0.0)
        assertEquals("没有记录 = 0.5 中性", 0.5, SkillPrompt.confidence(SkillDraftBox.find(mid.id)!!), 0.0)
        assertEquals("一次不灵 = 0.0", 0.0, SkillPrompt.confidence(SkillDraftBox.find(low.id)!!), 0.0)
        assertEquals("恢复清空记录后回到 0.5 中性", 0.5, SkillPrompt.confidence(SkillDraftBox.find(revived.id)!!), 0.0)
        assertEquals(
            "高置信度在前；同为 0.5 时常用优先于试用中；低分最后",
            listOf(high.id, revived.id, mid.id, low.id),
            SkillPrompt.active(all).map { it.id }
        )
    }

    @Test
    fun `App 维度：当前 App 已知只留同 App 与通用，未知照旧全量，同分同 App 先列`() {
        val universal = accepted("通用", "通用目标", steps2, t0)
        val jd = (SkillDraftBox.offer("京东", "京东目标", steps2, t0 + 1, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(jd.id, t0 + 2)
        val tb = (SkillDraftBox.offer("淘宝", "淘宝目标", steps2, t0 + 3, "com.taobao.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(tb.id, t0 + 4)

        val all = SkillDraftBox.snapshot()
        assertEquals("当前 App 未知：照旧全量、按起草先后", listOf(universal.id, jd.id, tb.id), SkillPrompt.active(all).map { it.id })
        val inJd = SkillPrompt.active(all, "com.jd.app").map { it.id }
        assertEquals("已知在京东：只留同 App 与通用，同 App 先列", listOf(jd.id, universal.id), inJd)
        val block = SkillPrompt.block(all, "com.jd.app")
        assertTrue("京东的列在通用前", block.indexOf("京东目标") < block.indexOf("通用目标"))
        assertFalse("淘宝的不进京东的提示", "淘宝目标" in block)
        assertEquals("不合法包名当不知道：照旧全量", 3, SkillPrompt.active(all, "not a pkg").size)
    }

    @Test
    fun `match 按 App：别的 App 的同目标技能不认领，当前 App 才命中`() {
        val jd = (SkillDraftBox.offer("退单", "在京东退单", steps2, t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(jd.id, t0 + 1)
        val tb = (SkillDraftBox.offer("退单", "在京东退单", steps2, t0 + 2, "com.taobao.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(tb.id, t0 + 3)
        val all = SkillDraftBox.snapshot()
        assertEquals("在京东只认领京东那张", jd.id, SkillPrompt.match(all, "在京东退单", "com.jd.app")?.id)
        assertEquals("在淘宝只认领淘宝那张", tb.id, SkillPrompt.match(all, "在京东退单", "com.taobao.app")?.id)
        assertEquals("当前 App 未知：同目标取最新", tb.id, SkillPrompt.match(all, "在京东退单")?.id)
    }

    @Test
    fun `revisionSteps：步骤相同或为空返回 null，有差异才给清洗后的新步骤`() {
        val matched = offered("退单", "在京东退单", steps2, t0)
        assertNull("完全一样：不需要修订", SkillPrompt.revisionSteps(matched, steps2))
        assertEquals("多一步：给出新步骤", steps3, SkillPrompt.revisionSteps(matched, steps3))
        assertNull("空步骤：不修订", SkillPrompt.revisionSteps(matched, emptyList()))
        assertNull("只有空白：不修订", SkillPrompt.revisionSteps(matched, listOf("  ", "")))
        val many = List(30) { "步$it" }
        assertEquals("超长步骤截到 24 条", SkillDraft.MAX_STEPS, SkillPrompt.revisionSteps(matched, many)?.size)
    }

    @Test
    fun `采集器用中修正：同 App 办成但步骤不同 → 起草修订版待收下，收下才替换原步骤并保留记录`() {
        val skill = (SkillDraftBox.offer("退单", "在京东退单", steps3, t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(skill.id, t0 + 1)
        SkillDraftCollector.noteGoal("在京东退单", "com.jd.app")
        SkillDraftCollector.onEvent(started("t1"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input"))
        SkillDraftCollector.onEvent(ended("t1", "completed"))

        val after = SkillDraftBox.find(skill.id)!!
        assertEquals("办成一次 → 常用", SkillDraftBox.Status.COMMON, after.status)
        assertEquals("记一条成功", listOf(true), after.uses)
        val revision = SkillDraftBox.snapshot().first { it.id != skill.id }
        assertEquals("修订版待收下", SkillDraftBox.Status.PENDING, revision.status)
        assertEquals("指向原技能", skill.id, revision.revisionOf)
        assertEquals("同标题同目标", skill.title, revision.title)
        assertEquals("同目标原话", skill.goal, revision.goal)
        assertEquals("归属同 App", "com.jd.app", revision.appPkg)
        assertEquals(
            "步骤取这次实际走的",
            listOf("点击界面上的一个控件", "在输入框里填【{内容}】", "在输入框里填【{内容}】"),
            revision.steps
        )

        val accepted = SkillDraftBox.accept(revision.id, t0 + 2)
        assertTrue("收下修订版", accepted is SkillDraftBox.Decide.Accepted)
        val replaced = SkillDraftBox.snapshot().single()
        assertEquals("原技能原地换步骤（id 不变）", skill.id, replaced.id)
        assertEquals("步骤已替换", revision.steps, replaced.steps)
        assertEquals("状态与记录保留", listOf(true), replaced.uses)
        assertEquals("仍是常用", SkillDraftBox.Status.COMMON, replaced.status)
        assertNull("修订版卡消失", SkillDraftBox.find(revision.id))
    }

    @Test
    fun `采集器用中修正：失败或步骤一致不起草修订版；不要则原技能不动`() {
        val skill = (SkillDraftBox.offer("退单", "在京东退单", steps3, t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(skill.id, t0 + 1)

        SkillDraftCollector.noteGoal("在京东退单", "com.jd.app")
        SkillDraftCollector.onEvent(started("t1"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input"))
        SkillDraftCollector.onEvent(ended("t1", "failed"))
        assertEquals("失败不修订", 1, SkillDraftBox.snapshot().size)

        SkillDraftCollector.noteGoal("在京东退单", "com.jd.app")
        SkillDraftCollector.onEvent(started("t2"))
        SkillDraftCollector.onEvent(ok("t2", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t2", "ui_input"))
        SkillDraftCollector.onEvent(ok("t2", "ui_input"))
        SkillDraftCollector.onEvent(ended("t2", "completed"))
        val revision = SkillDraftBox.snapshot().first { it.id != skill.id }
        assertEquals("这一步已转常用", SkillDraftBox.Status.COMMON, SkillDraftBox.find(skill.id)?.status)

        SkillDraftBox.dismiss(revision.id, t0 + 10)
        assertEquals("不要修订版：原技能步骤原样不动", steps3, SkillDraftBox.find(skill.id)?.steps)
        assertEquals("修订版移出", 1, SkillDraftBox.snapshot().size)
    }

    @Test
    fun `采集器 App 维度：换到别的 App 同一目标不认领原技能，按新 App 另起草`() {
        val skill = (SkillDraftBox.offer("退单", "在京东退单", steps3, t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(skill.id, t0 + 1)

        SkillDraftCollector.noteGoal("在京东退单", "com.taobao.app")
        SkillDraftCollector.onEvent(started("t1"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ended("t1", "completed"))

        assertTrue("原 App 的技能没被认领、记录没变", SkillDraftBox.find(skill.id)?.uses?.isEmpty() == true)
        val all = SkillDraftBox.snapshot()
        assertEquals("同标题不同 App 各起一张", 2, all.size)
        val fresh = all.last()
        assertEquals("新草稿归属新 App", "com.taobao.app", fresh.appPkg)
        assertEquals(SkillDraftBox.Status.PENDING, fresh.status)
    }


    // ———————————————————————————— 第八格：按本轮目标挑做法（相关性排序） ————————————————————————————

    @Test
    fun `相关性：目标与标题里的词记满分，只在步骤里出现记半分，对不上为 0`() {
        val d = offered("退单", "在京东退单", listOf("点击界面上的一个控件", "打开微信", "打开 WeChat"), t0)
        assertEquals("整句一致 = 1.0", 1.0, SkillPrompt.relevance("在京东退单", d), 0.0)
        assertEquals("完全不搭 = 0", 0.0, SkillPrompt.relevance("今天天气不错", d), 0.0)
        val half = SkillPrompt.relevance("打开微信", d)
        assertTrue("只在步骤里出现：命中但低于满分（$half）", half > 0.0 && half < 1.0)
        assertTrue("字母词不分大小写（只有字母词也能命中步骤）", SkillPrompt.relevance("wechat", d) > 0.0)
        assertEquals("单字不算命中（不切片只认二元组）", 0.0, SkillPrompt.relevance("在吗", d), 0.0)
        assertEquals("空查询 = 0", 0.0, SkillPrompt.relevance("  ", d), 0.0)
    }

    @Test
    fun `按目标排序：技能多于 5 条时，目标对得上的那条挤进前 5 并排在最前`() {
        for (i in 1..5) accepted("杂事$i", "打开设置$i", steps2, t0 + i)
        accepted("退单", "在京东退单", steps2, t0 + 10)
        val block = SkillPrompt.block(SkillDraftBox.snapshot(), "", "帮我在京东退单")
        val first = block.indexOf("<skill ")
        assertTrue("目标对得上的进提示：$block", "<skill goal=\"在京东退单\">" in block)
        assertEquals("对得上的排第一（紧跟抬头）", first, block.indexOf("<skill goal=\"在京东退单\">"))
        assertEquals("仍然总共只列 5 条", 5, Regex("<skill ").findAll(block).count())
        assertTrue("对得上的占一个位，原来第 5 条被挤掉：$block", "打开设置5" !in block)
        assertTrue("首条就是它（$first）", block.substring(first).startsWith("<skill goal=\"在京东退单\">"))
    }

    @Test
    fun `query 为空时顺序与原来完全一致：置信度、常用、同 App、起草先后`() {
        val a = accepted("甲", "甲目标", steps2, t0)
        val b = accepted("乙", "乙目标", steps2, t0 + 1)
        SkillDraftBox.recordUse(b.id, true)
        val all = SkillDraftBox.snapshot()
        assertEquals("无查询 → 高置信度在前", listOf(b.id, a.id), SkillPrompt.active(all).map { it.id })
        assertEquals("空串查询与不传一样", SkillPrompt.active(all), SkillPrompt.active(all, query = ""))
        assertEquals("空白查询与不传一样", SkillPrompt.active(all), SkillPrompt.active(all, query = "   "))
    }

    @Test
    fun `目标排序只排顺序：待收下与别的 App 的对得上也不进提示`() {
        offered("待收下的", "在京东退款", steps2, t0)
        val jd = (SkillDraftBox.offer("京东退单", "在京东退单", steps2, t0 + 1, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(jd.id, t0 + 2)
        val tb = (SkillDraftBox.offer("淘宝退单", "在淘宝退单", steps2, t0 + 3, "com.taobao.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(tb.id, t0 + 4)

        val block = SkillPrompt.block(SkillDraftBox.snapshot(), "com.jd.app", "在京东退款")
        assertTrue("当前 App 的留在提示", "在京东退单" in block)
        assertTrue("待收下的不因对得上而进提示", "在京东退款" !in block)
        assertTrue("别的 App 的不因对得上而进提示", "在淘宝退单" !in block)
    }

    @Test
    fun `相关性只排提示顺序：match 仍按整句相等认领，相关但不相等不算`() {
        val skill = accepted("退单", "在京东退单", steps2, t0)
        assertNull("相关但不是同一句：不认领", SkillPrompt.match(SkillDraftBox.snapshot(), "帮我在京东退单"))
        assertEquals("同一句照旧认领", skill.id, SkillPrompt.match(SkillDraftBox.snapshot(), "在京东退单")?.id)
    }

    @Test
    fun `briefGoal：回合前读递进来的（pending），进回合读本轮目标，新一句优先 pending，reset 清空`() {
        assertEquals("起初为空", "", SkillDraftCollector.briefGoal())
        SkillDraftCollector.noteGoal("在京东退单")
        assertEquals("发起后、回合前读到 pending", "在京东退单", SkillDraftCollector.briefGoal())
        SkillDraftCollector.onEvent(started("t1"))
        assertEquals("进回合后仍读到本轮目标", "在京东退单", SkillDraftCollector.briefGoal())
        SkillDraftCollector.noteGoal("下一句")
        assertEquals("新一句已递进来，优先 pending", "下一句", SkillDraftCollector.briefGoal())
        SkillDraftCollector.reset()
        assertEquals("reset 清空", "", SkillDraftCollector.briefGoal())
    }

}
