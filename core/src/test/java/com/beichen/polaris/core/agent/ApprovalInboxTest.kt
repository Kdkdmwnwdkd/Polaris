package com.beichen.polaris.core.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * §11.17.8 (2) 审批待办箱（ApprovalInbox）的纯口径。
 *
 * 每条对着一种「不报错、只是把待办做歪」的坏法：
 *  - 待办不过期或差 1ms 就提前过期 → 一小时前的确认还能补批 / 到点那一下批不了；
 *  - 重复无人回应不合并（或合并把时限留旧） → 列表里同一件事几十条 / 第三次比第一次先过期；
 *  - 满了不挤老的不删历史 → 待办箱自己变成内存泄漏，最该处理的被挤掉；
 *  - 已裁决的还能改判 / 已过期的点下去变成允许 → 记录被篡改、过期还被放行；
 *  - 重试话术丢了工具名摘要或编「刚才那个操作」 → 模型重做时不知道是哪件事；
 *  - reset 不清或 id 不回 1 → 用例串状态、id 越跑越大。
 */
class ApprovalInboxTest {

    private val t0 = 1_000_000L

    @Before
    fun setUp() {
        ApprovalInbox.reset()
    }

    @After
    fun tearDown() {
        ApprovalInbox.reset()
    }

    @Test
    fun `超时进待办：默认待处理，10 分钟后过期`() {
        val t = ApprovalInbox.miss("ui_tap", "点了「确认支付」", "conv-1", t0)
        assertEquals(1L, t.id)
        assertEquals("ui_tap", t.toolName)
        assertEquals("点了「确认支付」", t.summary)
        assertEquals("conv-1", t.conversationId)
        assertEquals(ApprovalInbox.Status.PENDING, t.status)
        assertEquals(1, t.repeats)
        assertEquals(t0, t.createdAtMs)
        assertEquals("TTL 必须是 10 分钟", 600_000L, ApprovalInbox.TTL_MS)
        assertEquals(t0 + 600_000L, t.expiresAtMs)
        assertEquals(0L, t.decidedAtMs)
        assertEquals(1, ApprovalInbox.count(t0))
        assertEquals(listOf(1L), ApprovalInbox.open.value.map { it.id })
    }

    @Test
    fun `摘要去换行并截到 300 字`() {
        val raw = "第一行\n第二行\t" + "啊".repeat(400)
        val t = ApprovalInbox.miss("shell_run", raw, "", t0)
        assertEquals("摘要上限 300 字", 300, ApprovalInbox.MAX_SUMMARY)
        assertEquals(300, t.summary.length)
        assertFalse("不能留着换行", t.summary.contains("\n"))
        assertTrue("开头要保留", t.summary.startsWith("第一行 第二行"))
    }

    @Test
    fun `同一件事重复无人回应合并并顺延时限`() {
        val a = ApprovalInbox.miss("ui_tap", "点了「确认支付」", "conv-1", t0)
        val b = ApprovalInbox.miss("ui_tap", "点了「确认支付」", "conv-1", t0 + 200_000L)
        assertEquals("合并成同一条", a.id, b.id)
        assertEquals("次数要累加", 2, b.repeats)
        assertEquals("过期时刻从最近一次重算", t0 + 200_000L + 600_000L, b.expiresAtMs)
        assertEquals("首次时刻不动", t0, b.createdAtMs)
        assertEquals("列表里只有一条", 1, ApprovalInbox.count(t0 + 200_000L))
    }

