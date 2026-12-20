package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.4 (4) 连续 3 分钟没有新操作自动结束（IdleEnd）的纯口径。
 *
 * 每条都对着一种「不报错、只是把空闲判定做歪」的坏法：
 *  - 阈值不是整整 3 分钟 / 差 1 毫秒就到点 → 刚停一下就被掐、或等满了还不收；
 *  - 没有锚点当成闲了很久 → 第一轮还没开始就被收掉；
 *  - 时钟回拨算出负数或按绝对值判到点 → 时间往前调一次任务就没了；
 *  - 文案不说原因与后路 → 用户以为是模型坏了，或不知道怎么接着做。
 */
class IdleEndTest {

    private val t0 = 1_000_000L

    @Test
    fun `阈值整整 3 分钟`() {
        assertEquals("连续 3 分钟必须是 180000 毫秒", 180_000L, IdleEnd.LIMIT_MS)
    }

    @Test
    fun `差 1 毫秒不算到点、满 3 分钟才结束`() {
        assertFalse("差 1 毫秒不能结束", IdleEnd.shouldEnd(t0, t0 + 179_999L))
        assertTrue("满 3 分钟必须结束", IdleEnd.shouldEnd(t0, t0 + 180_000L))
        assertTrue("超过 3 分钟当然结束", IdleEnd.shouldEnd(t0, t0 + 180_001L))
    }

    @Test
    fun `没有锚点不算空闲`() {
        assertEquals(0L, IdleEnd.idleMs(0L, t0 + 999_999_999L))
        assertFalse("还没开始活动不能说闲了 3 分钟", IdleEnd.shouldEnd(0L, t0 + 999_999_999L))
        assertFalse("负锚点同样不算", IdleEnd.shouldEnd(-1L, t0 + 999_999_999L))
    }

    @Test
    fun `时钟回拨不算空闲且空闲时长不出现负数`() {
        assertEquals("回拨后空闲按 0", 0L, IdleEnd.idleMs(t0, t0 - 50_000L))
        assertFalse("回拨不能当已经等了 3 分钟", IdleEnd.shouldEnd(t0, t0 - 50_000L))
        assertEquals("同一时刻空闲为 0", 0L, IdleEnd.idleMs(t0, t0))
        assertFalse("同一时刻不到点", IdleEnd.shouldEnd(t0, t0))
    }

    @Test
    fun `空闲时长就是差值且到点返回阈值`() {
        assertEquals(12_345L, IdleEnd.idleMs(t0, t0 + 12_345L))
        assertEquals(180_000L, IdleEnd.idleMs(t0, t0 + 180_000L))
    }

    @Test
    fun `自动结束文案说清原因不是模型出错与如何继续`() {
        val text = IdleEnd.notice()
        assertTrue("说清 3 分钟：$text", "3 分钟" in text)
        assertTrue("说清没有任何新操作：$text", "没有任何新操作" in text)
        assertTrue("说清自动结束：$text", "自动结束" in text)
        assertTrue("说清不是模型出错：$text", "不是模型出错" in text)
        assertTrue("告诉用户怎么接着做：$text", "继续" in text)
    }
}
