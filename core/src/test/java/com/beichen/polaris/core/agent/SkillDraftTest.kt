package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.5 第一格 触发闸门 / 抽象动作清单 / 落盘前打码（SkillDraft）的纯口径。
 *
 * 每条都对着一种「不报错、只是把技能草案做歪」的坏法：
 *  - 半截回合也起草 → 把「被打断的几步」记成做法；
 *  - 一步就成也起草 / 照技能办成再起草 → 垃圾卡刷屏、技能自我繁殖；
 *  - 抽象动作里带参数或坐标 → 订单号、收款人跟着草稿出设备；
 *  - 打码漏了引号 / 金额 / 成组数字 / 证件号，或打两遍变样 → 敏感值落进草稿箱；
 *  - 「继续」被当成任务目标 → 起草出一张叫「继续」的卡。
 */
class SkillDraftTest {

    @Test
    fun `口径常量：至少 3 步、待收下 20 份、30 天过期、最多 24 步`() {
        assertEquals("至少三步动作才算可复用", 3, SkillDraft.MIN_ACCEPTED_STEPS)
        assertEquals("待收下上限 20 份", 20, SkillDraft.MAX_DRAFTS)
        assertEquals("30 天过期", 30L * 24 * 60 * 60 * 1000, SkillDraft.TTL_MS)
        assertEquals("TTL 就是 2592000000 毫秒", 2_592_000_000L, SkillDraft.TTL_MS)
        assertEquals("一次最多收 24 步", 24, SkillDraft.MAX_STEPS)
        assertEquals("正常结束的状态字面值", "completed", SkillDraft.STATUS_COMPLETED)
        assertEquals("照着技能办的工具名", "use_skill", SkillDraft.SKILL_TOOL)
        assertEquals("拒绝确认的结果码", "approval_denied", SkillDraft.DENIED_CODE)
    }

    @Test
    fun `触发闸门：只有正常结束 + 至少 3 步 + 没照技能 + 没被拒才起草`() {
        assertTrue("completed + 3 步 + 两清：该起草", SkillDraft.shouldDraft("completed", 3, false, false))
        assertTrue("多于 3 步也行", SkillDraft.shouldDraft("completed", 9, false, false))
        assertFalse("只有 2 步：不起草", SkillDraft.shouldDraft("completed", 2, false, false))
        assertFalse("0 步：不起草", SkillDraft.shouldDraft("completed", 0, false, false))
        assertFalse("照已有技能办成：不再起草（防自我繁殖）", SkillDraft.shouldDraft("completed", 6, true, false))
        assertFalse("被拒过确认：不起草", SkillDraft.shouldDraft("completed", 6, false, true))
    }

    @Test
    fun `除 completed 外的结束状态一律不起草（没做完的不算做法）`() {
        for (status in listOf(
            "cancelled", "failed", "stopped", "max_steps", "budget_exceeded",
            "deadline_exceeded", "inline_reply", "unknown", ""
        )) {
            assertFalse("$status 不是正常结束，不能起草", SkillDraft.shouldDraft(status, 8, false, false))
        }
    }

    @Test
    fun `目标原话可用性：空、空白、「继续」都不算任务目标`() {
        assertTrue("正常目标可用", SkillDraft.usableGoal("帮我在京东退掉订单"))
        assertTrue("带空白的正常目标也可用", SkillDraft.usableGoal("  打开设置  "))
        assertFalse("空串不可用", SkillDraft.usableGoal(""))
        assertFalse("全空白不可用", SkillDraft.usableGoal("   \n\t "))
        assertFalse("「继续」是续跑口令，不是新任务", SkillDraft.usableGoal("继续"))
        assertFalse("带空白的「继续」同样不可用", SkillDraft.usableGoal("  继续  "))
    }

    @Test
    fun `抽象动作：看一眼就走的返回 null，动作给模板，参数只用占位符`() {
        for (tool in listOf(
            "ui_tree", "ui_screenshot", "ocr_image", "app_list", "shell_jobs",
            "memory_list", "memory_search", "conversation_search", "knowledge_search",
            "todo_read", "github_status", "github_log", "github_diff", "web_snapshot",
            "web_search", "device_notifications", "device_foreground_app",
            "ask_user", "hand_off", "echo_intent", "plan_propose"
        )) {
            assertNull("$tool 不是动作，不计数", SkillDraft.abstractStep(tool))
            assertFalse("$tool 不算动作工具", SkillDraft.isActionTool(tool))
        }
        assertNotNull("ui_tap 是动作", SkillDraft.abstractStep("ui_tap"))
        assertEquals("点击模板没有坐标", "点击界面上的一个控件", SkillDraft.abstractStep("ui_tap"))
        assertEquals("输入只留占位符", "在输入框里填【{内容}】", SkillDraft.abstractStep("ui_input"))
        assertEquals("语义动作只留动作占位符", "对界面元素做语义动作【{动作}】", SkillDraft.abstractStep("ui_act"))
        assertEquals("命令只留命令占位符", "执行一条命令【{命令}】", SkillDraft.abstractStep("shell_run"))
        assertEquals("打开应用只留应用占位符", "打开应用【{应用}】", SkillDraft.abstractStep("app_launch"))
    }

