package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.4 (3) 运行进度进系统通知（ProgressNote）的纯口径。
 *
 * 每条都对着一种「不报错、只是让人看错通知」的坏法：
 *  - 没在跑还留通知 / 等用户被标成还在跑 → 用户以为任务还在进行；
 *  - 秒数当分钟 / 不满一分钟就说「已进行」→ 数字看着有、实际是错的；
 *  - 等用户时还转圈 → 像它还在动，用户不去点确认；
 *  - 刷新节拍算错（忙等或永远不更新）→ 耗电或文字停在「刚起步」；
 *  - 同一条反复重发 → 系统限流后通知直接不更新。
 */
class ProgressNoteTest {

    @Test
    fun `三态判定：没在跑一律 OFF、在跑等用户 WAITING、在跑且没人等 RUNNING`() {
        assertEquals("没在跑也没有等待：撤下", ProgressNote.State.OFF, ProgressNote.stateOf(running = false, waitingForUser = false))
        assertEquals("没在跑（即使等待标记残留）：仍然撤下", ProgressNote.State.OFF, ProgressNote.stateOf(running = false, waitingForUser = true))
        assertEquals("在跑、没人等：转圈", ProgressNote.State.RUNNING, ProgressNote.stateOf(running = true, waitingForUser = false))
        assertEquals("在跑、挂着等待卡：停转等用户", ProgressNote.State.WAITING, ProgressNote.stateOf(running = true, waitingForUser = true))
    }

    @Test
    fun `常量口径：文字按分钟换、刷新间隔有下限`() {
        assertEquals("时间粒度必须是一分钟", 60_000L, ProgressNote.MINUTE_MS)
        assertEquals("刷新间隔下限至少 500 毫秒", 500L, ProgressNote.MIN_DELAY_MS)
    }

    @Test
    fun `文字与分钟粒度：不满一分钟说刚起步、到分钟才加一、负耗时按零`() {
        assertEquals("0 秒说刚起步", "刚起步 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 0L))
        assertEquals("59.999 秒仍是刚起步（差 1 毫秒不满一分钟）", "刚起步 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 59_999L))
        assertEquals("整一分钟说已进行 1 分钟", "已进行 1 分钟 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 60_000L))
        assertEquals("125 秒按 2 分钟（向上凑整会虚报）", "已进行 2 分钟 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, 125_000L))
        assertEquals("负耗时按 0：不显示负分钟", "刚起步 · 点这里查看", ProgressNote.text(ProgressNote.State.RUNNING, -60_000L))
        assertEquals("分钟换算：负耗时按 0", 0L, ProgressNote.minutesOf(-60_000L))
        assertEquals("分钟换算：差 1 毫秒不满一分钟按 0", 0L, ProgressNote.minutesOf(59_999L))
        assertEquals("分钟换算：整一分钟是 1", 1L, ProgressNote.minutesOf(60_000L))
        assertEquals("分钟换算：119999 仍是 1", 1L, ProgressNote.minutesOf(119_999L))
        assertEquals("分钟换算：127 秒是 2 分钟", 2L, ProgressNote.minutesOf(127_000L))
        assertEquals("OFF 不发正文", "", ProgressNote.text(ProgressNote.State.OFF, 90_000L))
    }

    @Test
    fun `标题只写状态、等用户文案不随时间变`() {
        assertEquals("OFF 没有标题", "", ProgressNote.title(ProgressNote.State.OFF))
        assertEquals("运行中标题", "北辰正在操作", ProgressNote.title(ProgressNote.State.RUNNING))
        assertEquals("等用户标题", "北辰在等你", ProgressNote.title(ProgressNote.State.WAITING))
        assertEquals("等用户正文", "等你确认一下 · 点这里回到对话", ProgressNote.text(ProgressNote.State.WAITING, 0L))
        assertEquals("等用户正文不随耗时变", ProgressNote.text(ProgressNote.State.WAITING, 0L), ProgressNote.text(ProgressNote.State.WAITING, 600_000L))
    }

    @Test
    fun `转圈、常驻、刷新：只有 RUNNING 转且要刷新`() {
        assertFalse("OFF 不转", ProgressNote.spinning(ProgressNote.State.OFF))
        assertTrue("RUNNING 转圈", ProgressNote.spinning(ProgressNote.State.RUNNING))
        assertFalse("WAITING 停转（不假装还在动）", ProgressNote.spinning(ProgressNote.State.WAITING))
        assertFalse("OFF 不常驻", ProgressNote.ongoing(ProgressNote.State.OFF))
        assertTrue("RUNNING 常驻", ProgressNote.ongoing(ProgressNote.State.RUNNING))
        assertTrue("WAITING 常驻（还在等用户，不该被划掉）", ProgressNote.ongoing(ProgressNote.State.WAITING))
        assertFalse("OFF 不需要刷新", ProgressNote.needsTicker(ProgressNote.State.OFF))
        assertTrue("RUNNING 需要按分钟刷新", ProgressNote.needsTicker(ProgressNote.State.RUNNING))
        assertFalse("WAITING 句子不变，不设唤醒", ProgressNote.needsTicker(ProgressNote.State.WAITING))
    }

    @Test
    fun `刷新节拍：到整分钟边界、不忙等、负耗时按整分钟`() {
        assertEquals("0 秒时等一整分钟", 60_000L, ProgressNote.refreshDelayMs(0L))
        assertEquals("30 秒时还剩 30 秒", 30_000L, ProgressNote.refreshDelayMs(30_000L))
        assertEquals("59.5 秒时只差 500 毫秒", 500L, ProgressNote.refreshDelayMs(59_500L))
        assertEquals("差 1 毫秒到分钟边界：至少等 500 毫秒（不忙等）", 500L, ProgressNote.refreshDelayMs(59_999L))
        assertEquals("整一分钟时等下一分钟", 60_000L, ProgressNote.refreshDelayMs(60_000L))
        assertEquals("60.001 秒时等 59.999 秒", 59_999L, ProgressNote.refreshDelayMs(60_001L))
        assertEquals("负耗时按整分钟", 60_000L, ProgressNote.refreshDelayMs(-100L))
        var t = 0L
        while (t <= 180_000L) {
            val d = ProgressNote.refreshDelayMs(t)
            assertTrue("${t}ms 的等待 $d 越出 [500, 60000]", d in 500L..60_000L)
            t += 137L
        }
    }

    @Test
    fun `只在该发时重发：状态或文字变了才 true`() {
        assertTrue("首次（无前态）必须发", ProgressNote.changed(null, "", ProgressNote.State.RUNNING, "刚起步 · 点这里查看"))
        assertFalse("状态与文字都没变：不重发", ProgressNote.changed(ProgressNote.State.RUNNING, "刚起步 · 点这里查看", ProgressNote.State.RUNNING, "刚起步 · 点这里查看"))
        assertTrue("文字变了（跨分钟）要发", ProgressNote.changed(ProgressNote.State.RUNNING, "刚起步 · 点这里查看", ProgressNote.State.RUNNING, "已进行 1 分钟 · 点这里查看"))
        assertTrue("状态变了（等用户）要发", ProgressNote.changed(ProgressNote.State.RUNNING, "已进行 1 分钟 · 点这里查看", ProgressNote.State.WAITING, "等你确认一下 · 点这里回到对话"))
        assertTrue("状态变了（回来继续）要发", ProgressNote.changed(ProgressNote.State.WAITING, "等你确认一下 · 点这里回到对话", ProgressNote.State.RUNNING, "已进行 1 分钟 · 点这里查看"))
    }
}
