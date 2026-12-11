package com.beichen.polaris.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 流尾心跳的边界断言（2026-12-06，总表 §5.3）。
 *
 * 四个边界在真机上「一次只能撞见一个」，所以只能在这里全钉住。
 * 其中「19.9 秒就显示」代价最大：它会训练用户无视这一行——
 * 于是真正卡死时那行也没人看。
 */
class HeartbeatPolicyTest {

    private fun shown(elapsedMs: Long, running: Boolean = true) =
        HeartbeatPolicy.shouldShow(running, lastActivityAt = 1_000L, now = 1_000L + elapsedMs)

    @Test
    fun `十九点九秒还不显示`() {
        assertFalse(shown(19_999L))
    }

    @Test
    fun `整二十秒开始显示`() {
        assertTrue(shown(20_000L))
    }

    @Test
    fun `阈值就是二十秒，不许悄悄调小`() {
        // 这条不是重复上一条：它守的是常量本身。调小到 5 秒后，
        // 19_999 那条会通过（因为 19_999 > 5_000），只有这条会红。
        assertEquals(20_000L, HeartbeatPolicy.THRESHOLD_MS)
    }

    @Test
    fun `刚有内容时不显示`() {
        assertFalse(shown(0L))
    }

    @Test
    fun `跑完了立刻收起，不留残影`() {
        assertFalse(shown(600_000L, running = false))
    }

    @Test
    fun `时钟回拨时不显示也不报负数`() {
        val d = HeartbeatPolicy.shouldShow(true, lastActivityAt = 5_000L, now = 4_000L)
        assertFalse(d)
    }

    // ---------- 文案 ----------

    @Test
    fun `二十秒的文案逐字`() {
        assertEquals("已 20 秒无新内容 · 可中断重试", HeartbeatPolicy.text(20_000L))
    }

    @Test
    fun `六十五秒要显示六十五，不是写死二十`() {
        val t = HeartbeatPolicy.text(65_000L)
        assertTrue("实际：$t", t.contains("65"))
        assertFalse("不许退回写死的 20 秒", t.contains("已 20 秒"))
    }

    @Test
    fun `文案必须给出动作`() {
        assertTrue(HeartbeatPolicy.text(20_000L).contains("可中断"))
    }

    @Test
    fun `毫秒不进文案`() {
        assertFalse(HeartbeatPolicy.text(23_450L).contains("毫秒"))
        assertFalse(HeartbeatPolicy.text(23_450L).contains("23450"))
    }

    @Test
    fun `负数时长不出现负号`() {
        val t = HeartbeatPolicy.text(-5_000L)
        assertFalse("实际：$t", t.contains("-"))
    }

    @Test
    fun `秒数向下取整，不会提前进位`() {
        // 20_999ms 是「第 20 秒」而不是「21 秒」——倒计时类文案进位早了会显得跳。
        assertEquals("已 20 秒无新内容 · 可中断重试", HeartbeatPolicy.text(20_999L))
    }
}
