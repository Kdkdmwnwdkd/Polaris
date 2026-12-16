package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 「路口预警」纯口径（§11.19.2 ①）。
 *
 * 每条对应一种「安静地坏掉」的错法：审批拒绝被当成路不通、同回合重试被算成三个回合、
 * 过期不删还在提醒、坏文件把整表弄没、键不带应用导致两个 App 串账、文案读起来像禁令。
 */
class RoadTest {

    private val t0 = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val pkg = "com.tencent.mm"

    private fun tmp(name: String): File =
        Files.createTempDirectory("road-$name").toFile()

    private fun book(name: String, file: File = File(tmp(name), "roads.json")) =
        RoadBook(file) { t0 }

    @Test
    fun `结果码分类：只把真的失败算没走通`() {
        for (c in listOf(
            "ok", "", "approval_denied", "approval_timeout", "no_approver",
            "plan_out_of_scope", "duplicate_in_batch", "requires_changed_call",
            "turn_budget_exhausted", "journal_unavailable", "cancelled",
            "cancelled_unknown", "not_dispatched", "guard_timeout", "guard_failed",
            "egress_blocked", "service_not_ready", "service_unavailable",
            "permission_denied", "x_blocked"
        )) {
            assertFalse("不应算没走通：$c", Road.counts(c))
        }
        for (c in listOf(
            "click_not_found", "element_not_found", "exception", "tool_timeout",
            "tool_timeout_unknown", "unknown_tool", "tool_not_enabled", "bad_args"
        )) {
            assertTrue("应算没走通：$c", Road.counts(c))
        }
    }

    @Test
    fun `路线键：任务类、包名、步号都要合法`() {
        assertEquals("refund|$pkg|3", Road.keyOf("refund", pkg, 3))
        assertEquals("refund|$pkg|0", Road.keyOf(" refund ", " $pkg ", 0))
        assertNull("未知任务类不编", Road.keyOf("chat", pkg, 0))
        assertNull("未知任务类不编", Road.keyOf("", pkg, 0))
        assertNull("脏包名不记", Road.keyOf("refund", "not a package", 0))
        assertNull("空包名不记", Road.keyOf("refund", " ", 0))
        assertNull("负步号不记", Road.keyOf("refund", pkg, -1))
    }

    @Test
    fun `任务类：本轮优先，短句回看最近两条用户消息，判不出返回空串`() {
        assertEquals("refund", Road.taskOf("把这单退掉", emptyList()))
        assertEquals("pay", Road.taskOf("继续", listOf("帮我付款")))
        assertEquals("delete", Road.taskOf("好的", listOf("帮我删除这张照片")))
        assertEquals("退款优先于更早的消息", "refund", Road.taskOf("帮我退款", listOf("删除这张照片")))
        assertEquals("只看最近两条", "", Road.taskOf("继续", listOf("帮我退款", "嗯", "好的")))
        assertEquals("无关输入不猜", "", Road.taskOf("今天天气怎么样", emptyList()))
    }

    @Test
    fun `同一个回合同一步失败多次只算一个回合`() {
        val b = book("dedupe")
        b.record("turn-a", "refund", pkg, 3, "ui_tap", "click_not_found", at = t0)
        val again = b.record("turn-a", "refund", pkg, 3, "ui_tap", "click_not_found", at = t0 + 1)
        assertNotNull(again)
        assertEquals("同回合不重复计回合", 1, again!!.turns)
        val second = b.record("turn-b", "refund", pkg, 3, "ui_tap", "click_not_found", at = t0 + 2)
        assertEquals(2, second!!.turns)
        val third = b.record("turn-c", "refund", pkg, 3, "ui_click", "exception", at = t0 + 3)
        assertEquals(3, third!!.turns)
        assertEquals("最近一次工具更新", "ui_click", third.tool)
        assertEquals("最近一次结果码更新", "exception", third.code)
    }

    @Test
    fun `空回合令牌不去重`() {
        val b = book("empty-turn")
        b.record("", "refund", pkg, 1, "ui_tap", "exception", at = t0)
        val n = b.record("", "refund", pkg, 1, "ui_tap", "exception", at = t0 + 1)
        assertEquals(2, n!!.turns)
    }

    @Test
    fun `闸门类结果码不写账本`() {
        val b = book("ignored")
        assertNull(b.record("t1", "refund", pkg, 2, "ui_tap", "approval_denied", at = t0))
        assertNull(b.record("t1", "refund", pkg, 2, "ui_tap", "service_not_ready", at = t0))
        assertNull(b.record("t1", "refund", pkg, 2, "ui_tap", "egress_blocked", at = t0))
        assertEquals(0, b.size())
    }

