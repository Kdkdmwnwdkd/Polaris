package com.beichen.polaris.core.agent

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 完成判据（[DoneCriteria]，总表 §11.21.8 ①）。
 *
 * 这一组的每条都在守同一个东西：**「没核到」不许被说成「核过了」，也不许被说成「没过」**。
 * 三态里最容易写错的是第三态——把「这一回合没读屏」并进「没过」，会冤枉一次真的成功；
 * 并进「见到」，就是伪造完成。两种都不报错，只是结论全错。
 */
class DoneCriteriaTest {

    private fun screen(vararg texts: String) =
        DoneCriteria.Evidence(screens = texts.toList())

    // —— 写得出 ——

    @Test
    fun `三种前缀都认`() {
        val got = DoneCriteria.parse("出现：退款成功\n不出现：请输入支付密码\n工具成功：write_file")
        assertEquals(3, got.size)
        assertEquals(DoneCriteria.Kind.SCREEN, got[0].kind)
        assertEquals("退款成功", got[0].value)
        assertTrue("第二条必须是「不出现」", got[1].negate)
        assertEquals(DoneCriteria.Kind.TOOL, got[2].kind)
        assertEquals("write_file", got[2].value)
    }

    @Test
    fun `半角冒号与项目符号也认`() {
        val got = DoneCriteria.parse("- 出现: 退款成功\n1. 不出现：请输入支付密码")
        assertEquals("项目符号要剥掉", "退款成功", got[0].value)
        assertTrue(got[1].negate)
    }

    @Test
    fun `认不出的人话不丢，记成核不了`() {
        // 模型偶尔会写「订单状态看着对」这种句子。丢了它，用户以为没要求；
        // 当成「通过」，就是拿一句人话冒充一次验证。
        val got = DoneCriteria.parse("订单状态看着对")
        assertEquals(1, got.size)
        assertNull(got[0].kind)
        val r = DoneCriteria.judge(got, screen())
        assertTrue(r.items[0].verdict is DoneCriteria.Verdict.Unchecked)
        assertTrue((r.items[0].verdict as DoneCriteria.Verdict.Unchecked).why.contains("没法自动核对"))
    }

    @Test
    fun `只有前缀没有内容：整条丢掉`() {
        // 留着会渲染成「屏幕上出现「」」——像系统故障，也像一条真的判据。
        assertEquals(0, DoneCriteria.parse("出现：\n不出现：").size)
    }

    @Test
    fun `超长的一行不丢，记成核不了`() {
        // 丢掉等于「用户没提这条要求」。它确实写了，只是写得没法自动核。
        val long = "出现：" + "很长的说明".repeat(30)
        val got = DoneCriteria.parse(long)
        assertEquals(1, got.size)
        assertNull("不许当成可判的", got[0].kind)
        assertTrue("显示要截断", got[0].line.length <= DoneCriteria.MAX_LEN)
    }

    @Test
    fun `同一条判据写两遍只留一条`() {
        val got = DoneCriteria.parse("出现：退款成功\n出现： 退款成功\n出现：退款成功 ")
        assertEquals(1, got.size)
    }

    @Test
    fun `判据条数有上限`() {
        val raw = (1..20).joinToString("\n") { "出现：第${it}条" }
        assertEquals(DoneCriteria.MAX_ITEMS, DoneCriteria.parse(raw).size)
    }

    // —— 判得了 ——

    @Test
    fun `出现：屏上有，算见到`() {
        val r = DoneCriteria.judge(DoneCriteria.parse("出现：退款成功"), screen("""[{"text":"退款成功"}]"""))
        assertTrue(r.items[0].verdict is DoneCriteria.Verdict.Met)
        assertEquals(1, r.met)
    }

    @Test
    fun `出现：最后一屏没有，算没过`() {
        val r = DoneCriteria.judge(DoneCriteria.parse("出现：退款成功"), screen("""[{"text":"订单详情"}]"""))
        val v = r.items[0].verdict
        assertTrue(v is DoneCriteria.Verdict.Unmet)
        assertTrue((v as DoneCriteria.Verdict.Unmet).why.contains("最后读到的那一屏上没有"))
    }

