package com.beichen.polaris.core.effects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 自定义语义依赖规则（§11.21.4 ④）。
 *
 * 守三件事：
 * 1. **校验在纯函数一处**：太短的动作词会到处命中、空后果是死规则、重复动作词会撞车。
 * 2. **补充不替换**：用户加「卸载微信」是为了补「小程序登录态没了」，不能把内置四条顶掉。
 * 3. **落盘与备份合并**：整表读入写回、删一条真的没了、坏文件回退 `.bak`、合并保留本机。
 */
class DependencyRulesTest {

    private val noExisting = emptyList<DependencyRule>()

    // ---- 解析与校验 ----

    @Test
    fun `解析后果：换行与顿号都拆，逗号不拆`() {
        assertEquals(
            "换行与顿号都拆，逗号是句内标点不能拆",
            listOf("运费险用掉", "优惠券不退，积分扣回", "聊天记录清空"),
            DependencyRules.parseEffects("运费险用掉\n优惠券不退，积分扣回、聊天记录清空")
        )
    }

    @Test
    fun `解析后果会去掉项目符号和重复项`() {
        assertEquals(
            listOf("小程序登录态没了", "聊天文件打不开"),
            DependencyRules.parseEffects("  - 小程序登录态没了\n· 聊天文件打不开\n- 小程序登录态没了\n")
        )
    }

    @Test
    fun `动作词太短或太长都被拒`() {
        assertTrue(
            "一个字会到处命中",
            DependencyRules.check("退", listOf("这样"), noExisting)!!.contains("至少")
        )
        assertTrue(
            "超过 24 字对不上按钮文字",
            DependencyRules.check("一二三四五六七八九十一二三四五六七八九十一二三四五", listOf("这样"), noExisting)!!
                .contains("24")
        )
        assertTrue("空动作词被拒", DependencyRules.check("   ", listOf("这样"), noExisting) != null)
    }

    @Test
    fun `后果为空、过多、过长都被拒`() {
        assertTrue(DependencyRules.check("卸载微信", DependencyRules.parseEffects("  \n 、"), noExisting) != null)
        val tooMany = (1..9).map { "后果$it" }
        assertTrue(DependencyRules.check("卸载微信", tooMany, noExisting)!!.contains("8"))
        val tooLong = "长".repeat(41)
        assertTrue(DependencyRules.check("卸载微信", listOf(tooLong), noExisting)!!.contains("40"))
    }

    @Test
    fun `重复动作词按归一后比较（大小写与空格）`() {
        val existing = listOf(DependencyRule("Uninstall App", listOf("登录态失效")))
        val reason = DependencyRules.check("uninstallapp", listOf("别的"), existing)
        assertNotNull("大小写与空格归一后算同一条", reason)
        assertTrue(reason!!.contains("已经有一条"))
    }

    @Test
    fun `超过 30 条规则后拒绝新增`() {
        val many = (1..DependencyRules.MAX_RULES).map { DependencyRule("动作$it", listOf("后果")) }
        val reason = DependencyRules.check("再来一条", listOf("后果"), many)
        assertNotNull(reason)
        assertTrue(reason!!.contains("${DependencyRules.MAX_RULES}"))
    }

    @Test
    fun `新增成功会去掉首尾空白并保留后果顺序`() {
        val r = DependencyRules.add(noExisting, " 卸载微信 ", " 小程序登录态没了 \n聊天文件打不开")
        assertTrue(r is DependencyRules.AddResult.Ok)
        val rule = (r as DependencyRules.AddResult.Ok).rules.single()
        assertEquals("卸载微信", rule.action)
        assertEquals(listOf("小程序登录态没了", "聊天文件打不开"), rule.effects)
    }

    @Test
    fun `删除按归一后的动作词匹配`() {
        val existing = listOf(
            DependencyRule("卸载 微信", listOf("小程序登录态没了")),
            DependencyRule("领红包", listOf("红包退回"))
        )
        val left = DependencyRules.remove(existing, "卸载微信")
        assertEquals(1, left.size)
        assertEquals("领红包", left.single().action)
        assertEquals("删不存在的条目原样返回", existing, DependencyRules.remove(existing, "不存在"))
    }

    // ---- 匹配：补充不替换 ----