    @Test
    fun `非法键不写账本`() {
        val b = book("bad-key")
        assertNull(b.record("t1", "chat", pkg, 2, "ui_tap", "exception", at = t0))
        assertNull(b.record("t1", "refund", "worse pkg", 2, "ui_tap", "exception", at = t0))
        assertNull(b.record("t1", "refund", pkg, -1, "ui_tap", "exception", at = t0))
        assertEquals(0, b.size())
    }

    @Test
    fun `两个回合不提醒，三个回合才提醒`() {
        val b = book("threshold")
        b.record("t1", "refund", pkg, 3, "ui_tap", "click_not_found", at = t0)
        b.record("t2", "refund", pkg, 3, "ui_tap", "click_not_found", at = t0 + 1)
        assertNull("两个回合不够门槛", b.warn("refund", pkg, 3, t0 + 2))
        b.record("t3", "refund", pkg, 3, "ui_tap", "click_not_found", at = t0 + 3)
        val w = b.warn("refund", pkg, 3, t0 + 4)
        assertNotNull("三个回合到门槛", w)
        assertEquals(3, w!!.turns)
    }

    @Test
    fun `查询键不合法返回 null`() {
        val b = book("warn-key")
        b.record("t1", "refund", pkg, 3, "ui_tap", "exception", at = t0)
        assertNull(b.warn("", pkg, 3, t0))
        assertNull(b.warn("chat", pkg, 3, t0))
        assertNull(b.warn("refund", "", 3, t0))
        assertNull(b.warn("refund", pkg, -1, t0))
        assertNull("别的步不串", b.warn("refund", pkg, 4, t0))
        assertNull("别的应用不串", b.warn("refund", "com.eg.android.AlipayGphone", 3, t0))
        assertNull("别的任务类不串", b.warn("pay", pkg, 3, t0))
    }

    @Test
    fun `过期不再提醒但保留在盘上，时钟回拨不算过期`() {
        val b = book("expire")
        for (i in 1..3) b.record("t$i", "refund", pkg, 1, "ui_tap", "exception", at = t0)
        assertNotNull("到期前一天仍提醒", b.warn("refund", pkg, 1, t0 + Road.KEEP_MS - 1))
        assertNull("到期后不再提醒", b.warn("refund", pkg, 1, t0 + Road.KEEP_MS + 1))
        assertTrue("快照不列过期项", b.snapshot(t0 + Road.KEEP_MS + 1).isEmpty())
        assertNotNull("时钟回拨（now 更早）不算过期", b.warn("refund", pkg, 1, t0 - day))
        assertEquals("过期记录还在盘上等清理", 1, b.size())
    }

    @Test
    fun `时钟回拨不把记录改旧`() {
        val b = book("rollback")
        for (i in 1..3) b.record("t$i", "refund", pkg, 1, "ui_tap", "exception", at = t0)
        val n = b.record("t4", "refund", pkg, 1, "ui_tap", "exception", at = t0 - 5 * day)
        assertEquals("lastAt 取较大值", t0, n!!.lastAt)
        assertNotNull(b.warn("refund", pkg, 1, t0))
    }

    @Test
    fun `落盘后重开还在`() {
        val f = File(tmp("persist"), "roads.json")
        val b1 = RoadBook(f) { t0 }
        b1.record("t1", "refund", pkg, 2, "ui_tap", "click_not_found", "com.tencent.mm/ui_tap#确认", "{\"text\":\"确认\"}", t0)
        assertTrue(f.exists())
        val b2 = RoadBook(f) { t0 }
        assertEquals(1, b2.size())
        val n = b2.snapshot(t0).single()
        assertEquals(2, n.step)
        assertEquals("ui_tap", n.tool)
        assertEquals("click_not_found", n.code)
        assertEquals("com.tencent.mm/ui_tap#确认", n.site)
    }

    @Test
    fun `主文件写坏回退到 bak，两个都坏当空表`() {
        val f = File(tmp("bak"), "roads.json")
        val b = RoadBook(f) { t0 }
        b.record("t1", "refund", pkg, 1, "ui_tap", "exception", at = t0)
        b.record("t2", "refund", pkg, 1, "ui_tap", "exception", at = t0 + 1)
        val bak = File(f.path + ".bak")
        assertTrue("二次写盘应留 .bak", bak.exists())
        f.writeText("{ 不是 JSON")
        val fallback = RoadBook(f) { t0 }
        assertEquals("坏主文件回退上一版", 1, fallback.size())
        bak.writeText("也不是 JSON")
        val empty = RoadBook(f) { t0 }
        assertEquals("两个都坏当空表", 0, empty.size())
        assertNull(empty.warn("refund", pkg, 1, t0))
    }

    @Test
    fun `清空后重开也是空的`() {
        val f = File(tmp("clear"), "roads.json")
        val b1 = RoadBook(f) { t0 }
        b1.record("t1", "refund", pkg, 1, "ui_tap", "exception", at = t0)
        b1.clear()
        assertEquals(0, b1.size())
        val b2 = RoadBook(f) { t0 }
        assertEquals(0, b2.size())
    }

