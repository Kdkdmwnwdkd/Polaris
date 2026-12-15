package com.beichen.polaris.core.agent

import com.beichen.polaris.core.FailureGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 「没做，为什么」（§11.19.6）。
 *
 * 守四件事：
 * 1. **三种原因各说各的**：没人回应必须说「不是拒绝」——不能替用户表态。
 * 2. **只记能确认的**：拒绝 / 超时 / 反复失败（第 2 次失败那一瞬），不猜原因。
 * 3. **落盘与保留**：同名同因累加、跨原因并存、坏文件回退 `.bak`、30 天过期、上限淘汰。
 * 4. **只记不判**：NotDoneBook 挂在 FailureGuard 上，熔断与未知重放守卫的行为一个字不变。
 */
class NotDoneTest {

    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun tmpFile(): File {
        val dir = Files.createTempDirectory("notdone-test").toFile()
        dir.deleteOnExit()
        return File(dir, "notdone.json")
    }

    private fun key(pkg: String = "com.tencent.mm", tool: String = "ui_tap", anchor: String = "确认") =
        "$pkg/$tool#$anchor"

    // ---- 文案 ----

    @Test
    fun `拒绝的提醒：说清上次拒绝过，并声明这次仍由用户决定`() {
        val now = 10 * day
        val note = NotDoneNote(key = key(), reason = NotDoneReason.REFUSED.code, hits = 1, lastAt = now - hour)
        val hint = NotDone.hintOf(note, now)
        assertTrue("应带时间：$hint", "上次（1 小时前）" in hint)
        assertTrue("应说被拒绝：$hint", "被你拒绝" in hint)
        assertTrue("不能替用户决定：$hint", "这次允不允许仍由你定" in hint)
        assertFalse("只一次不应说累计：$hint", "累计" in hint)
    }

    @Test
    fun `多次拒绝补上累计次数`() {
        val now = 10 * day
        val note = NotDoneNote(key = key(), reason = NotDoneReason.REFUSED.code, hits = 3, lastAt = now)
        val hint = NotDone.hintOf(note, now)
        assertTrue("次数应出现：$hint", "累计 3 次" in hint)
    }

    @Test
    fun `没人回应必须说不是拒绝`() {
        val now = 10 * day
        val note = NotDoneNote(key = key(), reason = NotDoneReason.UNANSWERED.code, hits = 1, lastAt = now)
        val hint = NotDone.hintOf(note, now)
        assertTrue("应说没人回应：$hint", "没人回应" in hint)
        assertTrue("必须声明不是拒绝：$hint", "不是拒绝" in hint)
        assertFalse("不能写成被拒绝：$hint", "被你拒绝" in hint)
    }

    @Test
    fun `反复失败的提醒：说清上次放弃了`() {
        val now = 10 * day
        val note = NotDoneNote(key = key(), reason = NotDoneReason.STUCK.code, hits = 2, lastAt = now - 2 * day)
        val hint = NotDone.hintOf(note, now)
        assertTrue("应说几回没过：$hint", "同一处试了几次没过" in hint)
        assertTrue("应说放弃了：$hint", "放弃了" in hint)
        assertTrue("应带时间：$hint", "2 天前" in hint)
    }

    @Test
    fun `未知原因不编文案`() {
        val note = NotDoneNote(key = key(), reason = "something_new", hits = 1, lastAt = 1_000L)
        assertEquals("", NotDone.hintOf(note, 2_000L))
    }

    @Test
    fun `位置键翻译成人话动作与描述`() {
        val now = 10 * day
        val note = NotDoneNote(
            key = key(),
            reason = NotDoneReason.REFUSED.code,
            tool = "ui_tap",
            hits = 2,
            lastAt = now - hour
        )
        assertEquals("点了「确认」", NotDone.actionOf(note))
        val desc = NotDone.describe(note, now)
        assertTrue("应说清原因：$desc", "你当时没允许" in desc)
        assertTrue("应带次数：$desc", "共 2 次" in desc)
        assertTrue("应带时间：$desc", "1 小时前" in desc)
    }

    // ---- 记账 ----

