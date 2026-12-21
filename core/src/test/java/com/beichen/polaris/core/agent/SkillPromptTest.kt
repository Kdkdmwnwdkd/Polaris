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
        assertEquals("只留试用中与常用，且按起草先后", listOf(trial.id, common.id), ids)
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
    fun `采集器：同目标办成 → 记一次办成转常用，并且不再起草孪生草稿`() {
        val skill = accepted("退单", "在京东退单", steps2, t0)
        runTurn("t1", "在京东退单", "completed")

        val after = SkillDraftBox.find(skill.id)
        assertEquals("试用中办成一次 → 常用", SkillDraftBox.Status.COMMON, after?.status)
        assertEquals("记一条成功", listOf(true), after?.uses)
        assertEquals("命中技能不再起草新草稿", 1, SkillDraftBox.snapshot().size)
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
}
