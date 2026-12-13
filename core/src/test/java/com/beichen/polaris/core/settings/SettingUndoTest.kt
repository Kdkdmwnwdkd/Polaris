package com.beichen.polaris.core.settings

import com.beichen.polaris.core.agent.ApprovalTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置撤销的判定与文案（§11.21.3 未做项 ②）。
 *
 * 这一层守的是三件「不报错、只是把事做反」的事：
 *
 *  - 撤销**放宽**了审批档位（本该拒绝，却给了一个按钮）；
 *  - 撤销把用户 15 秒内手动作的第二次修改**悄悄抹掉**（那是 [SettingUndoBook] 的判据，
 *    这里守「现值比对」用的 [SettingUndo.same] 本身）；
 *  - 文案含糊到用户不知道撤的是哪一项（设置页一屏有六个开关）。
 */
class SettingUndoTest {

    @Test
    fun `值没变就是没改动：不弹气泡也不给理由`() {
        assertEquals(
            SettingRevert.Unchanged,
            SettingUndo.plan(SettingId.AUTO_RESUME, SettingValue.Flag(true), SettingValue.Flag(true))
        )
        // 档位先归一：认不出的值按 STANDARD 生效，与 STANDARD 是同一个值，
        // 不能因此冒出一个「撤销」按钮。
        assertEquals(
            SettingRevert.Unchanged,
            SettingUndo.plan(
                SettingId.APPROVAL_TIER,
                SettingValue.Tier("AUTO_PLEASE"),
                SettingValue.Tier(ApprovalTier.STANDARD)
            )
        )
    }

    @Test
    fun `开关改动可以撤，文案说清是哪一项、恢复成什么`() {
        val r = SettingUndo.plan(
            SettingId.AUTO_RESUME,
            SettingValue.Flag(true),
            SettingValue.Flag(false)
        ) as SettingRevert.Allow
        assertEquals("打开「自动续跑」", r.label)
        assertEquals("撤的是改动前的值", SettingValue.Flag(true), r.value)

        val off = SettingUndo.plan(
            SettingId.PLAN_MODE,
            SettingValue.Flag(false),
            SettingValue.Flag(true)
        ) as SettingRevert.Allow
        assertEquals("关闭「计划模式」", off.label)
    }

    @Test
    fun `把档位放宽之后可以撤：撤销是往严的方向走`() {
        val r = SettingUndo.plan(
            SettingId.APPROVAL_TIER,
            SettingValue.Tier(ApprovalTier.STRICT),
            SettingValue.Tier(ApprovalTier.AUTO)
        ) as SettingRevert.Allow
        assertEquals("把「审批档位」调回「逐步确认」", r.label)
    }

    @Test
    fun `收紧档位之后不给撤销：那等于借一次撤销放宽权限`() {
        val r = SettingUndo.plan(
            SettingId.APPROVAL_TIER,
            SettingValue.Tier(ApprovalTier.AUTO),
            SettingValue.Tier(ApprovalTier.STRICT)
        )
        assertTrue("必须是拒绝，实际：$r", r is SettingRevert.Refuse)
        val reason = (r as SettingRevert.Refuse).reason
        assertTrue("要说清撤销会调回哪个档，实际：$reason", "「完全放权」" in reason)
        assertTrue("要告诉用户去哪改，实际：$reason", "手动" in reason)
        assertTrue("不能只丢一句「不能撤销」", reason.length > 20)
    }

    @Test
    fun `从完全放权收回到智能审核，同样不给撤销`() {
        // AUTO → STANDARD 也是收紧；撤销会回到 AUTO。判据不能只认「到 STRICT」那一种。
        val r = SettingUndo.plan(
            SettingId.APPROVAL_TIER,
            SettingValue.Tier(ApprovalTier.AUTO),
            SettingValue.Tier(ApprovalTier.STANDARD)
        )
        assertTrue("收紧一档也是收紧", r is SettingRevert.Refuse)
    }

    @Test
    fun `坏档位值不会因为撤销被当成更宽松的那一档`() {
        // 脏值按 STANDARD 生效（`ApprovalTier.normalize` 的本意：坏配置退到保守侧）。
        // 撤销判定必须走同一个归一，否则 `rankOf("auto")` 会被当成 AUTO，
        // 明明只是 STANDARD 却按「放宽」去拦。
        val r = SettingUndo.plan(
            SettingId.APPROVAL_TIER,
            SettingValue.Tier("auto"),
            SettingValue.Tier(ApprovalTier.STRICT)
        )
        assertTrue("STANDARD → STRICT 是收紧，撤销会放宽，必须拒绝：$r", r is SettingRevert.Refuse)
    }