    @Test
    fun `同键同因累加次数且第一次时间不变`() {
        val f = tmpFile()
        val t0 = 10 * day
        val book = NotDoneBook(f, now = { t0 })
        book.record(key(), NotDoneReason.REFUSED, tool = "ui_tap", sample = "{\"x\":1}", at = t0)
        book.record(key(), NotDoneReason.REFUSED, tool = "ui_tap", sample = "{\"x\":2}", at = t0 + hour)
        val note = book.latestAt(key(), t0 + hour)
        assertNotNull("应能查到：$note", note)
        assertEquals(2, note!!.hits)
        assertEquals("第一次时间不能跟着挪", t0, note.firstAt)
        assertEquals("最近时间要更新", t0 + hour, note.lastAt)
        assertTrue("参数摘要保留最近一次", "x" in note.sample)
    }

    @Test
    fun `同键不同原因并存，最近一条胜出`() {
        val f = tmpFile()
        val t0 = 10 * day
        val book = NotDoneBook(f, now = { t0 })
        book.record(key(), NotDoneReason.REFUSED, at = t0 - hour)
        book.record(key(), NotDoneReason.UNANSWERED, at = t0)
        assertEquals(2, book.size())
        val latest = book.latestAt(key(), t0)
        assertEquals("取最近发生的那条", NotDoneReason.UNANSWERED.code, latest!!.reason)
        assertEquals(2, book.snapshot(t0).size)
    }

    @Test
    fun `空键不记`() {
        val book = NotDoneBook(tmpFile(), now = { 1_000L })
        assertNull(book.record("   ", NotDoneReason.REFUSED))
        assertEquals(0, book.size())
    }

    @Test
    fun `时钟回拨不把记录改旧也不当过期`() {
        val f = tmpFile()
        val t0 = 10 * day
        val book = NotDoneBook(f, now = { t0 })
        book.record(key(), NotDoneReason.REFUSED, at = t0)
        // 用户把系统时间调早了一天：lastAt 不能被改小，也不能因此被判过期。
        book.record(key(), NotDoneReason.REFUSED, at = t0 - day)
        val note = book.latestAt(key(), t0 - day)!!
        assertEquals("时间不能被改旧", t0, note.lastAt)
        assertEquals(2, note.hits)
    }

    // ---- 落盘 ----

    @Test
    fun `落盘后重开读回`() {
        val f = tmpFile()
        val t0 = 10 * day
        NotDoneBook(f, now = { t0 }).apply {
            record(key(), NotDoneReason.STUCK, tool = "ui_tap", sample = "{}", at = t0)
        }
        val reopened = NotDoneBook(f, now = { t0 })
        val note = reopened.latestAt(key(), t0)
        assertNotNull("重开应还在", note)
        assertEquals(NotDoneReason.STUCK.code, note!!.reason)
    }

    @Test
    fun `主文件写坏回退到上一版备份`() {
        val f = tmpFile()
        val t0 = 10 * day
        val book = NotDoneBook(f, now = { t0 })
        book.record(key(anchor = "第一处"), NotDoneReason.REFUSED, at = t0)
        // 第二次写盘才会把上一版留成 .bak。
        book.record(key(anchor = "第二处"), NotDoneReason.REFUSED, at = t0 + hour)
        val bak = File(f.path + ".bak")
        assertTrue(".bak 应已生成", bak.exists())
        f.writeText("{ 这不是 JSON")
        val reopened = NotDoneBook(f, now = { t0 + hour })
        assertEquals("应回退到上一版（只有第一条）", 1, reopened.size())
        assertNotNull(reopened.latestAt(key(anchor = "第一处"), t0 + hour))
    }

    @Test
    fun `坏文件且无备份时当空表不崩`() {
        val f = tmpFile()
        f.writeText("not json at all")
        val book = NotDoneBook(f, now = { 1_000L })
        assertEquals(0, book.size())
        assertNull(book.latestAt(key(), 1_000L))
    }

    @Test
    fun `超过 30 天未再发生就过期`() {
        val f = tmpFile()
        val t0 = 40 * day
        val book = NotDoneBook(f, now = { t0 })
        book.record(key(), NotDoneReason.REFUSED, at = t0 - 31 * day)
        assertNull("31 天前的记录查不到了", book.latestAt(key(), t0))
        assertEquals(0, book.snapshot(t0).size)
        val t1 = 40 * day
        val fresh = NotDoneBook(f, now = { t1 })
        fresh.record(key(anchor = "新的"), NotDoneReason.REFUSED, at = t1 - 29 * day)
        assertNotNull("29 天内的还在", fresh.latestAt(key(anchor = "新的"), t1))
    }

