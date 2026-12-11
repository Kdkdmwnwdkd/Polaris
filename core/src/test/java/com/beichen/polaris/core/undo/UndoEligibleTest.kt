package com.beichen.polaris.core.undo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「能不能事后撤」的判定（总表 §11.21.3）。
 *
 * 最贵的一条在第一个用例：**付款即便留到了副本也不能事后撤**。
 * 付款失败重试会写日志、会留回滚副本，`hasBackup` 在这些路径上完全可能为真；
 * 只按「有副本」判，界面就会给「确认支付」开一个 15 秒的撤销气泡，而钱已经出去了。
 */
class UndoEligibleTest {

    @Test
    fun `付款就算有副本也不许开撤销窗口`() {
        assertFalse(UndoEligible.canOffer("确认支付", outbound = false, localReversible = true, hasBackup = true))
        assertFalse(UndoEligible.canOffer("确认付款", outbound = false, localReversible = true, hasBackup = true))
        assertFalse(UndoEligible.canOffer("立即购买", outbound = false, localReversible = true, hasBackup = true))
    }

    @Test
    fun `黑名单的理由要说清对方已经收到了`() {
        val why = UndoEligible.why("发送消息", outbound = false, localReversible = true, hasBackup = true)
        assertTrue("理由应点名动作词：$why", "发送" in why.orEmpty())
        assertTrue("理由应说清撤不回来：$why", "撤不回来" in why.orEmpty())
    }

    @Test
    fun `出界的动作不可事后撤`() {
        assertFalse(UndoEligible.canOffer("点击「下一步」", outbound = true, localReversible = true, hasBackup = true))
        assertTrue("理由要写出界", "出界" in UndoEligible.why("点击「下一步」", true, true, true).orEmpty())
    }

    @Test
    fun `本地还原不了就不可撤`() {
        assertFalse(UndoEligible.canOffer("改系统权限", outbound = false, localReversible = false, hasBackup = true))
    }

    @Test
    fun `没副本就不可撤`() {
        assertFalse(UndoEligible.canOffer("改文件", outbound = false, localReversible = true, hasBackup = false))
    }

    @Test
    fun `边界内、本地可逆、有副本才可撤`() {
        assertTrue(UndoEligible.canOffer("保存 a.txt", outbound = false, localReversible = true, hasBackup = true))
        assertNull(UndoEligible.why("保存 a.txt", false, true, true))
    }

    @Test
    fun `黑名单优先于其余各档`() {
        // 四个条件全给「最有利」的值，黑名单仍然一票否决——顺序就是判据。
        val why = UndoEligible.why("确认转账", outbound = false, localReversible = true, hasBackup = true)
        assertNotNull(why)
        assertEquals("转账", UndoEligible.blockingWord("确认转账"))
    }

    @Test
    fun `宁可不给气泡，也不给错气泡`() {
        // 「修改支付方式」其实是设置项，不是付款动作，这里仍按命中拦掉——**这是有意的误伤**。
        //
        // 不做排除词，是因为排除词一旦写宽（比如整句含「方式」就放行），
        // 「确认支付，方式选余额」这种复合句会被一起放行，而它的代价是钱出去。
        // 误拦的代价只是少一个撤销气泡，用户仍可以到备份页手动回滚。
        assertEquals("支付", UndoEligible.blockingWord("修改支付方式"))
        assertNull(UndoEligible.blockingWord("保存 a.txt"))
    }
}
