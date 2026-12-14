package com.beichen.polaris.core.settings

import com.beichen.polaris.core.agent.ApprovalTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.8 ①：偏好跨设备的判决。
 *
 * 这一组钉的都是「不报错、只是悄悄变了」的坏法：老包把开关全关掉、更宽的档位被静默采纳、
 * 同值被当成改动、坏值被当成更宽。全部是纯函数，不需要 Android。
 */
class PreferencePortabilityTest {

    private fun local(
        planMode: Boolean = false,
        notify: Boolean = false,
        autoResume: Boolean = true,
        tier: String = ApprovalTier.STANDARD,
    ) = PreferencePortability.Local(planMode, notify, autoResume, tier)

    @Test
    fun `老备份件没有偏好成员时一项都不动`() {
        val r = PreferencePortability.resume(null, local(planMode = true))
        assertNull(r.planMode)
        assertNull(r.completionNotify)
        assertNull(r.autoResume)
        assertNull(r.approvalTier)
        assertEquals(0, r.applied)
        assertFalse(r.anyChange)
        assertNull(r.note())
    }

    @Test
    fun `成员在但一项没记，也是什么都不动`() {
        // 合法状态：这台机器从没设过任何一个开关。不能因此把对方的默认值写进去。
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(),
            local(planMode = true, notify = true)
        )
        assertEquals(0, r.applied)
        assertFalse(r.anyChange)
        assertNull(r.note())
    }

    @Test
    fun `包里的 false 是明确地关着，不是没记`() {
        // 把 null 与 false 混为一谈的典型后果：老包恢复后，新机上刚打开的开关全被关掉。
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(planMode = false),
            local(planMode = true)
        )
        assertEquals(false, r.planMode)
        assertEquals(1, r.applied)
    }

    @Test
    fun `包里只记一项时，其余三项保持本机`() {
        // 逐项恢复的关键：包里的 planMode 不能顺带把 notify / autoResume 也写一遍。
        val carried = PreferencePortability.Carried(planMode = true)
        val r = PreferencePortability.resume(carried, local(notify = true, autoResume = true))
        assertEquals("计划模式", true, r.planMode)
        assertNull("提醒不许被关", r.completionNotify)
        assertNull("续跑不许被关", r.autoResume)
        assertEquals("只算一项", 1, r.applied)
    }

    @Test
    fun `同值算采纳但不写`() {
        // 写一遍同值没有副作用，却会让「这次到底改了什么」变得看不出来，也多一次无谓落盘。
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(planMode = true, autoResume = true),
            local(planMode = true, autoResume = true)
        )
        assertNull(r.planMode)
        assertNull(r.autoResume)
        assertEquals(2, r.applied)
        assertFalse(r.anyChange)
        assertEquals("偏好 2 项已按备份设置", r.note())
    }

    @Test
    fun `档位更严要采纳`() {
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(approvalTier = ApprovalTier.STRICT),
            local(tier = ApprovalTier.STANDARD)
        )
        assertEquals(ApprovalTier.STRICT, r.approvalTier)
        assertNull(r.tierHeld)
        assertTrue(r.anyChange)
    }

    @Test
    fun `档位更宽要按住，并说清是哪一档`() {
        // 放宽不报错、不弹窗，只是以后少问一句——所以必须拦在代码里。
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(approvalTier = ApprovalTier.AUTO),
            local(tier = ApprovalTier.STANDARD)
        )
        assertNull(r.approvalTier)
        assertEquals(ApprovalTier.STANDARD, r.tierHeld)
        assertEquals(ApprovalTier.AUTO, r.tierWanted)
        assertEquals(0, r.applied)
        val note = r.note().orEmpty()
        assertTrue(note, "保持本机的「智能审核」" in note)
        assertTrue(note, "更宽松的「完全放权」" in note)
        assertTrue(note, "未采纳" in note)
    }

    @Test
    fun `同档不同写法不算改变`() {
        // 备份件可能是手改的小写。按字符串比会判成「不一样」，于是白写一次；
        // 更糟的是接上 rank 比较后可能被当成「更宽」而拦住，用户看到一条莫名其妙的说明。
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(approvalTier = "standard"),
            local(tier = ApprovalTier.STANDARD)
        )
        assertNull(r.approvalTier)
        assertNull(r.tierHeld)
        assertEquals(1, r.applied)
    }

    @Test
    fun `认不出的档位退到智能审核，坏值不会放大权限`() {
        // 手改过、或来自更老的版本：normalize 退 STANDARD。
        // 本机是 AUTO 时它算「更严」→ 采纳；本机是 STRICT 时它算「更宽」→ 按住。
        val stricter = PreferencePortability.resume(
            PreferencePortability.Carried(approvalTier = "banana"),
            local(tier = ApprovalTier.AUTO)
        )
        assertEquals(ApprovalTier.STANDARD, stricter.approvalTier)

        val wider = PreferencePortability.resume(
            PreferencePortability.Carried(approvalTier = "banana"),
            local(tier = ApprovalTier.STRICT)
        )
        assertNull(wider.approvalTier)
        assertEquals(ApprovalTier.STRICT, wider.tierHeld)
    }

    @Test
    fun `本机从没设过档位时按智能审核算`() {
        // ConfigStore.approvalTier() 读不到时是空串。若把它当成一档，空串与任何值比都不等，
        // 「更严」的判定会失真。normalize 兜底到 STANDARD，空串于是等价于「默认档」。
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(approvalTier = ApprovalTier.STRICT),
            local(tier = "")
        )
        assertEquals(ApprovalTier.STRICT, r.approvalTier)
    }

    @Test
    fun `三项加档位一起改时计数正确`() {
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(
                planMode = true,
                completionNotify = true,
                autoResume = false,
                approvalTier = ApprovalTier.STRICT
            ),
            local(planMode = false, notify = false, autoResume = true, tier = ApprovalTier.STANDARD)
        )
        assertEquals(true, r.planMode)
        assertEquals(true, r.completionNotify)
        assertEquals(false, r.autoResume)
        assertEquals(ApprovalTier.STRICT, r.approvalTier)
        assertEquals(4, r.applied)
        assertEquals("偏好 4 项已按备份设置", r.note())
    }

    @Test
    fun `被按住档位时说明与前缀同时出现`() {
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(planMode = true, approvalTier = ApprovalTier.AUTO),
            local(planMode = false, tier = ApprovalTier.STRICT)
        )
        val note = r.note().orEmpty()
        assertTrue(note, note.startsWith("偏好 1 项已按备份设置；"))
        assertTrue(note, "逐步确认" in note)
        assertTrue(note, "完全放权" in note)
    }

    @Test
    fun `size 只数真正记了的项`() {
        assertEquals(0, PreferencePortability.Carried().size)
        assertEquals(
            2,
            PreferencePortability.Carried(planMode = false, approvalTier = ApprovalTier.AUTO).size
        )
    }

    @Test
    fun `提醒开关带过去也不等于会开始弹通知`() {
        // 新机上系统通知权限还得单独授权；这条测试钉的是「带了也不代表已生效」的语义边界——
        // 文案里不能写成「通知已开启」，只能说「按备份设置」。
        val r = PreferencePortability.resume(
            PreferencePortability.Carried(completionNotify = true),
            local(notify = false)
        )
        assertEquals(true, r.completionNotify)
        val note = r.note().orEmpty()
        assertTrue(note, "已按备份设置" in note)
        assertFalse(note, "通知已开启" in note)
    }
}
