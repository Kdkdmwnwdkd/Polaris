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
 * §11.17.5：技能草稿箱（SkillDraftBox）+ 触发采集器（SkillDraftCollector）的纯口径。
 *
 * 每条对着一种「不报错、只是把「从做过的事里学」做歪」的坏法：
 *  - 起草不强制打码 / 空内容也收 → 敏感值进草稿箱，或列表里一张没标题的空卡；
 *  - 同名重复起草 / 满了挤掉旧卡 → 同一件事刷屏、还没看的那张被顶掉；
 *  - 30 天边界歪 / sweep 误伤已收下的 → 差 1ms 收不了 / 收下之后某天突然消失；
 *  - 收下即常用、两次失败就停用、停用后未清计数 → 没试过就「常用」/没试够就退役/刚恢复又退役；
 *  - 采集器把子作用域、失败调用、拒绝过的、照技能办的回合也拿来起草 → 半截路径进库。
 */
class SkillDraftBoxTest {

    private val t0 = 1_000_000L
    private val day = 24L * 60 * 60 * 1000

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

    // ———————————————————————————— 草稿箱 ————————————————————————————

    @Test
    fun `起草即待收下：id 从 1 自增、30 天后过期、步骤与目标照存`() {
        val r = SkillDraftBox.offer("打开设置并关闭通知", "打开设置然后关闭通知", listOf("打开应用【{应用}】", "点击界面上的一个控件"), t0)
        assertTrue("应当收下新草稿", r is SkillDraftBox.Offer.Added)
        val d = (r as SkillDraftBox.Offer.Added).draft
        assertEquals("id 从 1 起", 1L, d.id)
        assertEquals("默认待收下", SkillDraftBox.Status.PENDING, d.status)
        assertEquals("创建时刻", t0, d.createdAtMs)
        assertEquals("30 天整过期（2592000000 毫秒）", t0 + 2_592_000_000L, d.expiresAtMs)
        assertEquals(2, d.steps.size)
        assertTrue("这次使用记录是空的", d.uses.isEmpty())
        assertFalse("还没办成过", d.everSucceeded)
        assertEquals(listOf(d), SkillDraftBox.snapshot())
        assertEquals("界面可观察列表同步", listOf(d), SkillDraftBox.drafts.value)
        val r2 = SkillDraftBox.offer("另一个目标", "另一个目标", listOf("点击界面上的一个控件"), t0)
        assertEquals("id 继续自增", 2L, (r2 as SkillDraftBox.Offer.Added).draft.id)
    }

    @Test
    fun `offer 强制打码：标题、目标、步骤里的卡号金额引号数字全换成占位符`() {
        val r = SkillDraftBox.offer(
            "给「张三」转 ￥500",
            "给「张三」转 ￥500，卡 6222021234567894，订单 20261127001",
            listOf("在输入框里填【{内容}】", "退掉 20261127001"),
            t0
        )
        val d = (r as SkillDraftBox.Offer.Added).draft
        assertTrue("标题里不许有原值：${d.title}", "张三" !in d.title && "500" !in d.title)
        assertTrue("目标里不许有卡号：${d.goal}", "6222021234567894" !in d.goal && PiiMask.CARD_MASK in d.goal)
        assertTrue("目标里不许有订单号：${d.goal}", "20261127001" !in d.goal && "{数字}" in d.goal)
        assertTrue("目标里引号值已换：${d.goal}", "张三" !in d.goal && "{值}" in d.goal)
        assertTrue("目标里金额已换：${d.goal}", "500" !in d.goal && "{金额}" in d.goal)
        assertTrue("步骤里也不许留数字：${d.steps}", d.steps.none { "20261127001" in it })
    }

    @Test
    fun `内容不合格：空标题、空步骤不成草稿；空白步骤被剔除后为空也不收`() {
        assertTrue(SkillDraftBox.offer("  ", "目标", listOf("点击界面上的一个控件"), t0) is SkillDraftBox.Offer.Rejected)
        assertTrue(SkillDraftBox.offer("标题", "目标", emptyList(), t0) is SkillDraftBox.Offer.Rejected)
        assertTrue(SkillDraftBox.offer("标题", "目标", listOf("  ", ""), t0) is SkillDraftBox.Offer.Rejected)
        assertTrue("不合格的不占 id、不进列表", SkillDraftBox.snapshot().isEmpty())
    }

