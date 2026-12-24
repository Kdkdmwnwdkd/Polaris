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

    // ———————————————————————————— 合并 / 删除 ————————————————————————————

    @Test
    fun `合并：只有步骤逐条相同才合并，留先起草那张的标题与目标，步骤不同拒绝`() {
        val a = (SkillDraftBox.offer("退单甲", "帮我退掉订单甲", listOf("打开应用【{应用}】", "点击界面上的一个控件"), t0) as SkillDraftBox.Offer.Added).draft
        val b = (SkillDraftBox.offer("退单乙", "帮我退掉订单乙", listOf("打开应用【{应用}】", "点击界面上的一个控件"), t0 + 1) as SkillDraftBox.Offer.Added).draft
        assertEquals("同步骤两张算一组重复", 1, SkillDraftBox.duplicateGroups().size)
        assertEquals("组内按 id 升序", listOf(a.id, b.id), SkillDraftBox.duplicateGroups()[0].map { it.id })
        val m = SkillDraftBox.merge(b.id, a.id)
        assertTrue("步骤相同能合并（参数顺序无影响）", m is SkillDraftBox.Merge.Merged)
        val kept = (m as SkillDraftBox.Merge.Merged).kept
        assertEquals("保留先起草那张的 id", a.id, kept.id)
        assertEquals("标题取早的", "退单甲", kept.title)
        assertEquals("目标取早的", "帮我退掉订单甲", kept.goal)
        assertEquals("被并那张移出列表", listOf(a.id), SkillDraftBox.snapshot().map { it.id })
        assertEquals("合并后不再有重复组", 0, SkillDraftBox.duplicateGroups().size)
        assertEquals("界面可观察列表同步", listOf(a.id), SkillDraftBox.drafts.value.map { it.id })

        val c = (SkillDraftBox.offer("另一件事", "另一件事", listOf("点击界面上的一个控件"), t0 + 2) as SkillDraftBox.Offer.Added).draft
        assertTrue("步骤不同拒绝合并", SkillDraftBox.merge(a.id, c.id) is SkillDraftBox.Merge.NotSame)
        assertEquals("拒绝后两张都原样留着", listOf(a.id, c.id), SkillDraftBox.snapshot().map { it.id })
        assertTrue("同一个 id 没什么可并", SkillDraftBox.merge(a.id, a.id) is SkillDraftBox.Merge.Same)
        assertTrue("找不到返回 Missing", SkillDraftBox.merge(a.id, 9999L) is SkillDraftBox.Merge.Missing)
    }

    @Test
    fun `合并：使用记录拼进来按最近三次重算，曾办成过回常用、三次两败退役，两张待收下过期取晚的`() {
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点A"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(a.id, t0 + 1)
        SkillDraftBox.recordUse(a.id, false)
        SkillDraftBox.recordUse(a.id, false)
        assertEquals("两次失败还不够三次不判", SkillDraftBox.Status.TRIAL, SkillDraftBox.find(a.id)?.status)
        val b = (SkillDraftBox.offer("乙", "乙", listOf("点A"), t0 + 2) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(b.id, t0 + 3)
        SkillDraftBox.recordUse(b.id, false)
        val m = SkillDraftBox.merge(a.id, b.id) as SkillDraftBox.Merge.Merged
        assertEquals("三次里两次不灵 → 停用", SkillDraftBox.Status.RETIRED, m.kept.status)
        assertEquals("使用记录拼起来只留最近三条", listOf(false, false, false), m.kept.uses)
        assertFalse("没办成过不标成功", m.kept.everSucceeded)

        val c = (SkillDraftBox.offer("丙", "丙", listOf("点B"), t0 + 4) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(c.id, t0 + 5)
        SkillDraftBox.recordUse(c.id, true)
        val d = (SkillDraftBox.offer("丁", "丁", listOf("点B"), t0 + 6) as SkillDraftBox.Offer.Added).draft
        val m2 = SkillDraftBox.merge(c.id, d.id) as SkillDraftBox.Merge.Merged
        assertEquals("曾办成过：合并后仍是常用", SkillDraftBox.Status.COMMON, m2.kept.status)
        assertTrue("曾办成标记并过来", m2.kept.everSucceeded)
        assertEquals("新卡的目标不顶掉常用的", "丙", m2.kept.goal)

        val e = (SkillDraftBox.offer("戊", "戊", listOf("点C"), t0) as SkillDraftBox.Offer.Added).draft
        val f = (SkillDraftBox.offer("己", "己", listOf("点C"), t0 + 1000) as SkillDraftBox.Offer.Added).draft
        val m3 = SkillDraftBox.merge(e.id, f.id) as SkillDraftBox.Merge.Merged
        assertEquals("两张待收下合并后仍是待收下", SkillDraftBox.Status.PENDING, m3.kept.status)
        assertEquals("过期取晚的那张", f.expiresAtMs, m3.kept.expiresAtMs)
    }

    @Test
    fun `合并重复：一次并掉所有重复组、每组留最早一张，再点返回 0，过期待收下先扫掉`() {
        val a = (SkillDraftBox.offer("甲", "甲", listOf("点A"), t0) as SkillDraftBox.Offer.Added).draft
        val b = (SkillDraftBox.offer("乙", "乙", listOf("点A"), t0 + 1) as SkillDraftBox.Offer.Added).draft
        val c = (SkillDraftBox.offer("丙", "丙", listOf("点A"), t0 + 2) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.offer("丁", "丁", listOf("点D"), t0 + 3)
        SkillDraftBox.accept(b.id, t0 + 4)
        SkillDraftBox.accept(c.id, t0 + 5)
        SkillDraftBox.recordUse(c.id, true)
        assertEquals("三张同步骤算一组", 1, SkillDraftBox.duplicateGroups().size)
        assertEquals("一次并掉 2 张", 2, SkillDraftBox.mergeDuplicates(t0 + 6))
        val left = SkillDraftBox.snapshot()
        assertEquals("只剩最早那张与另一件事", listOf("甲", "丁"), left.map { it.title })
        assertEquals("保留的卡合并了使用记录（曾办成 → 常用）", SkillDraftBox.Status.COMMON, left[0].status)
        assertEquals("再点没有重复返回 0", 0, SkillDraftBox.mergeDuplicates(t0 + 7))

        val g1 = (SkillDraftBox.offer("庚", "庚", listOf("点G"), t0 + 8) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.offer("辛", "辛", listOf("点G"), t0 + 9)
        assertEquals("过期的那组不参与合并", 0, SkillDraftBox.mergeDuplicates(g1.expiresAtMs + 1_000))
        assertNull("过期的待收下已扫掉", SkillDraftBox.find(g1.id))
        assertEquals("到点后过期待收下全部扫掉、只留已收下的常用", listOf(a.id), SkillDraftBox.snapshot().map { it.id })
    }

    @Test
    fun `删除：任何状态都能永久删除，找不到返回 false，同标题之后可重新起草`() {
        val pending = (SkillDraftBox.offer("待收下", "待收下", listOf("点A"), t0) as SkillDraftBox.Offer.Added).draft
        val trial = (SkillDraftBox.offer("试用中", "试用中", listOf("点B"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(trial.id, t0 + 1)
        val common = (SkillDraftBox.offer("常用", "常用", listOf("点C"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(common.id, t0 + 2)
        SkillDraftBox.recordUse(common.id, true)
        val retired = (SkillDraftBox.offer("已停用", "已停用", listOf("点D"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(retired.id, t0 + 3)
        repeat(3) { SkillDraftBox.recordUse(retired.id, false) }
        assertEquals("四种状态齐了", 4, SkillDraftBox.snapshot().size)

        assertTrue("待收下能删", SkillDraftBox.delete(pending.id))
        assertTrue("试用中能删", SkillDraftBox.delete(trial.id))
        assertTrue("常用能删", SkillDraftBox.delete(common.id))
        assertTrue("已停用能删", SkillDraftBox.delete(retired.id))
        assertTrue("删光", SkillDraftBox.snapshot().isEmpty())
        assertTrue("界面列表同步清空", SkillDraftBox.drafts.value.isEmpty())
        assertFalse("删过了再删返回 false", SkillDraftBox.delete(pending.id))
        assertFalse("不存在的 id 返回 false", SkillDraftBox.delete(99999L))
        val again = SkillDraftBox.offer("待收下", "待收下", listOf("点A"), t0 + 10)
        assertTrue("删掉之后同标题可以重新起草", again is SkillDraftBox.Offer.Added)
        assertEquals("id 不回退", 5L, (again as SkillDraftBox.Offer.Added).draft.id)
    }

    @Test
    fun `合并与删除都落盘：接上 store 后重启读回就是合并删除后的样子`() {
        val dir = java.nio.file.Files.createTempDirectory("skill-merge-store").toFile()
        val file = java.io.File(dir, "skill-drafts.json")
        try {
            SkillDraftBox.attach(SkillDraftStore(file), t0)
            val a = (SkillDraftBox.offer("甲", "甲", listOf("点A"), t0) as SkillDraftBox.Offer.Added).draft
            val b = (SkillDraftBox.offer("乙", "乙", listOf("点A"), t0 + 1) as SkillDraftBox.Offer.Added).draft
            val c = (SkillDraftBox.offer("丙", "丙", listOf("点C"), t0 + 2) as SkillDraftBox.Offer.Added).draft
            SkillDraftBox.accept(b.id, t0 + 3)
            SkillDraftBox.recordUse(b.id, true)
            assertTrue("合并成功", SkillDraftBox.merge(a.id, b.id) is SkillDraftBox.Merge.Merged)
            val afterMerge = SkillDraftStore(file).load(t0 + 4)
            assertEquals("盘上是合并后的一张 + 丙", listOf(a.id, c.id), afterMerge.map { it.id })
            assertEquals("合并后的状态也落了盘", SkillDraftBox.Status.COMMON, afterMerge[0].status)
            assertTrue("删除", SkillDraftBox.delete(c.id))
            val afterDelete = SkillDraftStore(file).load(t0 + 5)
            assertEquals("盘上删掉的不回来", listOf(a.id), afterDelete.map { it.id })
        } finally {
            dir.deleteRecursively()
        }
    }

    // ———————————————————————————— 第五格：修订版 / App 维度 ————————————————————————————

    @Test
    fun `修订版：offerRevision 起草同标题同目标待收下，同步骤或非活跃或不存在都拒绝`() {
        SkillDraftBox.reset()
        val old = (SkillDraftBox.offer("退单", "在京东退单", listOf("点A", "点B"), t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        assertTrue("还没收下（待收下）不是活跃技能，不能修订", SkillDraftBox.offerRevision(old.id, listOf("点A", "点C"), t0 + 1) is SkillDraftBox.Offer.Rejected)
        SkillDraftBox.accept(old.id, t0 + 2)
        assertTrue("步骤完全相同：不打扰用户", SkillDraftBox.offerRevision(old.id, listOf("点A", "点B"), t0 + 3) is SkillDraftBox.Offer.Rejected)
        assertTrue("步骤为空：拒绝", SkillDraftBox.offerRevision(old.id, listOf("  "), t0 + 3) is SkillDraftBox.Offer.Rejected)
        assertTrue("原技能不存在：拒绝", SkillDraftBox.offerRevision(999L, listOf("点A", "点C"), t0 + 3) is SkillDraftBox.Offer.Rejected)

        val rev = SkillDraftBox.offerRevision(old.id, listOf("点A", "点C"), t0 + 4, "com.taobao.app")
        assertTrue("有差异能起草修订版", rev is SkillDraftBox.Offer.Added)
        val draft = (rev as SkillDraftBox.Offer.Added).draft
        assertEquals("待收下", SkillDraftBox.Status.PENDING, draft.status)
        assertEquals("同标题", old.title, draft.title)
        assertEquals("同目标", old.goal, draft.goal)
        assertEquals("新步骤", listOf("点A", "点C"), draft.steps)
        assertEquals("指向原技能", old.id, draft.revisionOf)
        assertEquals("沿用原技能的 App（不要被当前 App 改归属）", "com.jd.app", draft.appPkg)
        assertEquals("原技能没被动过", listOf("点A", "点B"), SkillDraftBox.find(old.id)?.steps)
    }

    @Test
    fun `修订版：同一原技能只挂一张，再观察到不同步骤原地更新，步骤相同返回重复`() {
        SkillDraftBox.reset()
        val old = (SkillDraftBox.offer("退单", "在京东退单", listOf("点A", "点B"), t0) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(old.id, t0 + 1)
        val first = (SkillDraftBox.offerRevision(old.id, listOf("点A", "点C"), t0 + 2) as SkillDraftBox.Offer.Added).draft
        val dup = SkillDraftBox.offerRevision(old.id, listOf("点A", "点C"), t0 + 3)
        assertTrue("步骤一样：返回已有那张", dup is SkillDraftBox.Offer.Duplicate)
        assertEquals("重复返回的是同一张", first.id, (dup as SkillDraftBox.Offer.Duplicate).existing.id)

        val second = SkillDraftBox.offerRevision(old.id, listOf("点B", "点C"), t0 + 4)
        assertTrue("步骤又变了：原地更新同一张", second is SkillDraftBox.Offer.Added)
        val updated = (second as SkillDraftBox.Offer.Added).draft
        assertEquals("id 不变，不叠卡", first.id, updated.id)
        assertEquals("步骤换成最新的", listOf("点B", "点C"), updated.steps)
        assertEquals("过期时刻重新起算", t0 + 4 + SkillDraft.TTL_MS, updated.expiresAtMs)
        assertEquals("总数只多一张修订版", 2, SkillDraftBox.snapshot().size)
    }

    @Test
    fun `修订版收下：替换原技能步骤并保留 id 与使用记录；原技能已删则修订版自己进试用中`() {
        SkillDraftBox.reset()
        val old = (SkillDraftBox.offer("退单", "在京东退单", listOf("点A", "点B"), t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(old.id, t0 + 1)
        SkillDraftBox.recordUse(old.id, true)
        val rev = (SkillDraftBox.offerRevision(old.id, listOf("点A", "点C"), t0 + 2) as SkillDraftBox.Offer.Added).draft

        val r = SkillDraftBox.accept(rev.id, t0 + 3)
        assertTrue("收下修订版", r is SkillDraftBox.Decide.Accepted)
        val kept = (r as SkillDraftBox.Decide.Accepted).draft
        assertEquals("返回并的就是原技能（id 不变）", old.id, kept.id)
        assertEquals("步骤换成修订版", listOf("点A", "点C"), kept.steps)
        assertEquals("使用记录保留", listOf(true), kept.uses)
        assertEquals("状态保留常用", SkillDraftBox.Status.COMMON, kept.status)
        assertEquals("App 归属保留", "com.jd.app", kept.appPkg)
        assertEquals("修订卡消失、只剩原技能", listOf(old.id), SkillDraftBox.snapshot().map { it.id })

        // 原技能先被删：收下修订版时它自己进试用中（不再挂着不存在的指针）
        val gone = (SkillDraftBox.offer("付款", "在京东付款", listOf("点X"), t0 + 10) as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(gone.id, t0 + 11)
        val rev2 = (SkillDraftBox.offerRevision(gone.id, listOf("点Y", "点Z"), t0 + 12) as SkillDraftBox.Offer.Added).draft
        assertTrue(SkillDraftBox.delete(gone.id))
        val promoted = SkillDraftBox.accept(rev2.id, t0 + 13)
        assertTrue("原技能不在：修订版自己进试用中", promoted is SkillDraftBox.Decide.Accepted)
        assertEquals(SkillDraftBox.Status.TRIAL, (promoted as SkillDraftBox.Decide.Accepted).draft.status)
        assertEquals("指针清零", 0L, promoted.draft.revisionOf)
        assertEquals("步骤是修订后的", listOf("点Y", "点Z"), promoted.draft.steps)
    }

    @Test
    fun `App 维度去重：同标题只在同一个 App 内判重，不同 App 各一张`() {
        SkillDraftBox.reset()
        val a = (SkillDraftBox.offer("退单", "退单", listOf("点A"), t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        val dup = SkillDraftBox.offer("退单", "退单", listOf("点A"), t0 + 1, "com.jd.app")
        assertTrue("同 App 同名判重", dup is SkillDraftBox.Offer.Duplicate)
        assertEquals("返回同 App 那张", a.id, (dup as SkillDraftBox.Offer.Duplicate).existing.id)
        val other = SkillDraftBox.offer("退单", "退单", listOf("点A"), t0 + 2, "com.taobao.app")
        assertTrue("不同 App 同名各一张", other is SkillDraftBox.Offer.Added)
        assertEquals("App 归属记下", "com.taobao.app", (other as SkillDraftBox.Offer.Added).draft.appPkg)
        val bad = SkillDraftBox.offer("别的", "别的", listOf("点B"), t0 + 3, "not a pkg")
        assertTrue(bad is SkillDraftBox.Offer.Added)
        assertEquals("非法包名当不知道（空串）", "", (bad as SkillDraftBox.Offer.Added).draft.appPkg)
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

    // ———————————————————————— 第七格：模型润色 /「改一改」 ————————————————————————

    @Test
    fun `改一改：只换待收下草稿的标题与步骤，其他字段不动，清理去重并落盘`() {
        val dir = java.nio.file.Files.createTempDirectory("skill-revise-store").toFile()
        val file = java.io.File(dir, "skill-drafts.json")
        try {
            SkillDraftBox.attach(SkillDraftStore(file), t0)
            val d = (SkillDraftBox.offer("退单", "在京东退单", listOf("点A", "点B"), t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
            val r = SkillDraftBox.revise(
                d.id,
                "退款 6222020200000005",
                listOf(" 点A ", "点A", "付 ￥89", "点C"),
                t0 + 5
            )
            assertTrue("应该是 Revised：$r", r is SkillDraftBox.Revise.Revised)
            val u = (r as SkillDraftBox.Revise.Revised).draft
            assertEquals("id 不变", d.id, u.id)
            assertEquals("目标不变", "在京东退单", u.goal)
            assertEquals("起草时刻不变", d.createdAtMs, u.createdAtMs)
            assertEquals("过期时刻不变（改字不续期）", d.expiresAtMs, u.expiresAtMs)
            assertEquals("仍是待收下", SkillDraftBox.Status.PENDING, u.status)
            assertEquals("App 归属不变", "com.jd.app", u.appPkg)
            assertEquals("修订指针不变", 0L, u.revisionOf)
            assertTrue("标题里的卡号被遮", PiiMask.CARD_MASK in u.title)
            assertFalse("卡号原文不留在标题", "6222020200000005" in u.title)
            assertEquals("步骤去重、打码、保持顺序", listOf("点A", "付 {金额}", "点C"), u.steps)

            val reopened = SkillDraftBox.attach(SkillDraftStore(file), t0 + 10)
            assertEquals("重启读回还是改后的那张", 1, reopened)
            assertEquals("标题落盘", u.title, SkillDraftBox.find(d.id)?.title)
            assertEquals("步骤落盘", u.steps, SkillDraftBox.find(d.id)?.steps)
        } finally {
            SkillDraftBox.reset()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `改一改：六种结果分得清——未变、无效、不存在、已收下、过期并移除、正常改`() {
        val d = (SkillDraftBox.offer("退单", "退单", listOf("点A", "点B"), t0) as SkillDraftBox.Offer.Added).draft
        assertTrue("标题与步骤都没变 → Unchanged", SkillDraftBox.revise(d.id, "退单", listOf("点A", "点B"), t0 + 1) is SkillDraftBox.Revise.Unchanged)
        assertTrue("空标题 → Invalid", SkillDraftBox.revise(d.id, "  ", listOf("点A"), t0 + 1) is SkillDraftBox.Revise.Invalid)
        assertTrue("空步骤 → Invalid", SkillDraftBox.revise(d.id, "新标题", emptyList(), t0 + 1) is SkillDraftBox.Revise.Invalid)
        assertTrue("找不到 → Missing", SkillDraftBox.revise(9999L, "新标题", listOf("点A"), t0 + 1) is SkillDraftBox.Revise.Missing)

        SkillDraftBox.accept(d.id, t0 + 2)
        assertTrue("已收下（活跃做法）不能在这里改 → NotPending", SkillDraftBox.revise(d.id, "新标题", listOf("点A"), t0 + 3) is SkillDraftBox.Revise.NotPending)
        assertEquals("NotPending 后草稿原样", "退单", SkillDraftBox.find(d.id)?.title)

        val expiring = (SkillDraftBox.offer("过期", "过期", listOf("点X", "点Y"), t0) as SkillDraftBox.Offer.Added).draft
        val r = SkillDraftBox.revise(expiring.id, "新标题", listOf("点X"), expiring.expiresAtMs)
        assertTrue("到点即过期 → Expired：$r", r is SkillDraftBox.Revise.Expired)
        assertNull("过期的待收下被移除", SkillDraftBox.find(expiring.id))
    }

    @Test
    fun `改一改后的修订版收下：标题与步骤一起换到原技能上，使用记录与状态保留`() {
        val old = (SkillDraftBox.offer("退单", "在京东退单", listOf("点A", "点B"), t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(old.id, t0 + 1)
        SkillDraftBox.recordUse(old.id, true)
        val rev = (SkillDraftBox.offerRevision(old.id, listOf("点A", "点C"), t0 + 2) as SkillDraftBox.Offer.Added).draft
        val revised = SkillDraftBox.revise(rev.id, "快速退单", listOf("点A", "点D"), t0 + 3)
        assertTrue("修订版也能改一改：$revised", revised is SkillDraftBox.Revise.Revised)
        assertEquals("修订卡仍是修订版", old.id, (revised as SkillDraftBox.Revise.Revised).draft.revisionOf)

        val r = SkillDraftBox.accept(rev.id, t0 + 4)
        assertTrue("收下修订版", r is SkillDraftBox.Decide.Accepted)
        val kept = (r as SkillDraftBox.Decide.Accepted).draft
        assertEquals("返回原技能", old.id, kept.id)
        assertEquals("标题一起换成改后的", "快速退单", kept.title)
        assertEquals("步骤换成改后的", listOf("点A", "点D"), kept.steps)
        assertEquals("使用记录保留", listOf(true), kept.uses)
        assertEquals("状态保留常用", SkillDraftBox.Status.COMMON, kept.status)
        assertEquals("App 归属保留", "com.jd.app", kept.appPkg)
        assertEquals("只剩原技能", listOf(old.id), SkillDraftBox.snapshot().map { it.id })
    }
}
