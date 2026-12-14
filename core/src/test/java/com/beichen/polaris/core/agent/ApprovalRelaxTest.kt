package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.3 (3)：放宽审批要按住 1.5 秒才生效，任务进行中一律冻结。
 *
 * 这里钉的是纯判定；手势与「写入口有没有真的拦」由 R08 harness 的源码断言钉，
 * 「撤销路径也走 applyRaw 所以同一条冻结」由 SettingUndoFacadeTest 那层覆盖。
 */
class ApprovalRelaxTest {

    @Test
    fun `只有往宽松方向调才需要按住`() {
        assertTrue("逐步确认 → 智能审核是放宽", ApprovalRelax.needsHold(ApprovalTier.STRICT, ApprovalTier.STANDARD))
        assertTrue("智能审核 → 完全放权是放宽", ApprovalRelax.needsHold(ApprovalTier.STANDARD, ApprovalTier.AUTO))
        assertTrue("跨两级也是放宽", ApprovalRelax.needsHold(ApprovalTier.STRICT, ApprovalTier.AUTO))
        assertFalse("完全放权 → 智能审核是收紧，点一下即可", ApprovalRelax.needsHold(ApprovalTier.AUTO, ApprovalTier.STANDARD))
        assertFalse("智能审核 → 逐步确认是收紧", ApprovalRelax.needsHold(ApprovalTier.STANDARD, ApprovalTier.STRICT))
        assertFalse("同档不算放宽", ApprovalRelax.needsHold(ApprovalTier.AUTO, ApprovalTier.AUTO))
    }

    @Test
    fun `脏档位按智能审核算，不据此放大权限`() {
        // 坏配置退到 STANDARD：AUTO → 脏值 = 收紧（不用按住）；脏值 → AUTO = 放宽（要按住）
        assertFalse(ApprovalRelax.needsHold(ApprovalTier.AUTO, "NOPE"))
        assertTrue(ApprovalRelax.needsHold("NOPE", ApprovalTier.AUTO))
        assertTrue(ApprovalRelax.needsHold(null, ApprovalTier.AUTO))
    }

    @Test
    fun `任务进行中冻结一切放宽`() {
        assertTrue(ApprovalRelax.blocked(ApprovalTier.STANDARD, ApprovalTier.AUTO, taskRunning = true))
        assertTrue(ApprovalRelax.blocked(ApprovalTier.STRICT, ApprovalTier.STANDARD, taskRunning = true))
        assertFalse("任务结束后可以放宽", ApprovalRelax.blocked(ApprovalTier.STANDARD, ApprovalTier.AUTO, taskRunning = false))
    }

    @Test
    fun `任务进行中仍允许收紧`() {
        // 用户想在任务跑着时把审批调严，随时欢迎——冻结只针对放宽。
        assertFalse(ApprovalRelax.blocked(ApprovalTier.AUTO, ApprovalTier.STRICT, taskRunning = true))
        assertFalse(ApprovalRelax.blocked(ApprovalTier.AUTO, ApprovalTier.AUTO, taskRunning = true))
    }

    @Test
    fun `按住时长是一点五秒`() {
        assertEquals(1500L, ApprovalRelax.HOLD_MS)
        assertFalse("差 1 毫秒不算按满", ApprovalRelax.completed(1499L))
        assertTrue("正好到点生效", ApprovalRelax.completed(1500L))
        assertFalse("没有按住就是没按", ApprovalRelax.completed(0L))
        assertFalse("负耗时不算", ApprovalRelax.completed(-10L))
    }

    @Test
    fun `进度按毫秒换算并截在 0 到 1`() {
        assertEquals(0f, ApprovalRelax.progress(0L), 0.0001f)
        assertEquals(0.5f, ApprovalRelax.progress(750L), 0.0001f)
        assertEquals(1f, ApprovalRelax.progress(1500L), 0.0001f)
        assertEquals("超过时长也不会画出圈外", 1f, ApprovalRelax.progress(5000L), 0.0001f)
        assertEquals("负耗时按 0（时钟回拨不画反向进度）", 0f, ApprovalRelax.progress(-50L), 0.0001f)
    }

    @Test
    fun `提示文案与判定同源`() {
        assertEquals("收紧不提示", "", ApprovalRelax.hintOf(ApprovalTier.AUTO, ApprovalTier.STANDARD, false))
        assertEquals("同档不提示", "", ApprovalRelax.hintOf(ApprovalTier.AUTO, ApprovalTier.AUTO, false))
        val relaxing = ApprovalRelax.hintOf(ApprovalTier.STANDARD, ApprovalTier.AUTO, false)
        assertTrue("要写明按住多久：$relaxing", relaxing.contains("按住 1.5 秒"))
        assertTrue("要写明松手取消：$relaxing", relaxing.contains("松手取消"))
        val frozen = ApprovalRelax.hintOf(ApprovalTier.STANDARD, ApprovalTier.AUTO, true)
        assertTrue("冻住时要说清为什么：$frozen", frozen.contains("任务进行中") && frozen.contains("冻结"))
        assertEquals("收紧不写冻结", "", ApprovalRelax.hintOf(ApprovalTier.AUTO, ApprovalTier.STANDARD, true))
    }
}