    @Test
    fun `出现：一屏都没读到，只能说没法核`() {
        // 没读屏 ≠ 屏幕上没有。前者是「我不知道」，后者是「我看过了，没有」。
        val r = DoneCriteria.judge(DoneCriteria.parse("出现：退款成功"), DoneCriteria.Evidence())
        assertTrue(r.items[0].verdict is DoneCriteria.Verdict.Unchecked)
        assertEquals(0, r.unmet)
    }

    @Test
    fun `出现：中途闪过、后面翻页没了，仍算见到`() {
        // 成功提示常常一闪而过。用「最后一屏」判会报「明明显示过，却说没过」。
        val r = DoneCriteria.judge(
            DoneCriteria.parse("出现：提交成功"),
            screen("""[{"text":"提交成功"}]""", """[{"text":"首页"}]""")
        )
        assertTrue(r.items[0].verdict is DoneCriteria.Verdict.Met)
    }

    @Test
    fun `不出现：最后一屏还有，算没过`() {
        val r = DoneCriteria.judge(
            DoneCriteria.parse("不出现：请输入支付密码"),
            screen("""[{"text":"首页"}]""", """[{"text":"请输入支付密码"}]""")
        )
        val v = r.items[0].verdict
        assertTrue(v is DoneCriteria.Verdict.Unmet)
        assertTrue((v as DoneCriteria.Verdict.Unmet).why.contains("仍有"))
    }

    @Test
    fun `不出现：早先有、最后没了，算见到`() {
        // 验证码框关掉了就是这种情况：出现过，但现在已经不在。
        val r = DoneCriteria.judge(
            DoneCriteria.parse("不出现：请输入支付密码"),
            screen("""[{"text":"请输入支付密码"}]""", """[{"text":"退款成功"}]""")
        )
        assertTrue(r.items[0].verdict is DoneCriteria.Verdict.Met)
    }

    @Test
    fun `不出现：没读屏时不许判通过`() {
        // 这里是最危险的一处：空证据下顺着写「contains == false -> Met」，
        // 结果是一次无障碍没开就变成「都核过了」。
        val r = DoneCriteria.judge(DoneCriteria.parse("不出现：请输入支付密码"), DoneCriteria.Evidence())
        assertTrue(r.items[0].verdict is DoneCriteria.Verdict.Unchecked)
        assertEquals(0, r.met)
    }

    @Test
    fun `工具成功：成功过算见到，只失败算没过，没调用算没法核`() {
        val c = DoneCriteria.parse("工具成功：write_file")
        assertTrue(
            DoneCriteria.judge(c, DoneCriteria.Evidence(tools = listOf(DoneCriteria.ToolRun("write_file", true))))
                .items[0].verdict is DoneCriteria.Verdict.Met
        )
        assertTrue(
            DoneCriteria.judge(c, DoneCriteria.Evidence(tools = listOf(DoneCriteria.ToolRun("write_file", false))))
                .items[0].verdict is DoneCriteria.Verdict.Unmet
        )
        assertTrue(
            DoneCriteria.judge(c, DoneCriteria.Evidence(tools = listOf(DoneCriteria.ToolRun("read_file", true))))
                .items[0].verdict is DoneCriteria.Verdict.Unchecked
        )
    }

    // —— 说得清 ——

    @Test
    fun `没有判据就不说话`() {
        assertNull(DoneCriteria.judge(emptyList(), DoneCriteria.Evidence()).line())
    }

    @Test
    fun `全过时只说都见到了`() {
        val r = DoneCriteria.judge(
            DoneCriteria.parse("出现：退款成功\n工具成功：ui_tap"),
            DoneCriteria.Evidence(
                screens = listOf("""[{"text":"退款成功"}]"""),
                tools = listOf(DoneCriteria.ToolRun("ui_tap", true))
            )
        )
        assertEquals("判据都见到了（2 条）", r.line())
    }

    @Test
    fun `有没过的时候要先说没过，并说清是哪一条`() {
        val r = DoneCriteria.judge(
            DoneCriteria.parse("出现：退款成功\n出现：退款单号 88"),
            screen("""[{"text":"订单详情"}]""")
        )
        val line = r.line().orEmpty()
        assertTrue(line.startsWith("判据 0/2 条见到"))
        assertTrue("要指出第一条没过的", line.contains("退款成功"))
    }

