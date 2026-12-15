package com.beichen.polaris.core.compensate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 自定义补偿路径（§11.20.5：境外支付与订阅类，用户自己写）。
 *
 * 守的是几条「不报错、只是悄悄说错」的坏法：
 *  - 用户规则抢在内置前面，把内置九类顶掉；
 *  - 写一个太短的动作词，屏幕上「订阅记录 / 取消订阅」全被记成出边界动作；
 *  - 期限乱编（1.5 小时、0 分钟、31 天）或留空被当成已过期；
 *  - 坏文件 / 坏条目让整页抛异常；
 *  - 长于 48 小时的期限被账本的保留期提前删掉。
 */
class CompensationCustomTest {

    private fun bookFile(): File =
        File(Files.createTempDirectory("custom-compensate").toFile(), "compensate/custom.json")

    private fun rule(
        word: String = "自动续费",
        how: String = "App Store → 订阅 → 取消续订",
        who: String = "Apple 支持",
        windowRaw: String = "7天"
    ): CustomCompensation {
        val out = CompensationCustom.add(emptyList(), word, how, who, windowRaw)
        assertTrue("应当能加上：$out", out is CompensationCustom.AddResult.Ok)
        return (out as CompensationCustom.AddResult.Ok).rules.first()
    }

    @Test
    fun `期限留空是没有确定期限，不是 0 分钟已过期`() {
        val r = CompensationCustom.parseWindow("")
        assertEquals(CompensationCustom.WindowResult.Ok(Compensation.NO_WINDOW), r)
        val blank = CompensationCustom.parseWindow("   ")
        assertEquals(CompensationCustom.WindowResult.Ok(Compensation.NO_WINDOW), blank)
    }

    @Test
    fun `分钟、小时、天三种写法都按毫秒换算`() {
        assertEquals(30L * 60_000L, (CompensationCustom.parseWindow("30分钟") as CompensationCustom.WindowResult.Ok).ms)
        assertEquals(24L * 3_600_000L, (CompensationCustom.parseWindow("24小时") as CompensationCustom.WindowResult.Ok).ms)
        assertEquals(7L * 24 * 3_600_000L, (CompensationCustom.parseWindow("7天") as CompensationCustom.WindowResult.Ok).ms)
        assertEquals(7L * 24 * 3_600_000L, (CompensationCustom.parseWindow("7 天") as CompensationCustom.WindowResult.Ok).ms)
    }

    @Test
    fun `乱写的期限被拒——小数、0、负数、纯数字、超过 30 天`() {
        listOf("1.5小时", "0分钟", "-3天", "60", "31天", "abc", "0天").forEach { raw ->
            assertTrue("应拒收「$raw」", CompensationCustom.parseWindow(raw) is CompensationCustom.WindowResult.Rejected)
        }
        assertEquals(
            CompensationCustom.WindowResult.Ok(30L * 24 * 3_600_000L),
            CompensationCustom.parseWindow("30天")
        )
    }

    @Test
    fun `一条合法的自定义规则能加上，期限转成毫秒`() {
        val r = rule()
        assertEquals("自动续费", r.word)
        assertEquals(7L * 24 * 3_600_000L, r.windowMs)
        assertEquals("没有确定期限，越早越好", CompensationCustom.windowText(Compensation.NO_WINDOW))
        assertTrue(CompensationCustom.windowText(r.windowMs) in listOf("7 天内", "7天内"))
    }

    @Test
    fun `只补充不替换内置——内置已覆盖的动作词不能自定义`() {
        val out = CompensationCustom.add(emptyList(), "付款", "在订单里申请退款", "商户", "7天")
        assertTrue(out is CompensationCustom.AddResult.Rejected)
        val reason = (out as CompensationCustom.AddResult.Rejected).reason
        assertTrue("理由应说明与内置冲突：$reason", reason.startsWith("内置规则已经覆盖"))
    }

