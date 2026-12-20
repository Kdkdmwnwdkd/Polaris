package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.4 (2) 按住一秒才停止（HoldStop）的纯口径。
 *
 * 每条都对着一种「不报错、只是把防误触做歪」的坏法：
 *  - 阈值不是整整一秒、或差 1 毫秒就放行 → 轻轻一碰任务就没了；
 *  - 进度不封顶 / 负耗时画反圈 → 圈画完了还转、或刚按下看着已经满了；
 *  - 画圈的弧度与判定各算各的 → 圈还没满就停了，或圈满了还不停；
 *  - 提示不写「按住 1 秒」「松手取消」→ 用户以为点一下没反应是坏了。
 */
class HoldStopTest {

    @Test
    fun `按住满一秒才触发：999 毫秒不算、1000 毫秒才算`() {
        assertEquals("阈值必须是整整 1 秒", 1000L, HoldStop.HOLD_MS)
        assertFalse(HoldStop.completed(0L))
        assertFalse(HoldStop.completed(999L))
        assertTrue(HoldStop.completed(1000L))
        assertTrue(HoldStop.completed(1500L))
        // 负耗时（时钟回拨/坏输入）绝不算按满。
        assertFalse(HoldStop.completed(-1L))
    }

    @Test
    fun `进度只在 0 到 1 之间：负值按 0、到点 1、超时封顶 1`() {
        assertEquals(0f, HoldStop.progress(-200L), 0f)
        assertEquals(0f, HoldStop.progress(0L), 0f)
        assertEquals(0.25f, HoldStop.progress(250L), 0.0001f)
        assertEquals(0.999f, HoldStop.progress(999L), 0.0001f)
        assertEquals(1f, HoldStop.progress(1000L), 0f)
        assertEquals(1f, HoldStop.progress(5000L), 0f)
    }

    @Test
    fun `画圈与判定同源：半秒半圈、到点正好一整圈`() {
        assertEquals(0f, HoldStop.sweepDegrees(0L), 0f)
        assertEquals(180f, HoldStop.sweepDegrees(500L), 0.001f)
        assertEquals(360f, HoldStop.sweepDegrees(1000L), 0f)
        assertEquals(360f, HoldStop.sweepDegrees(1500L), 0f)
        assertEquals(0f, HoldStop.sweepDegrees(-100L), 0f)
    }

    @Test
    fun `短按提示写清按住一秒与松手取消`() {
        val text = HoldStop.hint()
        assertTrue("要说清按住多久：$text", "按住 1 秒" in text)
        assertTrue("要说清松手就取消：$text", "松手取消" in text)
        assertFalse("短按没有停止，不能说已停止：$text", "已停止" in text)
    }
}
