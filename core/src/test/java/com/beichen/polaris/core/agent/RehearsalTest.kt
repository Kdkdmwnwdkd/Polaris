package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两段式的演练账本（§11.21.1）。
 *
 * 这里钉的都不是「跑不跑得起来」，而是「用户会不会被误导」：
 *  - 该拦的没拦（没演练就提交批准）→ 用户以为它看过了，其实没有；
 *  - 该报的没报（出界步）→ 批准时不知道钱要出去；
 *  - 报了不该报的（每页都有的「确认」）→ 用户学会闭眼点，防护归零。
 */
class RehearsalTest {

    // —— 解析 ——

    @Test
    fun `去掉序号与项目符号`() {
        val steps = Rehearsal.parse("1. 打开「我的订单」\n2) 点「申请退款」\n- 完成")
        assertEquals(listOf(1, 2, 3), steps.map { it.index })
        assertEquals("打开「我的订单」", steps[0].text)
        assertEquals("点「申请退款」", steps[1].text)
    }

    @Test
    fun `抽取引号里的目标作为锚点`() {
        assertEquals("申请退款", Rehearsal.anchorOf("点「申请退款」"))
        assertEquals("确定", Rehearsal.anchorOf("点『确定』"))
        assertEquals("发送", Rehearsal.anchorOf("""点"发送""""))
        assertNull(Rehearsal.anchorOf("想一想怎么做"))
    }

    @Test
    fun `重复步骤不去重`() {
        // 同一屏连点两次确认是真实存在的：去重会让编号与实际步骤错位。
        val steps = Rehearsal.parse("点「确认」\n点「确认」")
        assertEquals(2, steps.size)
    }

    // —— 出界判定 ——

    @Test
    fun `资金与交易词算出界`() {
        val r = Rehearsal.of(Rehearsal.parse("点「立即支付」"))
        assertEquals(Rehearsal.Kind.OUT_OF_BOUNDS, r.risks.single().kind)
    }

    @Test
    fun `外发删除授权提交都算出界`() {
        listOf("点「发送」", "点「删除」", "点「授权」", "点「提交」").forEach { step ->
            val r = Rehearsal.of(Rehearsal.parse(step))
            assertEquals("[$step]", Rehearsal.Kind.OUT_OF_BOUNDS, r.risks.single().kind)
        }
    }

    @Test
    fun `申请退款是边界内，确认退款才出界`() {
        val inBound = Rehearsal.of(Rehearsal.parse("点「申请退款」"), Rehearsal.Verified(ok = setOf(1)))
        assertTrue(inBound.risks.isEmpty())
        val out = Rehearsal.of(Rehearsal.parse("点「确认退款」"), Rehearsal.Verified(ok = setOf(1)))
        assertEquals(Rehearsal.Kind.OUT_OF_BOUNDS, out.risks.single().kind)
    }

    @Test
    fun `单独一个确认不算出界`() {
        // 「确认」每个页面都有，命中率接近 100%，那样等于每步都弹窗。
        val r = Rehearsal.of(Rehearsal.parse("点「确认」"))
        assertTrue(r.risks.isEmpty())
    }

    @Test
    fun `卸载算不可撤`() {
        val r = Rehearsal.of(Rehearsal.parse("卸载「某某应用」"))
        assertEquals(Rehearsal.Kind.IRREVERSIBLE, r.risks.single().kind)
    }

    @Test
    fun `一步只报最高档`() {
        // 「注销」既是出界也不可撤；报两条会让卡片变吵，也不改变用户要做什么。
        val r = Rehearsal.of(Rehearsal.parse("点「注销账号」"))
        assertEquals(1, r.risks.size)
        assertEquals(Rehearsal.Kind.OUT_OF_BOUNDS, r.risks.single().kind)
    }

    // —— 演练闸门 ——

    @Test
    fun `有锚点没验证就挡住`() {
        val r = Rehearsal.of(Rehearsal.parse("点「申请退款」"))
        assertTrue(r.blocked)
        assertEquals(1, r.needsRehearsal.size)
    }

    @Test
    fun `没有锚点的步骤不挡`() {
        // 「读一下 config.json」不需要看界面，拿它当演练对象是浪费一轮。
        val r = Rehearsal.of(Rehearsal.parse("读一下 config.json"))
        assertFalse(r.blocked)
    }

    @Test
    fun `验证通过就放行`() {
        val r = Rehearsal.of(
            Rehearsal.parse("点「申请退款」"),
            Rehearsal.Verified(ok = setOf(1))
        )
        assertFalse(r.blocked)
        assertTrue(r.risks.none { it.kind == Rehearsal.Kind.UNLOCATED })
    }

    @Test
    fun `找不到目标要单独报未定位`() {
        val r = Rehearsal.of(
            Rehearsal.parse("点「申请退款」"),
            Rehearsal.Verified(missing = setOf(1))
        )
        assertFalse(r.blocked)
        assertEquals(Rehearsal.Kind.UNLOCATED, r.risks.single().kind)
        assertTrue(r.cardLines().single().contains("没找到"))
    }

    @Test
    fun `标记跳过的不要求演练`() {
        val r = Rehearsal.of(
            Rehearsal.parse("读一下「配置」"),
            Rehearsal.Verified(skipped = setOf(1))
        )
        assertFalse(r.blocked)
    }

    @Test
    fun `屏幕里有的锚点自动算已演练`() {
        // 工具自己读到了，就不该再让模型自报——这是唯一不靠自报的证据。
        val r = Rehearsal.of(
            Rehearsal.parse("点「申请退款」"),
            Rehearsal.Verified(),
            screenText = """[{"text":"申请退款","clickable":true}]"""
        )
        assertFalse(r.blocked)
    }

    @Test
    fun `屏幕证据优先于模型自报的没找到`() {
        // 模型说没找到、屏上却有：以屏幕为准。反过来（屏上没有、模型说找到了）
        // 也放行，因为目标可能在还没打开的那一页。
        val r = Rehearsal.of(
            Rehearsal.parse("点「申请退款」"),
            Rehearsal.Verified(missing = setOf(1)),
            screenText = """[{"text":"申请退款"}]"""
        )
        assertTrue(r.risks.none { it.kind == Rehearsal.Kind.UNLOCATED })
    }

    @Test
    fun `缺一步验证仍然挡住`() {
        val r = Rehearsal.of(
            Rehearsal.parse("点「申请退款」\n点「确认退款」"),
            Rehearsal.Verified(ok = setOf(1))
        )
        assertTrue(r.blocked)
        assertEquals(2, r.needsRehearsal.single().index)
    }

    // —— 回填解析 ——

    @Test
    fun `验证回填支持等号与冒号`() {
        val v = Rehearsal.parseVerified("1=ok;2:missing，3=skip")
        assertEquals(setOf(1), v.ok)
        assertEquals(setOf(2), v.missing)
        assertEquals(setOf(3), v.skipped)
    }

    @Test
    fun `认不出的回填不当作已验`() {
        // 「没看懂」必须继续挡，不能变成放行——这是闸门唯一的安全方向。
        val v = Rehearsal.parseVerified("1=也许吧")
        assertEquals(Rehearsal.Verified(), v)
    }

    // —— 卡片与简报 ——

    @Test
    fun `卡片行数与步骤一致且风险写在行尾`() {
        val r = Rehearsal.of(
            Rehearsal.parse("打开「订单」\n点「确认退款」"),
            Rehearsal.Verified(ok = setOf(1, 2))
        )
        val lines = r.cardLines()
        assertEquals(2, lines.size)
        assertFalse(lines[0].contains("⚠️"))
        assertTrue(lines[1].contains("出界"))
    }

    @Test
    fun `没有风险时不出总结行`() {
        val r = Rehearsal.of(Rehearsal.parse("打开「订单」"), Rehearsal.Verified(ok = setOf(1)))
        assertNull(r.headline())
    }

    @Test
    fun `总结行按档计数`() {
        val r = Rehearsal.of(
            Rehearsal.parse("点「确认退款」\n卸载「某应用」\n点「某某」"),
            Rehearsal.Verified(missing = setOf(3))
        )
        val h = r.headline()!!
        assertTrue(h, h.contains("1 步会出界"))
        assertTrue(h, h.contains("1 步不可撤"))
        assertTrue(h, h.contains("1 步没找到目标"))
    }

    @Test
    fun `简报要求不重新规划`() {
        val r = Rehearsal.of(Rehearsal.parse("点「申请退款」"), Rehearsal.Verified(ok = setOf(1)))
        val brief = r.brief()
        assertTrue(brief, brief.contains("不要重新规划"))
    }

    @Test
    fun `简报把未定位与出界分开说`() {
        val r = Rehearsal.of(
            Rehearsal.parse("点「确认退款」\n点「某某」"),
            Rehearsal.Verified(missing = setOf(2))
        )
        val brief = r.brief()
        // 未定位的步：先重新找，找不到就停
        assertTrue(brief, brief.contains("先 ui_tree 重新找"))
        // 出界的步：走到它之前等用户确认
        assertTrue(brief, brief.contains("必须停下来等用户确认"))
    }

    @Test
    fun `未演练的退回话里带锚点`() {
        val r = Rehearsal.of(Rehearsal.parse("点「申请退款」"))
        val req = Rehearsal.rehearsalRequest(r)
        assertTrue(req, req.contains("申请退款"))
        assertTrue(req, req.contains("verified"))
    }
}
