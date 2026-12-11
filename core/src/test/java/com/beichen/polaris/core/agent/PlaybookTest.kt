package com.beichen.polaris.core.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 执行期守门（[Playbook]）：用户批的计划只覆盖它自己那几步。
 *
 * 这里守的不是「提示词写得够不够狠」——那是没有判据的。守的是：
 * **计划外的出界动作必须在代码层被拦下**，不管模型怎么解释自己的动机。
 * 第一版最容易犯的错有两个方向：拦太宽（每步都问，用户学会闭眼点）、
 * 拦太窄（漏掉付款那一步，钱出去了）。
 */
class PlaybookTest {

    private fun play(vararg steps: String) = Playbook(steps.toList(), startedAt = 0L, ttlMs = 1_000L)

    @Test
    fun `计划里写了这一步：放行`() {
        val p = play("1. 打开「我的订单」", "2. 点「确认支付」", "3. 截屏")
        assertNull(p.blocks("确认支付"))
    }

    @Test
    fun `计划里的词与按钮文案对得上：放行`() {
        // 「付款」与「支付」算不算同一个意思？这里**故意不做同义词合并**。
        // 合并稍不留神就会把「查看付款记录」当成覆盖了「确认支付」——误放行
        // 的代价是钱出去，误拦的代价是多批一次。计划要写按钮上的词，而模型
        // 刚刚在界面上看见过它，抄下来是自然动作。
        val p = play("1. 打开订单页", "2. 完成支付")
        assertNull(p.blocks("立即支付"))
    }

    @Test
    fun `计划里没提这笔钱：拦下并报命中的词`() {
        val p = play("1. 打开「我的订单」", "2. 读订单号", "3. 截屏发我")
        assertEquals("支付", p.blocks("确认支付"))
        assertTrue("拒绝文案要说清是哪一步超范围", p.refusal("支付").contains("不在你批准的计划里"))
    }

    @Test
    fun `只批了查订单，顺手点确认支付：必须拦`() {
        // 这是这条规则存在的唯一理由。模型很擅长给自己找理由：
        // 「用户的目标是退款，退款就要先付款」。用户批的是三步，不是一张支票。
        val p = play("查询订单状态")
        assertNotNull(p.blocks("确认支付"))
    }

    @Test
    fun `边界内的动作一律放行`() {
        val p = play("打开设置")
        // 这些词一个都不在出界表里：不看计划也不该多说一句。
        assertNull(p.blocks("返回"))
        assertNull(p.blocks("向下滑动"))
        assertNull(p.blocks("搜索 电池"))
        // 「申请退款」边界内（商家还没处理，可撤）；只有「确认退款」才出界。
        assertNull(p.blocks("申请退款"))
    }

    @Test
    fun `无文案的调用放行（坐标点击判不出对象）`() {
        val p = play("打开设置")
        // 判不出对象就不假装判得出：宁可漏这一种，也不能让所有坐标点击
        // 都变成「计划外」，那等于把 ui_tap 废掉。
        assertNull(p.blocks(""))
        assertNull(p.blocks("   "))
    }

    @Test
    fun `过期即失效，不再拦人`() {
        val p = Playbook(listOf("查订单"), startedAt = 0L, ttlMs = 1_000L)
        assertNotNull("在期内要拦", p.blocks("确认支付"))
        assertTrue("超时后应视为过期", p.expired(now = 2_000L))
    }

    @Test
    fun `新计划覆盖旧计划`() {
        ActivePlaybook.reset()
        ActivePlaybook.start(listOf("打开设置"))
        assertNotNull(ActivePlaybook.gate("确认支付"))
        // 用户重新批了一份确实要付款的计划：旧剧本必须让位，否则又是一次误拦。
        ActivePlaybook.start(listOf("点「确认支付」完成下单"))
        assertNull(ActivePlaybook.gate("确认支付"))
        ActivePlaybook.reset()
    }

    @Test
    fun `空计划不拦任何东西`() {
        // 一张什么都没写的授权书不能当支票用。若这里拦，用户批了个空计划，
        // 之后干什么都被拒——而且看起来像「系统坏了」，没法解释。
        val p = Playbook(emptyList(), startedAt = 0L, ttlMs = 1_000L)
        assertNull(p.blocks("确认支付"))
        assertNull(p.blocks("批量删除"))
    }

    @Test
    fun `没有计划时什么都不拦`() {
        ActivePlaybook.reset()
        assertNull(ActivePlaybook.gate("确认支付"))
        assertNull(ActivePlaybook.gate("批量删除"))
        assertTrue(ActivePlaybook.steps().isEmpty())
    }

    @Test
    fun `过期的剧本在守门时自动清掉`() {
        ActivePlaybook.reset()
        ActivePlaybook.startExpired(listOf("查订单"), ageMs = Playbook.TTL_MS + 1)
        assertNull("过期剧本不该再拦", ActivePlaybook.gate("确认支付"))
        assertTrue("并且应该被清掉，别留在内存里", ActivePlaybook.steps().isEmpty())
        ActivePlaybook.reset()
    }

    @Test
    fun `动作文案取自参数，text 优先于 label`() {
        val args = buildJsonObject {
            put("label", "次要按钮")
            put("text", "确认支付")
        }
        assertEquals("确认支付", Playbook.actionOf(args))
        assertEquals("", Playbook.actionOf(buildJsonObject { put("x", 540); put("y", 1200) }))
    }
}
