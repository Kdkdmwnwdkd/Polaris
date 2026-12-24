package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.5 第六格：对话内技能草稿卡的纯口径（SkillChatCard）。
 *
 * 每条对着一种「不报错、只是把卡递错了」的坏法：
 *  - 把试用 / 常用 / 已停用也当待收下 → 用户以为还能再收一次；
 *  - 把已过期但还没 sweep 的待收下递出来 → 点「收下」只得到一句「已过期」，还挡住下一张；
 *  - 多张时给最旧的 → 刚办完的那件事对应的卡看不到；
 *  - 步骤不封顶 → 24 步把输入栏挤出屏幕；
 *  - 回执不分修订版 / 普通 → 已在常用的原技能被说成「先在试用中」。
 */
class SkillChatCardTest {

    private val t0 = 1_000_000L

    private fun draft(
        id: Long,
        status: SkillDraftBox.Status = SkillDraftBox.Status.PENDING,
        expiresAt: Long = t0 + 10_000L,
        steps: List<String> = listOf("打开应用【{应用}】", "点击界面上的一个控件", "在输入框里填【{内容}】"),
        revisionOf: Long = 0L,
        appPkg: String = ""
    ) = SkillDraftBox.Draft(
        id = id,
        title = "做法 $id",
        goal = "目标 $id",
        steps = steps,
        createdAtMs = t0 + id,
        expiresAtMs = expiresAt,
        status = status,
        appPkg = appPkg,
        revisionOf = revisionOf
    )

    @Test
    fun `没有待收下时返回空：空表与只有试用中常用已停用`() {
        assertNull("空表不出卡", SkillChatCard.of(emptyList(), t0))
        val nonPending = listOf(
            draft(1, status = SkillDraftBox.Status.TRIAL),
            draft(2, status = SkillDraftBox.Status.COMMON),
            draft(3, status = SkillDraftBox.Status.RETIRED)
        )
        assertNull("只有活跃 / 已停用时不出卡", SkillChatCard.of(nonPending, t0))
    }

    @Test
    fun `只认待收下：混进试用中常用已停用也不会被选中`() {
        val list = listOf(
            draft(1, status = SkillDraftBox.Status.TRIAL),
            draft(2, status = SkillDraftBox.Status.COMMON),
            draft(3, status = SkillDraftBox.Status.RETIRED),
            draft(4, status = SkillDraftBox.Status.PENDING)
        )
        val card = SkillChatCard.of(list, t0)
        assertNotNull("有未过期待收下就出卡", card)
        assertEquals("卡上必须是待收下的那张", 4L, card!!.draft.id)
        assertEquals("待收下总数只数待收下", 1, card.pendingTotal)
    }

    @Test
    fun `过期：到点即算过期，差 1 毫秒仍显示`() {
        val d = draft(1, expiresAt = t0 + 100L)
        assertNotNull("差 1 毫秒仍应显示", SkillChatCard.of(listOf(d), t0 + 99L))
        assertNull("到点即过期，不再递出来", SkillChatCard.of(listOf(d), t0 + 100L))
        assertNull("过期之后也不显示", SkillChatCard.of(listOf(d), t0 + 200L))
    }

    @Test
    fun `多张待收下时先给最新起草的那张且不依赖列表顺序`() {
        val a = draft(1)
        val b = draft(2)
        val c = draft(3)
        assertEquals("顺序 1,2,3 时给 3", 3L, SkillChatCard.of(listOf(a, b, c), t0)!!.draft.id)
        assertEquals("倒序时仍给 3", 3L, SkillChatCard.of(listOf(c, b, a), t0)!!.draft.id)
        assertEquals("乱序时仍给 3", 3L, SkillChatCard.of(listOf(b, c, a), t0)!!.draft.id)
    }

    @Test
    fun `待收下总数只数未过期的几张，另有数等于总数减一`() {
        val list = listOf(
            draft(1, expiresAt = t0 + 10L),
            draft(2, expiresAt = t0 + 1000L),
            draft(3, expiresAt = t0 + 1000L),
            draft(4, status = SkillDraftBox.Status.TRIAL)
        )
        val card = SkillChatCard.of(list, t0 + 50L)!!
        assertEquals("过期的 1 不计入", 2, card.pendingTotal)
        assertEquals("另有 N 张 = 总数 - 1", 1, card.others)
        assertEquals("选中的是最新那张未过期的", 3L, card.draft.id)
        assertEquals("只有一张时另有为 0", 0, SkillChatCard.of(listOf(draft(9)), t0)!!.others)
    }