    @Test
    fun `转成规则表时跳过坏条目且后果都是 LOSES`() {
        val rules = DependencyRules.toRules(
            listOf(
                DependencyRule("卸载微信", listOf("小程序登录态没了", " ")),
                DependencyRule("x", listOf("太短被跳过")),
                DependencyRule("领红包", emptyList())
            )
        )
        assertEquals(1, rules.size)
        val rule = rules.single()
        assertEquals("user:卸载微信", rule.id)
        assertEquals(listOf(Effects.Kind.LOSES), rule.effects.map { it.kind })
        assertEquals(listOf("小程序登录态没了"), rule.effects.map { it.what })
    }

    @Test
    fun `自定义规则补充内置规则而不是替换`() {
        val extra = DependencyRules.toRules(listOf(DependencyRule("卸载微信", listOf("小程序登录态没了"))))
        val whats = Effects.of("卸载微信", extra = extra).map { it.effect.what }
        assertTrue("内置的登录态失效不能被顶掉：$whats", "登录态失效" in whats)
        assertTrue("自定义后果要补进来：$whats", "小程序登录态没了" in whats)
        assertTrue("自定义命中规则 id 带 user: 前缀", Effects.of("卸载微信", extra = extra).any { it.rule == "user:卸载微信" })
    }

    @Test
    fun `自定义规则单独命中没有内置规则的动作`() {
        val extra = DependencyRules.toRules(listOf(DependencyRule("领红包", listOf("红包退回原账户"))))
        val hits = Effects.of("领红包", extra = extra)
        assertEquals(listOf("红包退回原账户"), hits.map { it.effect.what })
        assertNotNull(Effects.note(hits))
    }

    @Test
    fun `读屏信息页的排除词挡住自定义规则`() {
        val extra = DependencyRules.toRules(listOf(DependencyRule("退款", listOf("积分扣回"))))
        assertTrue(
            "点「退款详情」不是退款",
            Effects.of("退款详情", extra = extra).isEmpty()
        )
        assertTrue(
            "看「退款说明」也不是退款",
            Effects.of("退款说明", extra = extra).isEmpty()
        )
    }

    @Test
    fun `只读动作不触发自定义规则`() {
        val extra = DependencyRules.toRules(listOf(DependencyRule("领红包", listOf("红包退回原账户"))))
        assertTrue(Effects.of("领红包", readOnly = true, extra = extra).isEmpty())
    }

    @Test
    fun `用户写的动作词带空格也能命中按钮文案`() {
        val extra = DependencyRules.toRules(listOf(DependencyRule("卸载 微信", listOf("小程序登录态没了"))))
        assertTrue(Effects.of("卸载微信", extra = extra).any { it.effect.what == "小程序登录态没了" })
        assertTrue(Effects.of(" 卸载  微信 ", extra = extra).any { it.effect.what == "小程序登录态没了" })
    }

    @Test
    fun `自定义规则之间仍按最具体优先`() {
        val extra = DependencyRules.toRules(
            listOf(
                DependencyRule("卸载", listOf("泛泛的后果")),
                DependencyRule("卸载微信", listOf("具体的后果"))
            )
        )
        val whats = Effects.of("卸载微信", extra = extra).map { it.effect.what }
        assertTrue("具体的要出现：$whats", "具体的后果" in whats)
        assertFalse("泛泛的不能跟着混进来：$whats", "泛泛的后果" in whats)
    }

    // ---- 净化 / 序列化 / 合并 ----

    @Test
    fun `合并时保留本机动作词并补进包里新条目`() {
        val local = listOf(DependencyRule("卸载微信", listOf("本机写的后果")))
        val incoming = listOf(
            DependencyRule("卸载微信", listOf("另一台机器的后果")),
            DependencyRule("领红包", listOf("红包退回"))
        )
        val merged = DependencyRules.merge(local, incoming)
        assertEquals(2, merged.size)
        assertEquals("本机写的后果", merged[0].effects.single())
        assertEquals("领红包", merged[1].action)
    }