    @Test
    fun `更具体的自定义词能盖过宽泛内置，平手或更短内置优先`() {
        val custom = CompensationCustom.toRules(listOf(
            rule(word = "境外支付", how = "在发卡行 App 里发起争议交易", who = "发卡行", windowRaw = "30天"),
            rule(word = "自动续费")
        ))
        val hit = Compensation.of("确认自动续费", custom)
        assertNotNull(hit)
        assertEquals("user:自动续费", hit!!.id)
        val built = Compensation.of("确认支付", custom)
        assertNotNull(built)
        assertEquals("平手时内置优先", "payment", built!!.id)
        val moreSpecific = Compensation.of("确认境外支付", custom)
        assertNotNull(moreSpecific)
        assertEquals("更具体的应当接管", "user:境外支付", moreSpecific!!.id)
        // 同一句里两个词都命中时按最长命中；「自动续费」4 字长于「支付」2 字。
        val both = Compensation.of("确认支付并开启自动续费", custom)
        assertEquals("user:自动续费", both!!.id)
    }

    @Test
    fun `信息页与取消动作不记——订阅记录、订阅管理、取消订阅都不命中`() {
        val custom = CompensationCustom.toRules(listOf(rule(word = "订阅")))
        listOf("订阅记录", "订阅管理", "取消订阅", "订阅说明", "订阅详情").forEach { text ->
            assertNull("「$text」不该被记成出边界动作", Compensation.of(text, custom))
        }
        assertNotNull(Compensation.of("确认订阅", custom))
    }

    @Test
    fun `英文与空格归一后能命中`() {
        val custom = CompensationCustom.toRules(listOf(rule(word = "Netflix 订阅")))
        assertNotNull(Compensation.of("确认 netflix 订阅", custom))
    }

    @Test
    fun `自定义命中后带上自己写的怎么撤、找谁与期限`() {
        val custom = CompensationCustom.toRules(listOf(rule()))
        val entry = Compensation.entryOf("确认自动续费 198 元", 10_000L, custom)
        assertNotNull(entry)
        entry!!
        assertEquals("user:自动续费", entry.rule)
        assertEquals("自动续费", entry.label)
        assertEquals("确认自动续费 198 元", entry.subject)
        assertEquals("App Store → 订阅 → 取消续订", entry.how)
        assertEquals("Apple 支持", entry.who)
        assertEquals(10_000L + 7L * 24 * 3_600_000L, entry.deadlineAt)
    }

    @Test
    fun `没有期限的自定义规则 deadlineAt 是 0 且状态是没有确定期限`() {
        val custom = CompensationCustom.toRules(listOf(rule(windowRaw = "")))
        val entry = Compensation.entryOf("确认自动续费", 10_000L, custom)!!
        assertEquals(0L, entry.deadlineAt)
        assertEquals(Compensation.State.OPEN_ENDED, Compensation.state(entry, 10_000L))
    }

    @Test
    fun `动作词太短、太长、怎么撤太短、找谁只写客服、重复，全被拒`() {
        assertTrue(CompensationCustom.add(emptyList(), "订", "去设置里取消", "Apple", "") is CompensationCustom.AddResult.Rejected)
        assertTrue(CompensationCustom.add(emptyList(), "自动续费".repeat(5), "去设置里取消", "Apple", "") is CompensationCustom.AddResult.Rejected)
        assertTrue(CompensationCustom.add(emptyList(), "自动续费", "取消", "Apple", "") is CompensationCustom.AddResult.Rejected)
        assertTrue(CompensationCustom.add(emptyList(), "自动续费", "去设置里取消", "客服", "") is CompensationCustom.AddResult.Rejected)
        assertTrue(CompensationCustom.add(emptyList(), "自动续费", "去设置里取消", "联系客服", "") is CompensationCustom.AddResult.Rejected)
        val one = rule()
        assertTrue(CompensationCustom.add(listOf(one), " 自动续费 ", "另一条怎么撤", "银行", "") is CompensationCustom.AddResult.Rejected)
    }

