package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.4 (1) 屏幕四周光带（RunningHalo）的纯口径。
 *
 * 每条都对着一种「不报错、只是把余光提示做歪」的坏法：
 *  - 没在跑还亮 / 等用户还被当成在动 → 用户以为手机还被占着或被催着；
 *  - 等待时也呼吸 → 看着像它还在操作；等待时全灭 → 看着像任务已经结束；
 *  - 呼吸不是三角波（单向涨 / 反向 / 越界）→ 光带忽闪或过亮；
 *  - 周期不循环或负耗时越界 → 亮了一会儿突然暗死。
 */
class RunningHaloTest {

    @Test
    fun `三态判定：没在跑一律 OFF、在跑等用户 WAITING、在跑且没人等 RUNNING`() {
        assertEquals("没在跑也没有等待：不亮", RunningHalo.Mode.OFF, RunningHalo.modeOf(running = false, waitingForUser = false))
        assertEquals("没在跑（即使等待标记残留）：仍然不亮", RunningHalo.Mode.OFF, RunningHalo.modeOf(running = false, waitingForUser = true))
        assertEquals("在跑、没人等：呼吸", RunningHalo.Mode.RUNNING, RunningHalo.modeOf(running = true, waitingForUser = false))
        assertEquals("在跑、挂着等待卡：常亮", RunningHalo.Mode.WAITING, RunningHalo.modeOf(running = true, waitingForUser = true))
    }

    @Test
    fun `常量口径：周期 1_6 秒、谷峰不透明度与边带厚度`() {
        assertEquals("呼吸周期必须是 1600 毫秒", 1_600L, RunningHalo.PERIOD_MS)
        assertEquals("谷值不透明度", 0.28f, RunningHalo.MIN_ALPHA, 0f)
        assertEquals("峰值不透明度", 0.78f, RunningHalo.MAX_ALPHA, 0f)
        assertEquals("贴边实带 3dp", 3f, RunningHalo.EDGE_DP, 0f)
        assertEquals("外晕 12dp", 12f, RunningHalo.GLOW_DP, 0f)
        assertEquals("外晕接边处是实带的 35%", 0.35f, RunningHalo.GLOW_ALPHA_RATIO, 0f)
    }

    @Test
    fun `OFF 恒为 0，WAITING 恒为谷值且不随耗时呼吸`() {
        for (t in listOf(0L, 1L, 400L, 800L, 1_600L, 99_999L)) {
            assertEquals("OFF 在 ${t}ms 必须完全不透明为 0", 0f, RunningHalo.alphaAt(RunningHalo.Mode.OFF, t), 0f)
            assertEquals("WAITING 在 ${t}ms 必须恒为谷值（不呼吸）", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.WAITING, t), 0f)
        }
    }

    @Test
    fun `RUNNING 三角波：0 谷、四分之一中点、半周期峰、四分之三中点、整周期回谷`() {
        assertEquals("0ms 在谷值", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 0L), 1e-4f)
        assertEquals("400ms 升到中点", 0.53f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 400L), 1e-4f)
        assertEquals("800ms 到峰值", 0.78f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 800L), 1e-4f)
        assertEquals("1200ms 回落到中点", 0.53f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_200L), 1e-4f)
        assertEquals("1600ms 回到谷值（下一周期起点）", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_600L), 1e-4f)
    }

    @Test
    fun `RUNNING 周期重复且对称：同一相位两个周期后一样亮`() {
        for (t in listOf(0L, 123L, 400L, 799L, 1_234L)) {
            assertEquals(
                "${t}ms 与 ${t + 1_600}ms 必须在同一相位",
                RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, t),
                RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, t + RunningHalo.PERIOD_MS),
                1e-6f
            )
        }
        // 「两周期后一样」还不够：若波形塌成一条常量谷值，相等也成立。必须钉住「非谷相位真的在呼吸」。
        assertTrue(
            "1234ms 不能塌成谷值（否则相位没在循环，只是常量）",
            RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_234L) > RunningHalo.MIN_ALPHA
        )
        assertEquals(
            "上升沿与下降沿在同一高度对称",
            RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 300L),
            RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 1_300L),
            1e-4f
        )
    }

    @Test
    fun `RUNNING 负耗时按 0：时钟回拨不出越界值`() {
        assertEquals("负耗时按谷值", 0.28f, RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, -500L), 1e-4f)
        assertEquals("0 与负值同口径", RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, 0L), RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, -1L), 0f)
    }

    @Test
    fun `RUNNING 全周期有界且两端真的走到`() {
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        var t = 0L
        while (t <= 3_200L) {
            val a = RunningHalo.alphaAt(RunningHalo.Mode.RUNNING, t)
            assertTrue("${t}ms 的 alpha=$a 低于谷值", a >= RunningHalo.MIN_ALPHA)
            assertTrue("${t}ms 的 alpha=$a 高于峰值", a <= RunningHalo.MAX_ALPHA)
            if (a < lo) lo = a
            if (a > hi) hi = a
            t += 25L
        }
        assertEquals("谷值必须真的到过", 0.28f, lo, 1e-4f)
        assertEquals("峰值必须真的到过", 0.78f, hi, 1e-4f)
    }
}
