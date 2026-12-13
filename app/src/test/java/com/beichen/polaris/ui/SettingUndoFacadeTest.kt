package com.beichen.polaris.ui

import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.settings.SettingId
import com.beichen.polaris.core.settings.SettingUndoBook
import com.beichen.polaris.core.settings.SettingValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置撤销的接线层（§11.21.3 未做项 ②）。
 *
 * 判定与文案在 `core/settings/SettingUndo`，状态机在 `SettingUndoBook`（各有自己的测试）；
 * 这里守的是**接得对不对**：改完开没开窗、不可撤销时旧窗有没有顶掉、
 * 撤销写回的是不是那一项、失败有没有被吞掉。
 */
class SettingUndoFacadeTest {

    private var now = 1_000_000L

    /** 内存里的「设置存储」。 */
    private val store = mutableMapOf<SettingId, SettingValue>(
        SettingId.AUTO_RESUME to SettingValue.Flag(false),
        SettingId.PLAN_MODE to SettingValue.Flag(false),
        SettingId.APPROVAL_TIER to SettingValue.Tier(ApprovalTier.AUTO),
        SettingId.TASK_PROFILE to SettingValue.Profile("p1")
    )

    private fun facade(writeOk: Boolean = true) = SettingUndoFacade(
        read = { store.getValue(it) },
        write = { id, v ->
            if (writeOk) {
                store[id] = v
                true
            } else {
                false
            }
        },
        now = { now }
    )

    /** 模拟一次设置改动：先写存储，再通知 facade（与 SettingsFacade 的顺序一致）。 */
    private fun SettingUndoFacade.change(id: SettingId, next: SettingValue, beforeText: String = "") {
        val before = store.getValue(id)
        store[id] = next
        record(id, before, next, beforeText)
    }

    @Test
    fun `改完开关就开窗，文案点名是哪一项`() {
        val f = facade()
        f.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        val o = f.offer.value
        assertNotNull("有改动就该给气泡", o)
        // 文案说的是「按下去会变成什么」：原来关着，撤销就是关回去。
        assertEquals("关闭「自动续跑」", o!!.label)
        assertEquals(SettingId.AUTO_RESUME, o.id)
        assertEquals("15 秒", 15_000L, o.remainingMs(now))
    }

    @Test
    fun `点已选中的那一项不开新窗，旧窗继续留着`() {
        val f = facade()
        f.change(SettingId.PLAN_MODE, SettingValue.Flag(true))
        val first = f.offer.value
        // 用户又点了一下「开」（已经是开）：没有改动，窗口不该被顶掉。
        f.change(SettingId.PLAN_MODE, SettingValue.Flag(true))
        assertEquals("那是用户还没用完的机会", first, f.offer.value)
    }

    @Test
    fun `收紧审批档位不开窗，并给出理由`() {
        val f = facade()
        f.change(SettingId.APPROVAL_TIER, SettingValue.Tier(ApprovalTier.STANDARD))
        assertNull("撤销会放宽权限，不能给按钮", f.offer.value)
        val n = f.notice.value
        assertNotNull("必须解释为什么不能撤", n)
        assertTrue("实际：$n", "手动" in n!!)
    }

    @Test
    fun `遇到不可撤销的改动，旧窗必须顶掉`() {
        val f = facade()
        f.change(SettingId.PLAN_MODE, SettingValue.Flag(true))
        assertNotNull(f.offer.value)
        f.change(SettingId.APPROVAL_TIER, SettingValue.Tier(ApprovalTier.STRICT))
        assertNull("同一页另一项的旧气泡不能留着——按下去会撤错对象", f.offer.value)
    }

    @Test
    fun `撤销把那一项写回改动前的值，并提示已恢复`() {
        val f = facade()
        f.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        f.take()
        assertEquals(SettingValue.Flag(false), store[SettingId.AUTO_RESUME])
        assertTrue("实际：${f.notice.value}", f.notice.value!!.startsWith("已恢复"))
        assertNull("撤完气泡消失", f.offer.value)
    }