    @Test
    fun `步骤封顶 5 步，超出只报隐藏步数`() {
        val steps = (1..24).map { "第 $it 步" }
        val card = SkillChatCard.of(listOf(draft(1, steps = steps)), t0)!!
        assertEquals("卡上最多 5 步", SkillChatCard.MAX_STEPS, card.steps.size)
        assertEquals("显示的是前 5 步", steps.take(5), card.steps)
        assertEquals("隐藏步数 = 24 - 5", 19, card.hiddenSteps)
    }

    @Test
    fun `恰好 5 步与少于 5 步时不报隐藏步数`() {
        val five = SkillChatCard.of(listOf(draft(1, steps = (1..5).map { "第 $it 步" })), t0)!!
        assertEquals("恰好 5 步全部显示", 5, five.steps.size)
        assertEquals("没有隐藏", 0, five.hiddenSteps)
        val two = SkillChatCard.of(listOf(draft(2, steps = listOf("a", "b"))), t0)!!
        assertEquals("少于 5 步不补", listOf("a", "b"), two.steps)
        assertEquals("没有隐藏", 0, two.hiddenSteps)
    }

    @Test
    fun `修订版带修订标记，普通草稿不带`() {
        val rev = SkillChatCard.of(listOf(draft(1, revisionOf = 7L)), t0)!!
        assertTrue("revisionOf > 0 是修订版", rev.revision)
        val plain = SkillChatCard.of(listOf(draft(2)), t0)!!
        assertFalse("revisionOf = 0 是普通草稿", plain.revision)
    }

    @Test
    fun `收下普通草稿的回执：先说试用中`() {
        val d = draft(1)
        val text = SkillChatCard.acceptText(d, SkillDraftBox.Decide.Accepted(d.copy(status = SkillDraftBox.Status.TRIAL)))
        assertEquals("普通草稿先说试用中", "已收下：先在试用中，办成一次才转常用", text)
    }

    @Test
    fun `收下修订版且换到原技能：回执说原做法步骤已换掉`() {
        val rev = draft(5, revisionOf = 2L)
        val original = draft(2, status = SkillDraftBox.Status.COMMON, steps = listOf("新步骤一", "新步骤二", "新步骤三"))
        val text = SkillChatCard.acceptText(rev, SkillDraftBox.Decide.Accepted(original))
        assertTrue("修订版收下要说明替换了原做法", "原做法" in text && "换掉" in text)
        assertFalse("不能对已常用的原技能说「先在试用中」", "先在试用中" in text)
    }

    @Test
    fun `收下修订版但原技能已不在：按新收下说试用中`() {
        val rev = draft(5, revisionOf = 2L)
        val promoted = rev.copy(status = SkillDraftBox.Status.TRIAL, revisionOf = 0L)
        val text = SkillChatCard.acceptText(rev, SkillDraftBox.Decide.Accepted(promoted))
        assertEquals("原技能不在时修订版自己转试用中", "已收下：先在试用中，办成一次才转常用", text)
    }

    @Test
    fun `过期或已不在的回执不假装办成`() {
        val d = draft(1)
        assertEquals("过期单说过期", "已超过 30 天，这张草稿过期了", SkillChatCard.acceptText(d, SkillDraftBox.Decide.Expired(d)))
        assertEquals("找不到说不在了", "这张草稿已经不在了", SkillChatCard.acceptText(d, SkillDraftBox.Decide.Missing))
        assertEquals(
            "不是待收下不能再说收下了",
            "这张草稿已经不在了",
            SkillChatCard.acceptText(d, SkillDraftBox.Decide.NotPending(d.copy(status = SkillDraftBox.Status.TRIAL)))
        )
        assertEquals("不要：撤下回执", "已不要：这张草稿撤下了", SkillChatCard.dismissText(SkillDraftBox.Decide.Dismissed(d)))
        assertEquals("不要：过期单说过期", "已超过 30 天，这张草稿过期了", SkillChatCard.dismissText(SkillDraftBox.Decide.Expired(d)))
        assertEquals("不要：找不到说不在了", "这张草稿已经不在了", SkillChatCard.dismissText(SkillDraftBox.Decide.Missing))
    }
}
