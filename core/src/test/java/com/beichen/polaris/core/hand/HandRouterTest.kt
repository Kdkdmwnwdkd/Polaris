package com.beichen.polaris.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「手」路由的行为断言（2026-12-06，总表 §5.2）。
 *
 * ## 这批断言守的是什么
 *
 * 路由的四条规则里，只有一条在真机上会「响」——都不通时用户看得见失败。
 * 另外三条全是**静默错**：
 *
 * 1. 读树路由到 shell → 返回一句含糊的失败，模型以为这页读不到，换 App 去了；
 * 2. 中文走 shell → `input text 你好` 静默不输入，界面没变，回执判 `_no_effect`，
 *    提示"请确认目标 clickable 是否被弹窗遮挡"——**完全指错方向**；
 * 3. 优先级反转 → 无障碍明明正常却走 shell，丢掉动作回执，质量下降但没人报错。
 *
 * 三条都不能靠真机发现，只能靠这里。
 */

private fun acc(available: Boolean, reason: String? = if (available) null else "服务未连接") =
    HandDeclaration(HandId.ACCESSIBILITY, available, reason)

private fun sh(available: Boolean, reason: String? = if (available) null else "未配对") =
    HandDeclaration(HandId.SHELL, available, reason)

class HandRouterTest {

    // ---------- 能力表：读树类只有无障碍 ----------

    @Test
    fun `读界面只能走无障碍`() {
        val d = HandRouter.route(HandAction.ReadTree, listOf(acc(true), sh(true)))
        assertEquals(HandDecision.Use(HandId.ACCESSIBILITY, "该动作需要读取界面结构，只有无障碍能做"), d)
    }

    @Test
    fun `无障碍挂掉时读界面不被路由到 shell`() {
        val d = HandRouter.route(HandAction.ReadTree, listOf(acc(false), sh(true)))
        assertTrue("必须拒绝，而不是退到 shell", d is HandDecision.Refuse)
        assertEquals("needs_accessibility", (d as HandDecision.Refuse).code)
    }

    @Test
    fun `按文本点击同样只能走无障碍`() {
        val d = HandRouter.route(HandAction.TapNode("发送"), listOf(acc(false), sh(true)))
        assertEquals("needs_accessibility", (d as HandDecision.Refuse).code)
    }

    @Test
    fun `拒绝读界面时要说明去哪开无障碍`() {
        val d = HandRouter.route(HandAction.ReadTree, listOf(acc(false, "服务被系统回收"), sh(true)))
        val hint = (d as HandDecision.Refuse).hint
        assertTrue("要给出可执行的下一步", hint.contains("设置 → 无障碍"))
        assertTrue("要说明为什么 shell 不行", hint.contains("input"))
        assertTrue("要带上当前状态", hint.contains("服务被系统回收"))
    }

    // ---------- 参数：非 ASCII 送不进 input text ----------

    @Test
    fun `中文文本不会路由到 shell`() {
        val d = HandRouter.route(HandAction.TypeText("你好"), listOf(acc(false), sh(true)))
        assertTrue(d is HandDecision.Refuse)
        assertEquals("input_needs_accessibility", (d as HandDecision.Refuse).code)
    }

    @Test
    fun `中文文本在无障碍可用时正常走无障碍`() {
        val d = HandRouter.route(HandAction.TypeText("你好"), listOf(acc(true), sh(true)))
        assertTrue(d is HandDecision.Use)
        assertEquals(HandId.ACCESSIBILITY, (d as HandDecision.Use).hand)
    }

    @Test
    fun `纯 ASCII 文本允许退回 shell`() {
        val d = HandRouter.route(HandAction.TypeText("hello world 123"), listOf(acc(false), sh(true)))
        assertEquals(HandDecision.Use(HandId.SHELL, "无障碍不可用，退回调试通道"), d)
    }

    @Test
    fun `换行和制表符也算不可送达`() {
        assertFalse(HandRouter.isShellTypeable("hello\nworld"))
        assertFalse(HandRouter.isShellTypeable("a\tb"))
    }

    @Test
    fun `空串放行——参数校验是上层的事`() {
        assertTrue(HandRouter.isShellTypeable(""))
    }

    @Test
    fun `emoji 不可送达`() {
        assertFalse(HandRouter.isShellTypeable("👍"))
    }

    @Test
    fun `中文提示要说出真实原因，不能只说失败`() {
        val d = HandRouter.route(HandAction.TypeText("你好"), listOf(acc(false), sh(true)))
        val hint = (d as HandDecision.Refuse).hint
        assertTrue(hint.contains("ASCII"))
        assertTrue("不能让用户以为是无障碍坏了", hint.contains("无障碍"))
    }

    // ---------- 可用性：优先级 ----------

    @Test
    fun `两只手都在时点坐标走无障碍`() {
        val d = HandRouter.route(HandAction.Tap(100, 200), listOf(acc(true), sh(true)))
        assertEquals(HandDecision.Use(HandId.ACCESSIBILITY, "无障碍可用，优先走完整链路"), d)
    }

    @Test
    fun `无障碍挂了点坐标退 shell`() {
        val d = HandRouter.route(HandAction.Tap(100, 200), listOf(acc(false), sh(true)))
        assertEquals(HandDecision.Use(HandId.SHELL, "无障碍不可用，退回调试通道"), d)
    }

    @Test
    fun `滑动与系统键同样可以退 shell`() {
        assertTrue(
            HandRouter.route(HandAction.Swipe(0, 0, 0, 100, 300), listOf(acc(false), sh(true)))
                is HandDecision.Use
        )
        assertTrue(
            HandRouter.route(HandAction.Key("back"), listOf(acc(false), sh(true)))
                is HandDecision.Use
        )
    }

    // ---------- 都不可用：逐条说清 ----------

    @Test
    fun `两条路都断时要逐条列出原因`() {
        val d = HandRouter.route(
            HandAction.Tap(1, 1),
            listOf(acc(false, "服务未连接"), sh(false, "未配对无线调试"))
        )
        assertEquals("no_hand_available", (d as HandDecision.Refuse).code)
        assertTrue(d.hint.contains("服务未连接"))
        assertTrue(d.hint.contains("未配对无线调试"))
    }

    @Test
    fun `空手列表不崩，给出可读拒绝`() {
        val d = HandRouter.route(HandAction.Tap(1, 1), emptyList())
        assertEquals("no_hand_available", (d as HandDecision.Refuse).code)
        assertTrue(d.hint.contains("未接入"))
    }

    // ---------- 决策唯一性 ----------

    @Test
    fun `每个动作只会交给一只手`() {
        val actions = listOf(
            HandAction.Tap(1, 1),
            HandAction.Swipe(0, 0, 1, 1, 100),
            HandAction.TypeText("abc"),
            HandAction.Key("home"),
            HandAction.TapNode("确定"),
            HandAction.ReadTree
        )
        actions.forEach { a ->
            listOf(listOf(acc(true), sh(true)), listOf(acc(false), sh(true))).forEach { hands ->
                val d = HandRouter.route(a, hands)
                if (d is HandDecision.Use) {
                    // Use 只有单个 hand 字段，结构上即唯一；这里守的是"不许返回两只手"
                    assertTrue(d.hand == HandId.ACCESSIBILITY || d.hand == HandId.SHELL)
                }
            }
        }
    }
}