    @Test
    fun `上限 100 条时先淘汰次数少且最久没出现的`() {
        val f = tmpFile()
        val t0 = 100 * day
        val book = NotDoneBook(f, now = { t0 })
        // 一条被拒 9 次的老记录（次数多，应留下）。
        repeat(9) { i -> book.record(key(anchor = "常被拒"), NotDoneReason.REFUSED, at = t0 - 10 * day + i * 1000L) }
        // 再塞 100 条只有 1 次的新记录 → 总数 101，淘汰第一条（次数最少且最久）。
        for (i in 0 until 100) {
            book.record(key(anchor = "新$i"), NotDoneReason.REFUSED, at = t0 - i * 1000L)
        }
        assertEquals(NotDone.MAX_NOTES, book.size())
        assertNotNull("次数多的老记录不该被淘汰", book.latestAt(key(anchor = "常被拒"), t0))
    }

    @Test
    fun `净化掉坏条目`() {
        val raw = """[{"key":"","reason":"refused"},{"key":"a/ui_tap#x","reason":"wrong"},{"key":"a/ui_tap#x","reason":"refused","hits":0,"lastAt":10},{"key":"a/ui_tap#x","reason":"refused","hits":3,"lastAt":20}]"""
        val list = NotDone.decode(raw)
        assertEquals("空键、未知原因应去掉，同键同因留次数大的", 1, list.size)
        assertEquals(3, list.first().hits)
    }

    @Test
    fun `清空真的清掉并落盘`() {
        val f = tmpFile()
        val t0 = 10 * day
        val book = NotDoneBook(f, now = { t0 })
        book.record(key(), NotDoneReason.REFUSED, at = t0)
        book.clear()
        assertEquals(0, book.size())
        assertEquals("清空后重开也应为空", 0, NotDoneBook(f, now = { t0 }).size())
    }

    // ---- 挂到 FailureGuard：第 2 次失败那一刻记 STUCK，只记不判 ----

    @Test
    fun `同一调用失败到第 2 次才记一次 STUCK`() {
        val f = tmpFile()
        val t0 = 10 * day
        val book = NotDoneBook(f, now = { t0 })
        val guard = FailureGuard(pits = null, notDone = book)
        val fp = "fp-1"
        val site = key()
        guard.onExecuted(fp, failed = true, tool = "ui_tap", code = "click_not_found", sample = "{}", site = site)
        assertEquals("第 1 次失败还不算放弃", 0, book.size())
        guard.onExecuted(fp, failed = true, tool = "ui_tap", code = "click_not_found", sample = "{}", site = site)
        val note = book.latestAt(site, t0)
        assertNotNull("第 2 次失败应记 STUCK", note)
        assertEquals(NotDoneReason.STUCK.code, note!!.reason)
        assertEquals(1, note.hits)
        // 被熔断后的再次失败也不该把 hits 顶上去（第 3 次、第 4 次失败阈值已过）。
        guard.onExecuted(fp, failed = true, tool = "ui_tap", code = "click_not_found", sample = "{}", site = site)
        assertEquals("只在那一次记", 1, book.latestAt(site, t0)!!.hits)
    }

    @Test
    fun `不给工具名时不记 STUCK，没有位置键时不污染别的记录`() {
        val f = tmpFile()
        val t0 = 10 * day
        val book = NotDoneBook(f, now = { t0 })
        val guard = FailureGuard(pits = null, notDone = book)
        guard.onExecuted("fp-2", failed = true, tool = "", code = "x")
        guard.onExecuted("fp-2", failed = true, tool = "", code = "x")
        assertEquals(0, book.size())
    }

    @Test
    fun `STUCK 不回流熔断判定：失败次数照旧`() {
        val f = tmpFile()
        val book = NotDoneBook(f, now = { 10 * day })
        val guard = FailureGuard(pits = null, notDone = book)
        val fp = guard.fingerprint("ui_tap", kotlinx.serialization.json.JsonObject(emptyMap()))
        val site = key()
        guard.onExecuted(fp, failed = true, tool = "ui_tap", code = "click_not_found", sample = "{}", site = site)
        guard.onExecuted(fp, failed = true, tool = "ui_tap", code = "click_not_found", sample = "{}", site = site)
        val st = guard.state(fp)
        assertEquals("失败计数仍是 2", 2, st.failures)
        assertTrue("熔断判定仍是 requiresChangedCall", st.requiresChangedCall)
        // 与不挂 notDone 的守卫行为一致：同样失败两次后拦同样指纹。
        val plain = FailureGuard()
        plain.onExecuted(fp, failed = true)
        plain.onExecuted(fp, failed = true)
        assertEquals(plain.state(fp).failures, st.failures)
    }
}