    @Test
    fun `净化会丢掉坏条目、去重并限制条数`() {
        val raw = ArrayList<DependencyRule>()
        raw += DependencyRule("x", listOf("太短"))
        raw += DependencyRule("卸载微信", listOf("后果A"))
        raw += DependencyRule("卸载 微信", listOf("重复"))
        raw += DependencyRule("领红包", listOf(" ", ""))
        raw += DependencyRule("清理", (1..10).map { "后果$it" })
        repeat(DependencyRules.MAX_RULES + 5) { raw += DependencyRule("动作编号$it", listOf("后果")) }
        val out = DependencyRules.sanitize(raw)
        assertEquals(DependencyRules.MAX_RULES, out.size)
        assertEquals("卸载微信", out.first().action)
        assertEquals(listOf("后果A"), out.first().effects)
    }

    @Test
    fun `解析坏 JSON 得到空表，不崩`() {
        assertNull(DependencyRules.decodeOrNull("{不是数组"))
        assertEquals(emptyList<DependencyRule>(), DependencyRules.decode("{不是数组"))
        assertEquals(emptyList<DependencyRule>(), DependencyRules.decode(null))
        assertEquals(emptyList<DependencyRule>(), DependencyRules.decode("   "))
        assertNotNull(DependencyRules.decodeOrNull("[]"))
    }

    @Test
    fun `编码再解码保持规则`() {
        val rules = listOf(DependencyRule("卸载微信", listOf("小程序登录态没了", "聊天文件打不开")))
        val text = DependencyRules.encode(rules)
        assertEquals(rules, DependencyRules.decode(text))
    }

    // ---- 落盘 ----

    private fun tempFile(): File {
        val dir = Files.createTempDirectory("dep-rules-").toFile()
        dir.deleteOnExit()
        return File(dir, "effects/dependencies.json")
    }

    @Test
    fun `落盘后重开还在，被拒的不写盘`() {
        val file = tempFile()
        val book = DependencyBook(file)
        assertTrue(book.add("卸载微信", "小程序登录态没了\n聊天文件打不开") is DependencyRules.AddResult.Ok)
        val reloaded = DependencyBook(file)
        assertEquals(1, reloaded.rules().size)
        assertEquals(listOf("小程序登录态没了", "聊天文件打不开"), reloaded.rules().single().effects)

        val rejected = book.add("卸载微信", "换一条后果")
        assertTrue(rejected is DependencyRules.AddResult.Rejected)
        assertTrue(book.add("x", "太短") is DependencyRules.AddResult.Rejected)
        assertEquals("被拒的不改表也不落盘", 1, DependencyBook(file).rules().size)
        assertEquals("原后果保持不动", listOf("小程序登录态没了", "聊天文件打不开"), book.rules().single().effects)
    }

    @Test
    fun `删除与合并都会落盘`() {
        val file = tempFile()
        val book = DependencyBook(file)
        book.add("领红包", "红包退回")
        book.add("卸载微信", "小程序登录态没了")
        assertTrue(book.remove("领红包"))
        assertFalse("删不存在返回 false", book.remove("领红包"))
        assertEquals(1, DependencyBook(file).rules().size)

        val added = book.mergeAll(
            listOf(
                DependencyRule("卸载微信", listOf("另一台的后果")),
                DependencyRule("退这张票", listOf("手续费不退"))
            )
        )
        assertEquals("只算补进来的新动作词", 1, added)
        val after = DependencyBook(file).rules()
        assertEquals(2, after.size)
        assertEquals("本机那条不被包里顶掉", "小程序登录态没了", after.first { it.action == "卸载微信" }.effects.single())
    }

    @Test
    fun `主文件损坏时回退备份`() {
        val file = tempFile()
        val book = DependencyBook(file)
        book.add("卸载微信", "第一条后果")
        book.add("领红包", "第二条后果")
        file.writeText("{坏掉的主文件")
        val reloaded = DependencyBook(file)
        assertTrue(
            "坏了要读上一版 .bak，不能当空表把用户规则全丢了",
            reloaded.rules().any { it.action == "卸载微信" }
        )
    }

    @Test
    fun `清空后重开为空`() {
        val file = tempFile()
        val book = DependencyBook(file)
        book.add("卸载微信", "小程序登录态没了")
        assertTrue(book.clear())
        assertFalse("空表再清返回 false", book.clear())
        assertEquals(emptyList<DependencyRule>(), DependencyBook(file).rules())
    }
}