    @Test
    fun `最多存 30 条规则`() {
        val many = (1..CompensationCustom.MAX_RULES).map { "订阅$it" }
        var rules: List<CustomCompensation> = emptyList()
        many.forEach { w ->
            val out = CompensationCustom.add(rules, w, "去对应平台取消", "平台客服", "")
            assertTrue(out is CompensationCustom.AddResult.Ok)
            rules = (out as CompensationCustom.AddResult.Ok).rules
        }
        val over = CompensationCustom.add(rules, "再来一条", "去对应平台取消", "平台客服", "")
        assertTrue(over is CompensationCustom.AddResult.Rejected)
    }

    @Test
    fun `删一条按归一后的动作词删，不留死条目`() {
        val rules = listOf(rule(), rule(word = "境外支付", how = "在银行 App 里发起争议", who = "发卡行"))
        val after = CompensationCustom.remove(rules, " 自动续费 ")
        assertEquals(1, after.size)
        assertEquals("境外支付", after.first().word)
    }

    @Test
    fun `书：加上去重开还在，被拒的不落盘，删掉重开也不在`() {
        val f = bookFile()
        val book = CompensationCustomBook(f)
        assertTrue(book.add("自动续费", "App Store → 订阅 → 取消续订", "Apple 支持", "7天") is CompensationCustom.AddResult.Ok)
        assertTrue("被拒的不改表", book.add("付款", "去订单里退款", "商户", "") is CompensationCustom.AddResult.Rejected)

        val reopened = CompensationCustomBook(f).rules()
        assertEquals(1, reopened.size)
        assertEquals("自动续费", reopened.first().word)
        assertEquals(7L * 24 * 3_600_000L, reopened.first().windowMs)

        assertTrue(CompensationCustomBook(f).remove("自动续费"))
        assertTrue("删掉要落盘", CompensationCustomBook(f).rules().isEmpty())
    }

    @Test
    fun `书：坏文件当空表且回退 bak，不抛异常`() {
        val f = bookFile()
        val book = CompensationCustomBook(f)
        book.add("自动续费", "App Store → 订阅 → 取消续订", "Apple 支持", "7天")
        // 第二次写盘才会把上一版留成 .bak（与 BackupBook 同一套回退口径）。
        book.add("境外支付", "在银行 App 发起争议", "发卡行", "")
        val bak = File(f.path + ".bak")
        assertTrue(bak.exists())
        f.writeText("{ 这不是 JSON")
        val reopened = CompensationCustomBook(f)
        assertEquals("坏文件应回退到 .bak 里的上一版", 1, reopened.rules().size)
        assertEquals("自动续费", reopened.rules().first().word)
    }

    @Test
    fun `净化跳过坏条目与内置冲突条目，不截断有效条目`() {
        val raw = listOf(
            CustomCompensation("自动续费", "App Store → 订阅 → 取消续订", "Apple 支持", 60_000L),
            CustomCompensation("订", "太短的动作词", "Apple 支持", 0L),
            CustomCompensation("付款", "与内置冲突", "商户", 0L),
            CustomCompensation("境外支付", "在银行 App 发起争议", "发卡行", 0L)
        )
        val clean = CompensationCustom.sanitize(raw)
        assertEquals(listOf("自动续费", "境外支付"), clean.map { it.word })
    }

    @Test
    fun `长于 48 小时的自定义期限，账本不会提前删；过期后再留一天才清`() {
        val f = bookFile()
        val at = 1_700_000_000_000L
        val custom = CompensationCustom.toRules(listOf(rule(windowRaw = "7天")))
        val entry = Compensation.entryOf("确认自动续费", at, custom)!!
        val ledger = CompensationLedger(File(f.parentFile, "notes.json")) { at }
        ledger.record(listOf(entry), at)
        val day = 24L * 3_600_000L
        // 第 3 天还早于 7 天期限：必须还在（原来 48 小时会清掉）。
        assertEquals(1, CompensationLedger(File(f.parentFile, "notes.json")) { at + 3 * day }.size())
        // 刚过期仍然留一天供用户回看。
        assertEquals(1, CompensationLedger(File(f.parentFile, "notes.json")) { at + 7 * day + 12 * 3_600_000L }.size())
        // 过期一天之后才清掉。
        assertEquals(0, CompensationLedger(File(f.parentFile, "notes.json")) { at + 8 * day + 3_600_000L }.size())
    }
}