    @Test
    fun `同名去重：未停用的同名只留一张；停用之后同标题还能重新起草`() {
        val a = SkillDraftBox.offer("打开设置", "打开设置", listOf("打开应用【{应用}】"), t0) as SkillDraftBox.Offer.Added
        val dup = SkillDraftBox.offer("打开设置", "换了个说法", listOf("点击界面上的一个控件"), t0 + 10)
        assertTrue("同名未停用要判重", dup is SkillDraftBox.Offer.Duplicate)
        assertEquals("返回的是已有的那张", a.draft.id, (dup as SkillDraftBox.Offer.Duplicate).existing.id)
        assertEquals("不新增第二条", 1, SkillDraftBox.snapshot().size)

        // 收下 → 试用 → 三次里两次失败 → 停用
        SkillDraftBox.accept(a.draft.id, t0)
        SkillDraftBox.recordUse(a.draft.id, false)
        SkillDraftBox.recordUse(a.draft.id, false)
        SkillDraftBox.recordUse(a.draft.id, false)
        assertEquals(SkillDraftBox.Status.RETIRED, SkillDraftBox.find(a.draft.id)?.status)

        val again = SkillDraftBox.offer("打开设置", "又做了一遍", listOf("打开应用【{应用}】"), t0 + 20)
        assertTrue("停用的标题不挡新的起草", again is SkillDraftBox.Offer.Added)
        assertEquals("新的一张拿到新 id", 2L, (again as SkillDraftBox.Offer.Added).draft.id)
    }

    @Test
    fun `待收下上限 20：第 21 张被拒且不挤掉旧卡；过期腾出位置后可以再进`() {
        for (i in 1..SkillDraft.MAX_DRAFTS) {
            val r = SkillDraftBox.offer("目标$i", "目标$i", listOf("点击界面上的一个控件"), t0 + i)
            assertTrue("第 $i 张应能进", r is SkillDraftBox.Offer.Added)
        }
        val full = SkillDraftBox.offer("目标21", "目标21", listOf("点击界面上的一个控件"), t0 + 21)
        assertTrue("第 21 张应被拒", full is SkillDraftBox.Offer.Full)
        val all = SkillDraftBox.snapshot()
        assertEquals("旧的 20 张一张都不能少", 20, all.size)
        assertEquals("最老的那张还在", 1L, all.first().id)
        assertNull("被拒的那张没进列表", all.firstOrNull { it.title == "目标21" })

        // 第 1 张 30 天后过期：sweep 移走它，空出的位置给新草稿
        val removed = SkillDraftBox.sweep(t0 + SkillDraft.TTL_MS + 1)
        assertEquals("只到期了第 1 张", 1, removed)
        val again = SkillDraftBox.offer("目标21", "目标21", listOf("点击界面上的一个控件"), t0 + SkillDraft.TTL_MS + 1)
        assertTrue("腾出位置后可再进", again is SkillDraftBox.Offer.Added)
        assertEquals("仍是 20 张", 20, SkillDraftBox.snapshot().size)
    }