    @Test
    fun `任务模型的撤销文案带档案名，不露出 id`() {
        val r = SettingUndo.plan(
            SettingId.TASK_PROFILE,
            SettingValue.Profile("p-old"),
            SettingValue.Profile("p-new"),
            beforeText = "OpenAI"
        ) as SettingRevert.Allow
        assertEquals("把「任务模型」调回「OpenAI」", r.label)
        assertFalse("id 对用户没有意义", "p-old" in r.label)
    }

    @Test
    fun `拿不到档案名时退到「之前那套」，同样不露 id`() {
        val r = SettingUndo.plan(
            SettingId.TASK_PROFILE,
            SettingValue.Profile("p-old"),
            SettingValue.Profile("p-new")
        ) as SettingRevert.Allow
        assertEquals("把「任务模型」调回之前那套", r.label)
    }

    @Test
    fun `撤回到「跟随主配置」要说清，而不是留一个空档`() {
        val r = SettingUndo.plan(
            SettingId.TASK_PROFILE,
            SettingValue.Profile(""),
            SettingValue.Profile("p-2"),
            beforeText = "跟随主配置"
        ) as SettingRevert.Allow
        assertEquals("把「任务模型」调回「跟随主配置」", r.label)
    }

    @Test
    fun `失败文案说清现在是什么值，不是「撤销失败」四个字`() {
        val s = SettingUndo.failure(SettingId.AUTO_RESUME, "开")
        assertTrue("要点名是哪一项，实际：$s", "「自动续跑」" in s)
        assertTrue("要说清现在的值，实际：$s", "开" in s)
        assertFalse("不能只说失败", s == "撤销失败")
    }

    @Test
    fun `现值描述空着也要给一句人话`() {
        val s = SettingUndo.failure(SettingId.PLAN_MODE, "  ")
        assertTrue("空描述会拼出「现在仍是」这种半句话，实际：$s", "改过之后的值" in s)
    }

    @Test
    fun `被改过的提示要点明「不覆盖」，别让用户以为设置自己变回去了`() {
        val s = SettingUndo.stale(SettingId.AUTO_RESUME)
        assertTrue("实际：$s", "又被改过" in s)
        assertTrue("要说明这次没动它，实际：$s", "不覆盖" in s)
    }

    @Test
    fun `读不到现值时提示去设置里确认`() {
        val s = SettingUndo.unreadable(SettingId.AUTO_RESUME)
        assertTrue("实际：$s", "读不到" in s)
        assertTrue("要给下一步，实际：$s", "设置" in s)
    }

    @Test
    fun `密钥类永远不在可撤销的登记表里`() {
        // 这是一条防回归判据：撤销把旧 Key 写回去，而旧 Key 可能已在服务商侧作废，
        // 用户看到「已恢复」，下一次请求 401。新增设置项时别顺手把密钥加进来。
        SettingId.entries.forEach {
            val t = it.name.uppercase()
            assertFalse("${it.name} 看起来是密钥，不该参与撤销", "KEY" in t || "TOKEN" in t || "PAT" in t || "SECRET" in t)
        }
    }

    @Test
    fun `每一项都有标题与类型，气泡文案不会是空的`() {
        SettingId.entries.forEach {
            assertTrue("${it.name} 缺标题", it.title.isNotBlank())
            val label = when (it.kind) {
                SettingKind.FLAG -> SettingUndo.label(it, SettingValue.Flag(true))
                SettingKind.TIER -> SettingUndo.label(it, SettingValue.Tier(ApprovalTier.STANDARD))
                SettingKind.PROFILE -> SettingUndo.label(it, SettingValue.Profile(""))
                // 外观三项类型不同，按项给真值——统一塞 Flag 会在运行期走错分支，
                // 而这条测试要的正是「每一项都说得出一句带名字的话」。
                SettingKind.LOOK -> when (it) {
                    SettingId.THEME_MODE -> SettingUndo.label(it, SettingValue.Theme("DARK"))
                    SettingId.ACCENT -> SettingUndo.label(it, SettingValue.Accent("#1A73E8"))
                    else -> SettingUndo.label(it, SettingValue.Flag(true))
                }
                SettingKind.BACKGROUND -> SettingUndo.label(it, SettingValue.Background("content://x"))
            }
            assertTrue("${it.name} 的气泡文案是空的", label.isNotBlank())
            assertTrue("${it.name} 的文案没点名是哪一项：$label", it.title in label)
        }
    }
}