    @Test
    fun `不认识的工具也算一步，兜底只说工具名（不编参数）`() {
        val s = SkillDraft.abstractStep("future_tool_xyz")
        assertNotNull("未知工具也算动作", s)
        assertTrue("兜底要说工具名：$s", "future_tool_xyz" in s.orEmpty())
        assertTrue("未知工具应按动作计", SkillDraft.isActionTool("future_tool_xyz"))
        val long = SkillDraft.abstractStep("a".repeat(100))
        assertNotNull(long)
        assertTrue("超长工具名要截断，不能把整token 塞进步骤", long.orEmpty().length <= 36)
    }

    @Test
    fun `打码：卡号、身份证、金额、引号、成组数字全换占位符`() {
        val card = "帮我用 6222 0212 3456 7894 付一下"
        val outCard = SkillDraft.scrub(card)
        assertTrue("银行卡号必须被遮：$outCard", "6222" !in outCard && "7894" !in outCard)
        assertTrue("用 PiiMask 的同一句遮法：$outCard", PiiMask.CARD_MASK in outCard)

        val id = "身份证 11010519491231002X 也填一下"
        val outId = SkillDraft.scrub(id)
        assertTrue("身份证必须被遮：$outId", "110105" !in outId)
        assertTrue("用 PiiMask 的同一句遮法：$outId", PiiMask.ID_MASK in outId)

        assertEquals("￥89 是金额", "退款 {金额} 元", SkillDraft.scrub("退款 ￥89 元"))
        assertEquals("89.50 元是金额", "退款 {金额}", SkillDraft.scrub("退款 89.50 元"))
        assertEquals("引号里的值换成占位符", "给{值}转 {金额}", SkillDraft.scrub("给「张三」转 ￥500"))
        assertEquals("成组数字换占位符", "退掉订单 {数字}", SkillDraft.scrub("退掉订单 20261127001"))
        assertEquals("带分隔的成组数字也要抹", "卡 {数字}", SkillDraft.scrub("卡 1234-5678"))
    }

    @Test
    fun `打码的收边：空白折叠、超长截断留省略号、空串、幂等`() {
        assertEquals("换行与连续空白压成一个空格", "打开 设置 然后 保存", SkillDraft.scrub("  打开\n\n设置   然后\t保存 "))
        assertEquals("空串返回空串", "", SkillDraft.scrub(""))
        assertEquals("全空白返回空串", "", SkillDraft.scrub("  \n "))
        assertEquals("max=0 返回空串", "", SkillDraft.scrub("打开设置", 0))

        val long = "帮".repeat(100)
        val cut = SkillDraft.scrub(long, 12)
        assertEquals("截到 max 长度（含省略号）", 12, cut.length)
        assertTrue("截断要留省略号", cut.endsWith("…"))

        val samples = listOf(
            "给「张三」转 ￥500，订单 20261127001",
            "身份证 11010519491231002X 和卡 6222021234567894",
            "打开设置"
        )
        for (s in samples) {
            val once = SkillDraft.scrub(s)
            assertEquals("打码必须幂等：$s", once, SkillDraft.scrub(once))
        }
    }

    @Test
    fun `标题：取打码后的目标开头、截到 24 字、空白返回 null`() {
        assertNull("空目标没有标题", SkillDraft.titleOf("   "))
        val t = SkillDraft.titleOf("帮我在京东退掉订单 20261127001")
        assertNotNull(t)
        assertTrue("标题也打码：$t", "20261127001" !in t.orEmpty())
        assertEquals("标题截到 24 字", SkillDraft.TITLE_MAX, SkillDraft.titleOf("帮".repeat(80))?.length)
        assertEquals("目标短于 24 字就原样", "打开设置", SkillDraft.titleOf("打开设置"))
    }
}