    @Test
    fun `超过上限淘汰回合少且最久的`() {
        val b = book("cap")
        for (i in 1..3) b.record("hot$i", "refund", pkg, 0, "ui_tap", "exception", at = t0 + i)
        for (i in 1..Road.MAX_ROADS - 1) {
            b.record("c$i", "delete", "com.p$i.app", 0, "ui_tap", "exception", at = t0 + 100 + i)
        }
        assertEquals(Road.MAX_ROADS, b.size())
        b.record("new", "pay", "com.new.app", 0, "ui_tap", "exception", at = t0 + 9999)
        assertEquals(Road.MAX_ROADS, b.size())
        assertNotNull("回合多的留着", b.warn("refund", pkg, 0, t0 + 9999))
        assertNull("回合少且最久的被淘汰", b.warn("delete", "com.p1.app", 0, t0 + 9999))
    }

    @Test
    fun `摘要截断与文本长度上限`() {
        val b = book("trim")
        val longSample = "x".repeat(500)
        val n = b.record("t1", "refund", pkg, 0, "t".repeat(200), "c".repeat(200), sample = longSample, at = t0)!!
        assertEquals(Road.MAX_SAMPLE, n.sample.length)
        assertEquals(64, n.tool.length)
        assertEquals(64, n.code.length)
    }

    @Test
    fun `净化：坏条目丢掉、同键合并取回合多、零回合补成 1`() {
        val bad = RoadNote(task = "chat", pkg = pkg, step = 1)
        val badPkg = RoadNote(task = "refund", pkg = "not valid", step = 1)
        val a = RoadNote(task = "refund", pkg = pkg, step = 1, turns = 1, lastAt = 5)
        val b = RoadNote(task = "refund", pkg = pkg, step = 1, turns = 4, lastAt = 1)
        val c = RoadNote(task = "delete", pkg = pkg, step = 2, turns = 0, lastAt = 9)
        val list = Road.decode(Road.encode(listOf(bad, badPkg, a, b, c)))
        assertEquals("坏条目应丢", 2, list.size)
        val merged = list.first { it.task == "refund" }
        assertEquals("同键保留回合多的", 4, merged.turns)
        val fixed = list.first { it.task == "delete" }
        assertEquals("零回合补成 1", 1, fixed.turns)
    }

    @Test
    fun `坏 JSON 当空表，不抛`() {
        assertNull(Road.decodeOrNull("{坏"))
        assertNull(Road.decodeOrNull(""))
        assertTrue(Road.decode("{坏").isEmpty())
    }

    @Test
    fun `编解码往返保留字段`() {
        val n = RoadNote("pay", pkg, 5, 3, "ui_tap", "exception", "$pkg/ui_tap#确认", "{}", 10, 20, "t3")
        val back = Road.decode(Road.encode(listOf(n))).single()
        assertEquals(n, back)
    }

    @Test
    fun `预警文案：说清哪个路口、几个回合、最近一次，且明说只提醒`() {
        val n = RoadNote(
            task = "refund", pkg = pkg, step = 3, turns = 3,
            tool = "ui_tap", code = "click_not_found",
            site = "$pkg/a:Pay/ui_tap#确认", lastAt = t0
        )
        val line = Road.advice(n)
        assertTrue("缺固定前缀：$line", line.startsWith("⚠️ 路口预警："))
        assertTrue("应说任务类人话：$line", "退款" in line)
        assertTrue("应说应用：$line", pkg in line)
        assertTrue("应说第几步：$line", "第 4 步" in line)
        assertTrue("应说几个回合：$line", "3 个回合" in line)
        assertTrue("应翻最近动作：$line", "点了「确认」" in line)
        assertTrue("应带结果码：$line", "click_not_found" in line)
        assertTrue("必须写明只提醒不拦：$line", "只提醒，不拦你" in line)
        assertFalse("不得出现内部 id 当任务名", "这类任务（refund）" in line)
    }

    @Test
    fun `没有位置键时用工具名兜底，不抛`() {
        val n = RoadNote(task = "delete", pkg = pkg, step = 0, turns = 3, tool = "ui_tap", code = "exception")
        val line = Road.advice(n)
        assertTrue(line, "点了" in line || "ui_tap" in line)
    }

    @Test
    fun `列表描述包含任务、动作、步号、回合数与多久前`() {
        val n = RoadNote("pay", pkg, 2, 4, "ui_tap", "exception", "$pkg/ui_tap#支付", "", t0, t0 + 3 * day)
        val d = Road.describe(n, t0 + 5 * day)
        assertTrue(d, "付款" in d)
        assertTrue(d, "第 3 步" in d)
        assertTrue(d, "4 个回合没走通" in d)
        assertTrue(d, "2 天前" in d)
    }
}