    @Test
    fun `工具或摘要不同各记一条`() {
        val a = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0)
        val b = ApprovalInbox.miss("ui_tap", "点了「取消」", "c", t0 + 1)
        val c = ApprovalInbox.miss("shell_run", "点了「确认」", "c", t0 + 2)
        assertEquals(3, listOf(a.id, b.id, c.id).toSet().size)
        assertEquals(listOf(a.id, b.id, c.id), ApprovalInbox.open.value.map { it.id })
    }

    @Test
    fun `同一件事过期后再发生是新的一条`() {
        val a = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0)
        val b = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0 + 600_000L)
        assertTrue("过期的那条不能和新的一条合并", a.id != b.id)
        assertEquals(1, b.repeats)
        assertEquals(1, ApprovalInbox.count(t0 + 600_000L))
    }

    @Test
    fun `待办满 20 条时第 21 条挤掉最老的`() {
        assertEquals("待办上限 20 条", 20, ApprovalInbox.MAX_OPEN)
        val first = ApprovalInbox.miss("ui_tap", "第 1 件事", "c", t0)
        for (i in 2..20) {
            ApprovalInbox.miss("ui_tap", "第 $i 件事", "c", t0 + i)
        }
        assertEquals(20, ApprovalInbox.count(t0 + 100))
        val extra = ApprovalInbox.miss("ui_tap", "第 21 件事", "c", t0 + 100)
        val open = ApprovalInbox.open.value
        assertEquals("待办不能超过上限", 20, open.size)
        assertFalse("最老的必须被挤掉", open.any { it.id == first.id })
        assertTrue("新来的要在", open.any { it.id == extra.id })
        assertTrue("被挤掉的记成过期", ApprovalInbox.take(first.id, ApprovalInbox.Action.ALLOW, t0 + 101) is ApprovalInbox.Take.Expired)
    }

    @Test
    fun `允许一次：从待处理移除并记下裁决时刻`() {
        val t = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0)
        val r = ApprovalInbox.take(t.id, ApprovalInbox.Action.ALLOW, t0 + 5_000L)
        assertTrue("应是允许成功", r is ApprovalInbox.Take.Allowed)
        val decided = (r as ApprovalInbox.Take.Allowed).ticket
        assertEquals(ApprovalInbox.Status.ALLOWED, decided.status)
        assertEquals(t0 + 5_000L, decided.decidedAtMs)
        assertEquals("待处理列表应清空", 0, ApprovalInbox.count(t0 + 5_000L))
        assertEquals(0, ApprovalInbox.open.value.size)
    }

    @Test
    fun `拒绝同样收口且不可改为允许`() {
        val t = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0)
        val first = ApprovalInbox.take(t.id, ApprovalInbox.Action.DENY, t0 + 1)
        assertTrue(first is ApprovalInbox.Take.Denied)
        val again = ApprovalInbox.take(t.id, ApprovalInbox.Action.ALLOW, t0 + 2)
        assertTrue("已拒绝不能改判成允许", again is ApprovalInbox.Take.AlreadyDecided)
        assertEquals(ApprovalInbox.Status.DENIED, (again as ApprovalInbox.Take.AlreadyDecided).ticket.status)
        assertEquals(0, ApprovalInbox.count(t0 + 2))
    }

    @Test
    fun `过期边界：差 1ms 还能批，恰好到点算过期`() {
        val a = ApprovalInbox.miss("ui_tap", "差 1ms", "c", t0)
        val ok = ApprovalInbox.take(a.id, ApprovalInbox.Action.ALLOW, a.expiresAtMs - 1)
        assertTrue("到点前 1ms 应该还能批", ok is ApprovalInbox.Take.Allowed)

        val b = ApprovalInbox.miss("ui_tap", "恰好到点", "c", t0)
        val late = ApprovalInbox.take(b.id, ApprovalInbox.Action.ALLOW, b.expiresAtMs)
        assertTrue("恰好到点就是过期", late is ApprovalInbox.Take.Expired)
        assertEquals(ApprovalInbox.Status.EXPIRED, (late as ApprovalInbox.Take.Expired).ticket.status)
    }

    @Test
    fun `refresh 扫过期并让待处理列表自己清空`() {
        val t = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0)
        assertEquals(1, ApprovalInbox.refresh(t.expiresAtMs - 1).size)
        assertEquals(0, ApprovalInbox.refresh(t.expiresAtMs).size)
        assertEquals("StateFlow 也要跟着清", 0, ApprovalInbox.open.value.size)
    }

    @Test
    fun `已处理历史只留最近 20 条`() {
        assertEquals("已处理历史上限 20 条", 20, ApprovalInbox.MAX_DONE)
        val ids = (1..25).map { i ->
            ApprovalInbox.miss("ui_tap", "第 $i 件事", "c", t0 + i).id.also { id ->
                ApprovalInbox.take(id, ApprovalInbox.Action.DENY, t0 + i)
            }
        }
        assertTrue("最早的处理记录应被丢掉", ApprovalInbox.take(ids.first(), ApprovalInbox.Action.ALLOW, t0 + 100) is ApprovalInbox.Take.Missing)
        val last = ApprovalInbox.take(ids.last(), ApprovalInbox.Action.ALLOW, t0 + 100)
        assertTrue("最近的处理记录要留着", last is ApprovalInbox.Take.AlreadyDecided)
    }

    @Test
    fun `未知 id 返回 Missing`() {
        assertTrue(ApprovalInbox.take(999L, ApprovalInbox.Action.ALLOW, t0) is ApprovalInbox.Take.Missing)
    }

    @Test
    fun `retryMessage 带工具名与摘要并说重新执行；空摘要不编`() {
        val t = ApprovalInbox.miss("ui_tap", "点了「确认支付」", "c", t0)
        val msg = ApprovalInbox.retryMessage(t)
        assertTrue("要带工具名：$msg", msg.contains("ui_tap"))
        assertTrue("要带摘要：$msg", msg.contains("点了「确认支付」"))
        assertTrue("要说清是重新执行：$msg", msg.contains("重新执行"))
        val blank = t.copy(summary = "")
        val bare = ApprovalInbox.retryMessage(blank)
        assertTrue("空摘要只说工具名：$bare", bare == "刚才那条确认我同意了（ui_tap）。请重新执行这一步。")
        assertFalse("不许编「刚才那个操作」", bare.contains("刚才那个操作"))
    }

    @Test
    fun `剩余秒数向上取整，到点归零`() {
        val t = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0)
        assertEquals(600, ApprovalInbox.remainingSeconds(t, t0))
        assertEquals("差 1 毫秒也要算 1 秒", 1, ApprovalInbox.remainingSeconds(t, t.expiresAtMs - 1))
        assertEquals("到点就是 0", 0, ApprovalInbox.remainingSeconds(t, t.expiresAtMs))
        assertEquals("过期后不出现负数", 0, ApprovalInbox.remainingSeconds(t, t.expiresAtMs + 5_000))
        assertEquals("整 500 毫秒 = 1 秒", 1, ApprovalInbox.remainingSeconds(t, t0 + 599_500))
    }

    @Test
    fun `reset 清空并让 id 从 1 重来`() {
        val t = ApprovalInbox.miss("ui_tap", "点了「确认」", "c", t0)
        ApprovalInbox.take(t.id, ApprovalInbox.Action.ALLOW, t0 + 1)
        ApprovalInbox.miss("ui_tap", "还挂着的一条", "c", t0 + 2)
        ApprovalInbox.reset()
        assertEquals(0, ApprovalInbox.count(t0 + 3))
        assertEquals("待处理流也必须清空", 0, ApprovalInbox.open.value.size)
        assertEquals("id 要回到 1", 1L, ApprovalInbox.miss("ui_tap", "新的一条", "c", t0 + 4).id)
    }
}
