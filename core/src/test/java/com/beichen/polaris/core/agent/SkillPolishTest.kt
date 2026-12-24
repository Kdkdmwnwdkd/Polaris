package com.beichen.polaris.core.agent

import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.UserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.5 第七格：模型润色 /「改一改」的纯口径（SkillPolish）。
 *
 * 每条对着一种「不报错、但把草稿改坏或把脏东西带出去」的坏法：
 *  - 输入没打码 → 卡号 / 金额 / 引号里的名字跟着提示词出设备；
 *  - 模型回复整段解释也当成步骤 → 卡片上出现「好的，我帮你改成…」；
 *  - 没有标题 / 没有步骤还通过 → 卡片标题变成一句散文；
 *  - 回复里还原出卡号 / 金额 / 订单号 → 直接写进草稿；
 *  - 与现在一模一样却返回 Changed → 用户点「用这一版」白高兴一场；
 *  - markdown 列表 / 粗体 / 结尾说明把人话解析坏 → 好提案被拒。
 */
class SkillPolishTest {

    private val card = "6222020200000005"
    private val idNo = "110101199001010015"
    private val old = SkillDraftBox.Draft(
        id = 1L,
        title = "退单",
        goal = "把订单退了",
        steps = listOf("打开应用【{应用}】", "点击界面上的一个控件", "在输入框里填【{内容}】"),
        createdAtMs = 1_000L,
        expiresAtMs = 2_000_000L
    )

    @Test
    fun `messages 只带打码后的内容，留空要求换成默认口径`() {
        val msgs = SkillPolish.messages(
            title = "退单 $card",
            goal = "把订单退了 ￥89 「张三」",
            steps = listOf("打开应用【{应用}】", "在输入框里填【{内容}】"),
            instruction = ""
        )
        assertEquals("两条消息：系统提示 + 用户内容", 2, msgs.size)
        assertTrue("第一条是系统提示", msgs[0] is SystemMessage)
        assertEquals(SkillPolish.SYSTEM_PROMPT, (msgs[0] as SystemMessage).content)
        assertTrue("第二条是用户消息", msgs[1] is UserMessage)
        val body = (msgs[1] as UserMessage).content
        assertFalse("卡号不能带出去：$body", card in body)
        assertTrue("卡号遮成占位符", PiiMask.CARD_MASK in body)
        assertFalse("金额原文不能带出去", "89" in body)
        assertTrue("金额遮成占位符", "{金额}" in body)
        assertTrue("引号里的名字遮成占位符", "{值}" in body)
        assertTrue("留空要求写默认口径", SkillPolish.DEFAULT_ASK in body)
        assertTrue("步骤带编号", "1. 打开应用【{应用}】" in body)
        val custom = (
            SkillPolish.messages(
                title = "退单",
                goal = "把订单退了",
                steps = listOf("打开应用【{应用}】"),
                instruction = "把身份证 $idNo 删掉"
            )[1] as UserMessage
            ).content
        assertFalse("自定义要求里的身份证号也不能带出去：$custom", idNo in custom)
        assertTrue("自定义要求里的身份证号遮成占位符", PiiMask.ID_MASK in custom)
    }

    @Test
    fun `messages 的步骤封顶 24 条，自定义要求也打码并截到 80 字`() {
        val steps = (1..30).map { "第 $it 步" }
        val ask = "把卡 $idNo 删掉，再写短一点。".repeat(8)
        val body = (SkillPolish.messages("标题", "", steps, ask)[1] as UserMessage).content
        assertTrue("第 24 步在", "24. 第 24 步" in body)
        assertFalse("第 25 步不该出现", "25. 第 25 步" in body)
        assertFalse("身份证号不能带出去", idNo in body)
        val askLine = body.substringAfter("用户要求：")
        assertTrue("要求最多 80 字（再加省略号）", askLine.length <= SkillPolish.INSTRUCTION_MAX + 1)
        assertTrue("要求行末尾被截断留省略号", askLine.endsWith("…"))
    }

    @Test
    fun `rewrite 按约定格式解析标题与编号步骤`() {
        val r = SkillPolish.rewrite(
            "标题：退单三步\n1. 打开应用【{应用}】\n2. 点订单\n3. 申请退款",
            old.title, old.steps
        )
        assertTrue("应该是可用提案：$r", r is SkillPolish.Rewrite.Changed)
        r as SkillPolish.Rewrite.Changed
        assertEquals("标题解析出来", "退单三步", r.title)
        assertEquals("步骤逐条解析", listOf("打开应用【{应用}】", "点订单", "申请退款"), r.steps)
    }

    @Test
    fun `rewrite 容忍 markdown 变体：围栏、粗体、项目符号、顿号编号、结尾说明`() {
        val r = SkillPolish.rewrite(
            """
            ```
            **标题：** 更快退单
            - 打开应用【{应用}】
            1、点订单
            2) 申请退款
            **3.** 确认提交
            说明：按这个顺序做就行。
            ```
            """.trimIndent(),
            old.title, old.steps
        )
        assertTrue("应该解析成功：$r", r is SkillPolish.Rewrite.Changed)
        r as SkillPolish.Rewrite.Changed
        assertEquals("粗体标题剥干净", "更快退单", r.title)
        assertEquals(
            "四种步骤标记都能认，说明行不当步骤",
            listOf("打开应用【{应用}】", "点订单", "申请退款", "确认提交"),
            r.steps
        )
    }