    @Test
    fun `没法核时回执要说清为什么，不能只说见到几条`() {
        // 「判据 0/1 条见到」会让人以为「不合格」；真正的结论是「我没看到屏幕」。
        val line = DoneCriteria.judge(DoneCriteria.parse("出现：退款成功"), DoneCriteria.Evidence()).line()
        assertTrue("要说没读到屏幕，实际：$line", line.orEmpty().contains("没读到屏幕"))
    }

    // —— 证据边界 ——

    @Test
    fun `只认计划批准之后的观察`() {
        // 批准前那一屏属于探查阶段。拿它当证据，「不出现：请输入支付密码」
        // 会因为探查时没看到验证码而凭空通过。
        val history: List<ChatMessage> = listOf(
            ToolMessage(id = "a", name = "ui_tree", content = """[{"text":"请输入支付密码"}]"""),
            AssistantMessage(content = "先提计划"),
            ToolMessage(id = "b", name = "plan_propose", content = "用户已批准计划"),
            ToolMessage(id = "c", name = "ui_tree", content = """[{"text":"退款成功"}]""")
        )
        val ev = DoneCriteria.evidence(history)
        assertEquals(1, ev.screens.size)
        assertTrue(ev.screens[0].contains("退款成功"))
    }

    @Test
    fun `计划被重提时，只认最后一次批准之后的观察`() {
        // 第一次计划被拒、改了再提：第一版期间那一屏属于「上一版计划」，
        // 拿它证明第二版做完了，等于用别的尝试给这次背书。
        val history: List<ChatMessage> = listOf(
            ToolMessage(id = "p1", name = "plan_propose", content = "用户已批准计划"),
            ToolMessage(id = "s1", name = "ui_tree", content = """[{"text":"退款成功"}]""""),
            ToolMessage(id = "p2", name = "plan_propose", content = "用户已批准计划"),
            ToolMessage(id = "s2", name = "ui_tree", content = """[{"text":"订单详情"}]"""")
        )
        val report = DoneCriteria.judge(
            DoneCriteria.parse("出现：退款成功"),
            DoneCriteria.evidence(history)
        )
        assertTrue("只能看第二版计划之后的屏", report.items[0].verdict is DoneCriteria.Verdict.Unmet)
    }

    @Test
    fun `读屏失败不算空屏`() {
        // 失败是「我不知道」，不是「屏幕上什么都没有」。
        val history: List<ChatMessage> = listOf(
            ToolMessage(id = "a", name = "plan_propose", content = "用户已批准计划"),
            ToolMessage(id = "b", name = "ui_tree", content = "无障碍服务未开启", isError = true)
        )
        val ev = DoneCriteria.evidence(history)
        assertEquals(0, ev.screens.size)
        assertEquals(1, ev.tools.size)
        assertTrue(!ev.tools[0].ok)
    }

    @Test
    fun `没提过计划就没有证据`() {
        val history: List<ChatMessage> = listOf(
            UserMessage("看看屏幕"),
            ToolMessage(id = "a", name = "ui_tree", content = """[{"text":"首页"}]""")
        )
        assertEquals(0, DoneCriteria.evidence(history).screens.size)
    }

    // —— 判据与计划同生命周期 ——

    @Test
    fun `计划被清空或过期后，判据一起失效`() {
        // 上一件事的判据判这一件事，结论全错还不报错——所以判据必须挂在剧本上。
        val c = DoneCriteria.parse("出现：退款成功")
        ActivePlaybook.start(listOf("点「确认退款」"), c)
        assertEquals(1, ActivePlaybook.doneCriteria().size)

        ActivePlaybook.reset()
        assertEquals(0, ActivePlaybook.doneCriteria().size)

        ActivePlaybook.start(listOf("点「确认退款」"), c)
        ActivePlaybook.startExpired(listOf("点「确认退款」"), Playbook.TTL_MS + 1_000L)
        assertEquals("过期即失效", 0, ActivePlaybook.doneCriteria().size)
        ActivePlaybook.reset()
    }

    @Test
    fun `空计划不保留判据`() {
        // 剧本本来就是 null（拦住所有动作没有意义），判据跟着一起不成立。
        ActivePlaybook.start(emptyList(), DoneCriteria.parse("出现：退款成功"))
        assertEquals(0, ActivePlaybook.doneCriteria().size)
        ActivePlaybook.reset()
    }
}