    @Test
    fun `30 天过期边界：差 1 毫秒还能收下，到点这一刻就过期并移出列表`() {
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        val justBefore = SkillDraftBox.accept(a.id, a.expiresAtMs - 1)
        assertTrue("差 1 毫秒：仍可收下", justBefore is SkillDraftBox.Decide.Accepted)
        assertEquals(SkillDraftBox.Status.TRIAL, (justBefore as SkillDraftBox.Decide.Accepted).draft.status)

        val b = (SkillDraftBox.offer("乙", "乙", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        val atPoint = SkillDraftBox.accept(b.id, b.expiresAtMs)
        assertTrue("整 30 天：已过期", atPoint is SkillDraftBox.Decide.Expired)
        assertNull("过期那张已经不在列表里", SkillDraftBox.find(b.id))
    }

    @Test
    fun `sweep：只移过期的待收下；未过期的与已收下的都不动`() {
        val old = (SkillDraftBox.offer("旧的", "旧的", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        val accepted = (SkillDraftBox.offer("收下的", "收下的", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(accepted.id, t0 + 1)
        val fresh = (SkillDraftBox.offer("新的", "新的", listOf("点击界面上的一个控件"), t0 + 10 * day) as SkillDraftBox.Offer.Added).draft

        val removed = SkillDraftBox.sweep(t0 + SkillDraft.TTL_MS)
        assertEquals("只过期了最老那张待收下", 1, removed)
        assertNull(old.id.let { SkillDraftBox.find(it) })
        assertNotNull("已收下的永远不过期", SkillDraftBox.find(accepted.id))
        assertNotNull("还没到期的待收下不动", SkillDraftBox.find(fresh.id))
        assertEquals("再扫一遍不再变化", 0, SkillDraftBox.sweep(t0 + SkillDraft.TTL_MS + 1))
    }

    @Test
    fun `收下与不要：待收下→试用中；不要则移出；非待收下不可再裁决；找不到是 Missing`() {
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        val accepted = SkillDraftBox.accept(a.id, t0 + 1)
        assertTrue(accepted is SkillDraftBox.Decide.Accepted)
        assertEquals("收下进入试用中", SkillDraftBox.Status.TRIAL, SkillDraftBox.find(a.id)?.status)
        assertTrue("已经收下的不能再收", SkillDraftBox.accept(a.id, t0 + 2) is SkillDraftBox.Decide.NotPending)
        assertTrue("已经收下的也不能点不要", SkillDraftBox.dismiss(a.id, t0 + 2) is SkillDraftBox.Decide.NotPending)

        val b = (SkillDraftBox.offer("乙", "乙", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        val dis = SkillDraftBox.dismiss(b.id, t0 + 3)
        assertTrue("不要应当成功", dis is SkillDraftBox.Decide.Dismissed)
        assertNull("不要的草稿移出列表", SkillDraftBox.find(b.id))
        assertTrue("移出后再操作是找不到", SkillDraftBox.accept(b.id, t0 + 4) is SkillDraftBox.Decide.Missing)
        assertTrue("不存在的 id 是找不到", SkillDraftBox.dismiss(9999L, t0) is SkillDraftBox.Decide.Missing)
    }

    @Test
    fun `收下之后不急用：要办成一次才转常用；待收下与已停用的不记使用`() {
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        assertNull("还没收下：不记使用", SkillDraftBox.recordUse(a.id, true))
        SkillDraftBox.accept(a.id, t0 + 1)
        val first = SkillDraftBox.recordUse(a.id, true)
        assertNotNull(first)
        assertEquals("试用期办成一次转常用", SkillDraftBox.Status.COMMON, first?.status)
        assertTrue("记下曾办成过", first?.everSucceeded == true)
        assertEquals("uses 记一条成功", listOf(true), first?.uses)
        assertEquals("常用状态下再次办成仍是常用", SkillDraftBox.Status.COMMON, SkillDraftBox.recordUse(a.id, true)?.status)
        assertNull("未知 id 返回 null", SkillDraftBox.recordUse(777L, true))
    }

    @Test
    fun `退役窗口：最近三次里两次不灵才停用；不够三次不判；旧失败会从窗口滑出去`() {
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(a.id, t0)
        // 试用期连败两次：用的次数还没满 3，不判退役
        SkillDraftBox.recordUse(a.id, false)
        val two = SkillDraftBox.recordUse(a.id, false)
        assertEquals("只有 2 次失败：仍试用中，不是停用", SkillDraftBox.Status.TRIAL, two?.status)
        assertEquals(2, two?.failures)

        // 第 3 次成功：窗口 [败,败,成] 里两次不灵 → 仍然停用（规则看最近三次，不看最后一条）
        val three = SkillDraftBox.recordUse(a.id, true)
        assertEquals("最近三次里两次不灵：停用", SkillDraftBox.Status.RETIRED, three?.status)
        assertTrue("曾办成过也照样停用", three?.everSucceeded == true)
        assertNull("停用后不再记使用", SkillDraftBox.recordUse(a.id, false))

        // 恢复后重新计数：一次成功直接回常用（曾办成过），且旧失败不再算
        val back = SkillDraftBox.restore(a.id)
        assertEquals("恢复回到常用（曾办成过）", SkillDraftBox.Status.COMMON, back?.status)
        assertTrue("恢复清空使用记录", back?.uses?.isEmpty() == true)

        // 窗口只留最近 3 条：成功、成功、失败、成功、失败 → 旧失败滑出后不早停
        SkillDraftBox.recordUse(a.id, true)
        SkillDraftBox.recordUse(a.id, true)
        SkillDraftBox.recordUse(a.id, false)
        val stillCommon = SkillDraftBox.recordUse(a.id, true)
        assertEquals("窗口 [成,败,成] 只有一次不灵：仍常用", SkillDraftBox.Status.COMMON, stillCommon?.status)
        assertEquals("窗口只保留最近三条", 3, stillCommon?.uses?.size)
        assertEquals("最老那条成功已滑出窗口", listOf(true, false, true), stillCommon?.uses)
    }

    @Test
    fun `恢复：只有停用的能恢复；没办成过的回试用中，且恢复后计数清零`() {
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        assertNull("待收下的不能恢复", SkillDraftBox.restore(a.id))
        SkillDraftBox.accept(a.id, t0)
        assertNull("试用中的不能恢复", SkillDraftBox.restore(a.id))
        SkillDraftBox.recordUse(a.id, false)
        SkillDraftBox.recordUse(a.id, false)
        SkillDraftBox.recordUse(a.id, false)
        assertEquals("三次失败 → 停用", SkillDraftBox.Status.RETIRED, SkillDraftBox.find(a.id)?.status)
        val back = SkillDraftBox.restore(a.id)
        assertEquals("从没办成过：回试用中", SkillDraftBox.Status.TRIAL, back?.status)
        assertFalse("没办成过的标记不会变真", back?.everSucceeded == true)
        assertEquals("恢复后计数清零", 0, back?.uses?.size)
        assertNull("不存在的 id 不能恢复", SkillDraftBox.restore(12345L))
    }

    @Test
    fun `reset：清空列表、id 回到 1、界面观察列表同步清空`() {
        SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0)
        assertEquals(1, SkillDraftBox.snapshot().size)
        SkillDraftBox.reset()
        assertTrue(SkillDraftBox.snapshot().isEmpty())
        assertTrue("StateFlow 也清空", SkillDraftBox.drafts.value.isEmpty())
        val again = SkillDraftBox.offer("甲", "甲", listOf("点击界面上的一个控件"), t0)
        assertEquals("id 回到 1", 1L, (again as SkillDraftBox.Offer.Added).draft.id)
    }

    // ———————————————————————————— 采集器 ————————————————————————————

    private fun started(turn: String, scope: String = "main") =
        TurnEvent.TurnStarted(turn, 0, 0L, 10, 60, scope)

    private fun ok(turn: String, tool: String, code: String = "ok", scope: String = "main") =
        TurnEvent.ToolCallEnded(turn, 1, 1L, tool, code, false, 10L, "", scope)

    private fun err(turn: String, tool: String, code: String = "boom", scope: String = "main") =
        TurnEvent.ToolCallEnded(turn, 1, 1L, tool, code, true, 10L, "", scope)

    private fun ended(turn: String, status: String = "completed", scope: String = "main") =
        TurnEvent.TurnEnded(turn, 2, 100L, status, 3, scope)

    @Test
    fun `采集器：正常结束 + 三步成功动作 + 目标原话 → 起草一张抽象草稿`() {
        SkillDraftCollector.noteGoal("帮我在京东退掉订单 20261127001")
        SkillDraftCollector.onEvent(started("t1"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tree")) // 看一眼就走，不计数
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap"))
        SkillDraftCollector.onEvent(ended("t1", "completed"))

        val all = SkillDraftBox.snapshot()
        assertEquals("应起草一张", 1, all.size)
        val d = all[0]
        assertEquals("标题来自目标原话（打码后）", SkillDraft.titleOf("帮我在京东退掉订单 20261127001"), d.title)
        assertTrue("目标里的订单号已抹：${d.goal}", "20261127001" !in d.goal && "{数字}" in d.goal)
        assertEquals(
            "步骤是抽象模板，不是参数值",
            listOf("点击界面上的一个控件", "在输入框里填【{内容}】", "点击界面上的一个控件"),
            d.steps
        )
        assertEquals("创建时刻走注入的钟", t0, d.createdAtMs)
        assertEquals("待收下", SkillDraftBox.Status.PENDING, d.status)
    }

    @Test
    fun `采集器：子作用域不计、失败调用不计、被拒确认否决、照技能办否决、没正常结束否决`() {
        // 子作用域（技能脚本 / 子代理）里的动作不算主线的步骤
        SkillDraftCollector.noteGoal("技能脚本里的任务")
        SkillDraftCollector.onEvent(started("t1"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap", scope = "skill:foo"))
        SkillDraftCollector.onEvent(ok("t1", "ui_tap", scope = "sub:researcher"))
        SkillDraftCollector.onEvent(ok("t1", "ui_input", scope = "skill:foo"))
        SkillDraftCollector.onEvent(ended("t1", "completed"))
        assertTrue("子作用域的动作不算", SkillDraftBox.snapshot().isEmpty())

        // 失败的调用不算「被手机接受」
        SkillDraftCollector.noteGoal("目标二")
        SkillDraftCollector.onEvent(started("t2"))
        SkillDraftCollector.onEvent(ok("t2", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t2", "ui_tap"))
        SkillDraftCollector.onEvent(err("t2", "ui_tap"))
        SkillDraftCollector.onEvent(ended("t2", "completed"))
        assertTrue("2 步成功 + 1 步失败：不够三步", SkillDraftBox.snapshot().isEmpty())

        // 用户拒过确认：这半截路径不是做法
        SkillDraftCollector.noteGoal("目标三")
        SkillDraftCollector.onEvent(started("t3"))
        SkillDraftCollector.onEvent(ok("t3", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t3", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t3", "ui_input"))
        SkillDraftCollector.onEvent(err("t3", "ui_tap", SkillDraft.DENIED_CODE))
        SkillDraftCollector.onEvent(ended("t3", "completed"))
        assertTrue("被拒过确认：不起草", SkillDraftBox.snapshot().isEmpty())

        // 照着已有技能办成：不再繁殖新技能
        SkillDraftCollector.noteGoal("目标四")
        SkillDraftCollector.onEvent(started("t4"))
        SkillDraftCollector.onEvent(ok("t4", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t4", "ui_input"))
        SkillDraftCollector.onEvent(ok("t4", "ui_tap"))
        SkillDraftCollector.onEvent(ok("t4", SkillDraft.SKILL_TOOL))
        SkillDraftCollector.onEvent(ended("t4", "completed"))
        assertTrue("照技能办成：不起草", SkillDraftBox.snapshot().isEmpty())

        // 没正常结束（被停止 / 超预算 / 步数用尽）
        for ((i, st) in listOf("cancelled", "stopped", "budget_exceeded", "max_steps", "failed").withIndex()) {
            SkillDraftCollector.noteGoal("目标五-$i")
            SkillDraftCollector.onEvent(started("t5-$i"))
            SkillDraftCollector.onEvent(ok("t5-$i", "ui_tap"))
            SkillDraftCollector.onEvent(ok("t5-$i", "ui_input"))
            SkillDraftCollector.onEvent(ok("t5-$i", "ui_tap"))
            SkillDraftCollector.onEvent(ended("t5-$i", st))
        }
        assertTrue("非 completed 一律不起草", SkillDraftBox.snapshot().isEmpty())
    }

    @Test
    fun `采集器：目标原话只用一次、继续不起草、步骤封顶 24 条、别的回合的结束事件不误收`() {
        // 第一次：带目标，正常起一张
        SkillDraftCollector.noteGoal("目标一")
        SkillDraftCollector.onEvent(started("t1"))
        repeat(3) { SkillDraftCollector.onEvent(ok("t1", "ui_tap")) }
        SkillDraftCollector.onEvent(ended("t1", "completed"))
        assertEquals("第一次起草成功", 1, SkillDraftBox.snapshot().size)

        // 把第一张移出列表（免得同名去重把下面的「又起草了一张」掩盖掉）
        SkillDraftBox.dismiss(SkillDraftBox.snapshot()[0].id, t0)
        // 第二次：没递目标（如自动续跑）→ 不猜沿用上次的目标
        SkillDraftCollector.onEvent(started("t2"))
        repeat(3) { SkillDraftCollector.onEvent(ok("t2", "ui_tap")) }
        SkillDraftCollector.onEvent(ended("t2", "completed"))
        assertEquals("没递目标不起草（目标已一次性消费）", 0, SkillDraftBox.snapshot().size)

        // 续跑口令「继续」不是新任务
        SkillDraftCollector.noteGoal("继续")
        SkillDraftCollector.onEvent(started("t3"))
        repeat(3) { SkillDraftCollector.onEvent(ok("t3", "ui_tap")) }
        SkillDraftCollector.onEvent(ended("t3", "completed"))
        assertEquals("「继续」不起草", 0, SkillDraftBox.snapshot().size)

        // 步数特别多：清单封顶 24 条，不把整屏步骤塞进一张卡
        SkillDraftCollector.noteGoal("目标四")
        SkillDraftCollector.onEvent(started("t4"))
        repeat(40) { SkillDraftCollector.onEvent(ok("t4", "ui_tap")) }
        SkillDraftCollector.onEvent(ended("t4", "completed"))
        val d = SkillDraftBox.snapshot().last()
        assertEquals("目标四", d.title)
        assertEquals("步骤最多 24 条", SkillDraft.MAX_STEPS, d.steps.size)

        // 别的 turnId 的结束事件不影响当前正在采集的回合
        SkillDraftCollector.noteGoal("目标五")
        SkillDraftCollector.onEvent(started("t5"))
        repeat(3) { SkillDraftCollector.onEvent(ok("t5", "ui_tap")) }
        SkillDraftCollector.onEvent(ended("other-turn", "completed"))
        assertEquals("别的回合结束不算本次结束", 1, SkillDraftBox.snapshot().size)
        SkillDraftCollector.onEvent(ended("t5", "completed"))
        assertEquals("自己的结束才起草", 2, SkillDraftBox.snapshot().size)
    }
}