    @Test
    fun `rewrite 没有标题或没有步骤一律拒绝，步骤小标题不能顶成标题`() {
        assertTrue("空回复拒绝", SkillPolish.rewrite("", old.title, old.steps) is SkillPolish.Rewrite.Rejected)
        assertTrue("整段散文拒绝", SkillPolish.rewrite("好的，我帮你把步骤改短一点：先打开应用，再点订单。", old.title, old.steps) is SkillPolish.Rewrite.Rejected)
        assertTrue("只有标题没有步骤拒绝", SkillPolish.rewrite("标题：退单\n我把步骤写得更短了。", old.title, old.steps) is SkillPolish.Rewrite.Rejected)
        assertTrue(
            "「## 步骤」是步骤小标题，不能当成新标题",
            SkillPolish.rewrite("## 步骤\n1. 打开应用【{应用}】\n2. 点订单", old.title, old.steps) is SkillPolish.Rewrite.Rejected
        )
        assertTrue(
            "只有步骤没有标题拒绝",
            SkillPolish.rewrite("1. 打开应用【{应用}】\n2. 点订单", old.title, old.steps) is SkillPolish.Rewrite.Rejected
        )
    }

    @Test
    fun `rewrite 输出再打码并去重：卡号金额引号数字都遮、重复步骤只留一条`() {
        val r = SkillPolish.rewrite(
            "标题：退单 $card\n" +
                "1. 在「张三」那里付 ￥89\n" +
                "2. 输入订单号 12345678\n" +
                "3. 在「张三」那里付 ￥89\n" +
                "4. 把身份证 $idNo 发给客服",
            old.title, old.steps
        )
        assertTrue("应该解析成功：$r", r is SkillPolish.Rewrite.Changed)
        r as SkillPolish.Rewrite.Changed
        assertFalse("标题里的卡号被遮", card in r.title)
        assertTrue("标题留遮码占位符", PiiMask.CARD_MASK in r.title)
        assertEquals("重复的第三步合并掉", 3, r.steps.size)
        assertTrue("引号里的名字被遮", r.steps[0].contains("{值}"))
        assertTrue("金额被遮", r.steps[0].contains("{金额}"))
        assertFalse("引号原文不出现", "张三" in r.steps[0])
        assertTrue("长数字串被遮", r.steps[1].contains("{数字}"))
        assertFalse("订单号原文不出现", "12345678" in r.steps[1])
        assertTrue("身份证被遮", PiiMask.ID_MASK in r.steps[2])
    }

    @Test
    fun `rewrite 步骤封顶 24 条`() {
        val reply = "标题：新标题\n" + (1..30).joinToString("\n") { "$it. 第 $it 步" }
        val r = SkillPolish.rewrite(reply, old.title, old.steps)
        assertTrue(r is SkillPolish.Rewrite.Changed)
        assertEquals("最多 24 步", SkillDraft.MAX_STEPS, (r as SkillPolish.Rewrite.Changed).steps.size)
        assertEquals("留前 24 步", "第 24 步", r.steps.last())
    }

    @Test
    fun `rewrite 与现有完全一致说 Same，改标题或改一步才说 Changed`() {
        val same = SkillPolish.rewrite(
            "标题：退单\n1. 打开应用【{应用}】\n2. 点击界面上的一个控件\n3. 在输入框里填【{内容}】",
            old.title, old.steps
        )
        assertEquals("完全一致 → Same", SkillPolish.Rewrite.Same, same)
        val spaced = SkillPolish.rewrite(
            "标题： 退单 \n1.  打开应用【{应用}】\n2. 点击界面上的一个控件\n3. 在输入框里填【{内容}】",
            old.title, old.steps
        )
        assertEquals("空白折叠后一致也算 Same", SkillPolish.Rewrite.Same, spaced)
        val newTitle = SkillPolish.rewrite(
            "标题：退款\n1. 打开应用【{应用}】\n2. 点击界面上的一个控件\n3. 在输入框里填【{内容}】",
            old.title, old.steps
        )
        assertTrue("只改标题 → Changed", newTitle is SkillPolish.Rewrite.Changed)
        val newStep = SkillPolish.rewrite(
            "标题：退单\n1. 打开应用【{应用}】\n2. 点击界面上的一个控件\n3. 点提交",
            old.title, old.steps
        )
        assertTrue("只改一步 → Changed", newStep is SkillPolish.Rewrite.Changed)
    }

    @Test
    fun `applyText 按 revise 的六种结果分别说清，不假装改过`() {
        val texts = listOf(
            SkillPolish.applyText(SkillDraftBox.Revise.Revised(old)),
            SkillPolish.applyText(SkillDraftBox.Revise.Unchanged(old)),
            SkillPolish.applyText(SkillDraftBox.Revise.Expired(old)),
            SkillPolish.applyText(SkillDraftBox.Revise.NotPending(old)),
            SkillPolish.applyText(SkillDraftBox.Revise.Invalid),
            SkillPolish.applyText(SkillDraftBox.Revise.Missing)
        )
        assertEquals("六种结果六句话，不能串", 6, texts.toSet().size)
        assertTrue("改成要说明仍是待收下 / 收下才生效", "待收下" in texts[0] && "收下" in texts[0])
        assertTrue("未变化说实话", "没有可改" in texts[1])
        assertTrue("过期说过期", "过期" in texts[2])
        assertTrue("已收下不能说改成了", "不能再改" in texts[3])
        assertTrue("内容不完整说实话", "不完整" in texts[4])
        assertTrue("不在了说不在了", "不在了" in texts[5])
    }
}