    @Test
    fun `撤销只动那一项，不碰别的设置`() {
        val f = facade()
        f.change(SettingId.PLAN_MODE, SettingValue.Flag(true))
        f.take()
        assertEquals(SettingValue.Flag(false), store[SettingId.PLAN_MODE])
        assertEquals("别的项不该被顺手改掉", SettingValue.Flag(false), store[SettingId.AUTO_RESUME])
        assertEquals(SettingValue.Tier(ApprovalTier.AUTO), store[SettingId.APPROVAL_TIER])
    }

    @Test
    fun `写回失败不许说已恢复`() {
        val f = facade(writeOk = false)
        f.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        val r = f.take()
        assertTrue("实际：$r", r is SettingUndoBook.Take.Failed)
        val n = f.notice.value!!
        assertFalse("不能说已恢复", n.startsWith("已恢复"))
        assertTrue("要说清现在是什么值（写回没成，仍是改后的「开」），实际：$n", "开" in n)
    }

    @Test
    fun `超时之后按撤销提示按新设置生效`() {
        val f = facade()
        f.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        now += 15_000
        val r = f.take()
        assertEquals(SettingUndoBook.Take.TooLate, r)
        assertTrue("实际：${f.notice.value}", "15 秒" in f.notice.value!!)
    }

    @Test
    fun `撤销前又被改过就不写`() {
        val f = facade()
        f.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        // 15 秒内用户又手动改回关（模拟另一条路径写入，窗口没收到记录）。
        store[SettingId.AUTO_RESUME] = SettingValue.Flag(false)
        val r = f.take()
        assertTrue("实际：$r", r is SettingUndoBook.Take.Failed)
        assertEquals("不能把用户刚做的事顶掉", SettingValue.Flag(false), store[SettingId.AUTO_RESUME])
    }

    @Test
    fun `点不用就关窗，之后不可再撤`() {
        val f = facade()
        f.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        f.dismiss()
        assertNull(f.offer.value)
        assertEquals(SettingUndoBook.Take.TooLate, f.take())
    }

    @Test
    fun `任务模型撤销时把名字带进文案`() {
        val f = facade()
        store[SettingId.TASK_PROFILE] = SettingValue.Profile("p2")
        f.record(
            SettingId.TASK_PROFILE,
            SettingValue.Profile("p1"),
            SettingValue.Profile("p2"),
            beforeText = "OpenAI"
        )
        assertEquals("把「任务模型」调回「OpenAI」", f.offer.value!!.label)
    }

    @Test
    fun `提示弹过一次就清掉，重组时不重复弹`() {
        val f = facade()
        f.change(SettingId.AUTO_RESUME, SettingValue.Flag(true))
        f.take()
        assertNotNull(f.notice.value)
        f.clearNotice()
        assertNull(f.notice.value)
    }

    @Test
    fun `外观改动也能撤：写回的是上一套配色`() {
        store[SettingId.THEME_MODE] = SettingValue.Theme("SYSTEM")
        store[SettingId.ACCENT] = SettingValue.Accent("#1A73E8")
        val f = facade()

        f.change(SettingId.THEME_MODE, SettingValue.Theme("DARK"))
        assertEquals("把「明暗模式」调回「跟随系统」", f.offer.value!!.label)
        assertTrue("点撤销要成功：${f.take()}", store[SettingId.THEME_MODE] == SettingValue.Theme("SYSTEM"))

        f.change(SettingId.ACCENT, SettingValue.Accent("#E8710A"))
        f.take()
        assertEquals("强调色也要回去", SettingValue.Accent("#1A73E8"), store[SettingId.ACCENT])
    }

    @Test
    fun `把同一个颜色重粘一遍不算改动，旧窗继续留着`() {
        store[SettingId.ACCENT] = SettingValue.Accent("#1A73E8")
        val f = facade()
        f.change(SettingId.PLAN_MODE, SettingValue.Flag(true))
        val first = f.offer.value
        // 大小写 / 井号不同 → 归一后是同一个值：不该顶掉上一个窗口，
        // 更不该弹一个「按下去什么都不改」的撤销。
        f.change(SettingId.ACCENT, SettingValue.Accent("#1a73e8"))
        assertEquals("上一次的机会还在", first, f.offer.value)
    }
}
