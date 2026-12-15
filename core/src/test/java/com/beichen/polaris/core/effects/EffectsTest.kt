package com.beichen.polaris.core.effects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后果预演（[Effects]）。
 *
 * 这些断言守两件事，第二件比第一件重要：
 *
 * 1. 查得对：该报的报全，不该报的不报。
 * 2. **表不会烂成死规则**：每条规则都有一句独立的人话例句能命中它。规则词写偏一个
 *    字，功能就整体失效，而页面上看不出来——这种坏法只能靠结构判据挡。
 *
 * 例句表刻意不复用规则里的词（不拼 `anyOf + with`）：拼出来的句子永远能命中，
 * 等于拿实现当答案。这里是人工写的、像用户会说/界面上会印的话。
 */
class EffectsTest {

    /** 规则 id → 一句自然例句。新增规则不写例句，`每条规则都有例句` 会红。 */
    private val fixtures = mapOf(
        "uninstall" to "把这个应用卸载掉",
        "logout" to "退出登录",
        "delete_account" to "注销账号",
        "clear_data" to "清除应用数据",
        "clear_cache" to "清理缓存",
        "refund" to "申请退款",
        "cancel_order" to "取消订单",
        "revoke_permission" to "关闭通知权限",
        "unbind" to "解除绑定"
    )

    /** App 专属规则：键是 `id@包名`。新增一条专属规则不写例句也会红。 */
    private val appFixtures = mapOf(
        "uninstall@com.tencent.mm" to "卸载微信",
        "clear_data@com.tencent.mm" to "清除数据"
    )

    private fun rulesOf(action: String) =
        Effects.of(action).map { it.rule }.toSet()

    private fun whatsOf(action: String) =
        Effects.of(action).map { it.effect.what }

    private fun whatsOfPkg(action: String, pkg: String) =
        Effects.of(action, pkg = pkg).map { it.effect.what }

    // ---- 结构：表不能有死规则 ------------------------------------------------

    @Test
    fun `每条规则都有例句，且例句表没有多余条目`() {
        val ids = Effects.RULES.filter { it.app == null }.map { it.id }.toSet()
        assertEquals("规则与例句必须一一对应；新增规则请补一句人话", ids, fixtures.keys)
        val appKeys = Effects.RULES.filter { it.app != null }.map { "${it.id}@${it.app}" }.toSet()
        assertEquals("App 专属规则也要补例句", appKeys, appFixtures.keys)
        assertEquals(
            "(app,id) 不能重复：同 App 同 id 写两条，有一条永远不会生效",
            Effects.RULES.size,
            Effects.RULES.map { it.id to it.app }.toSet().size
        )
    }

    @Test
    fun `每条规则都能被自己的例句命中`() {
        fixtures.forEach { (id, sentence) ->
            assertTrue("规则 $id 的例句「$sentence」没命中，这条规则是死的", id in rulesOf(sentence))
        }
    }

    @Test
    fun `每条 App 专属规则都能在对应 App 下被自己的例句命中`() {
        appFixtures.forEach { (key, sentence) ->
            val parts = key.split("@")
            val id = parts[0]
            val app = parts[1]
            assertTrue(
                "App 规则 $key 的例句没命中",
                id in Effects.of(sentence, pkg = app).map { it.rule }.toSet()
            )
        }
    }

    // ---- 卸载 --------------------------------------------------------------

    @Test
    fun `卸载应用：四类连带影响一次报全`() {
        val whats = whatsOf("卸载微信")
        assertTrue("要报登录态", whats.any { "登录态失效" in it })
        assertTrue("要报草稿", whats.any { "本地草稿丢失" in it })
        assertTrue("要报小组件", whats.any { "桌面小组件消失" in it })
        assertEquals("四条都要，不能只报第一条", 4, whats.size)
    }

    @Test
    fun `词序与空格不影响：把 App 卸载了`() {
        assertTrue("uninstall" in rulesOf("把 App 卸载了"))
    }

    @Test
    fun `大小写不影响：卸载 APP`() {
        assertTrue("uninstall" in rulesOf("卸载 APP"))
    }

    @Test
    fun `搜索卸载教程不是卸载——对象词不满足`() {
        assertEquals("「卸载教程」没有对象，不该报", emptySet<String>(), rulesOf("搜索卸载教程"))
    }

    @Test
    fun `查看卸载记录不算动作——排除词生效`() {
        assertEquals(emptySet<String>(), rulesOf("查看卸载记录"))
    }

    // ---- 清缓存 vs 清数据：最具体优先 ---------------------------------------

    @Test
    fun `清空聊天记录不该报成清缓存`() {
        assertEquals("「聊天记录」不是缓存", emptySet<String>(), rulesOf("清空聊天记录"))
    }

    @Test
    fun `清理缓存命中缓存规则，不命中清数据`() {
        val rules = rulesOf("清理缓存")
        assertTrue("clear_cache" in rules)
        assertFalse("不能顺手报成清数据", "clear_data" in rules)
    }

    @Test
    fun `清除应用数据命中清数据，不命中清缓存`() {
        val rules = rulesOf("清除应用数据")
        assertTrue("clear_data" in rules)
        assertFalse("clear_cache" in rules)
    }

    // ---- 退款：三条并存，且不误报 -------------------------------------------

    @Test
    fun `申请退款：运费险、优惠券、积分三样都要说`() {
        val whats = whatsOf("申请退款")
        assertTrue("运费险", whats.any { "运费险" in it })
        assertTrue("优惠券", whats.any { "优惠券" in it })
        assertTrue("积分", whats.any { "积分" in it })
        assertEquals(3, whats.size)
    }

    @Test
    fun `确认退款同样算——按钮文案不是「申请」`() {
        assertEquals(setOf("refund"), rulesOf("确认退款"))
    }

    @Test
    fun `退款详情不是退款——点开看规则没有后果`() {
        assertEquals(emptySet<String>(), rulesOf("退款详情"))
    }

    @Test
    fun `退款政策说明也不是退款`() {
        assertEquals(emptySet<String>(), rulesOf("退款政策说明"))
    }

    // ---- 账号：注销比退出重，两条不互相污染 ---------------------------------

    @Test
    fun `注销账号只报账号，不报退出登录`() {
        val rules = rulesOf("注销账号")
        assertTrue("delete_account" in rules)
        assertFalse("注销不说成退出", "logout" in rules)
    }

    @Test
    fun `退出登录只报会话，不报注销`() {
        val rules = rulesOf("退出登录")
        assertTrue("logout" in rules)
        assertFalse("退出不说成注销", "delete_account" in rules)
    }

    // ---- 权限与绑定 ---------------------------------------------------------

    @Test
    fun `关闭通知权限：说清会影响别的 App`() {
        val whats = whatsOf("关闭通知权限")
        assertTrue("要说别的 App 一起失效", whats.any { it.contains("其他依赖这项权限") })
    }

    @Test
    fun `取消订单：优惠券与运费险都在`() {
        val whats = whatsOf("取消订单")
        assertTrue(whats.any { it.contains("优惠券") })
        assertTrue(whats.any { it.contains("运费险") })
    }

    // ---- 边界：不该查的时候不查 ---------------------------------------------

    @Test
    fun `空文案什么都不报`() {
        assertEquals(emptyList<Effects.Hit>(), Effects.of(""))
        assertEquals(emptyList<Effects.Hit>(), Effects.of("   "))
    }

    @Test
    fun `只读调用不查后果——搜索框里打退款没有后果`() {
        assertEquals(
            "只读动作没有外部效果",
            emptyList<Effects.Hit>(),
            Effects.of("申请退款", readOnly = true)
        )
    }

    @Test
    fun `同一次命中里没有重复的后果`() {
        val whats = whatsOf("申请退款")
        assertEquals("同一个后果不能出现两次", whats.size, whats.toSet().size)
    }

    // ---- 文案 --------------------------------------------------------------

    @Test
    fun `没有后果时不产生空提示行`() {
        assertNull(Effects.note(emptyList()))
    }

    @Test
    fun `提示语是预演不是事后报告：不带「已」`() {
        val note = Effects.note(Effects.of("申请退款"))!!
        assertTrue("要以「还会顺带」开头", note.startsWith("还会顺带："))
        assertFalse("执行前不能说「已」", note.contains("已"))
    }

    @Test
    fun `提示按 会坏 会花 会丢 排序`() {
        // 卸载规则的原始顺序是 登录态(BREAKS) / 草稿(LOSES) / 小组件(BREAKS) / 离线(LOSES)。
        // 不排序时「小组件」会排在「草稿」后面；排序后两条 BREAKS 必须挨在一起在前。
        val note = Effects.note(Effects.of("把这个应用卸载掉"))!!
        val breaks = note.indexOf("登录态失效")
        val widget = note.indexOf("桌面小组件消失")
        val draft = note.indexOf("本地草稿丢失")
        assertTrue("会坏的都排在前面", widget in 0 until draft)
        assertTrue("会坏的按规则内顺序", breaks in 0 until widget)
    }

    @Test
    fun `中英混写与空格照样认：清除 App 数据`() {
        assertEquals(setOf("clear_data"), rulesOf("清除 App 数据"))
    }

    @Test
    fun `一句话里出现两条规则时，只报最具体的那条`() {
        // 「清除应用数据」(6) 比「清除缓存」(4) 具体：用户点的是清数据，缓存只是顺带提到。
        val rules = rulesOf("清除应用数据并清除缓存")
        assertEquals("只报最具体的一条", setOf("clear_data"), rules)
    }

    // ---- App 专属规则（§11.21.4 ②）：同名动作不共用一条规则 -------------------

    @Test
    fun `微信卸载多报本机聊天记录，别的 App 不报`() {
        val wechat = whatsOfPkg("卸载微信", "com.tencent.mm")
        assertTrue("微信要报聊天记录", wechat.any { "聊天记录" in it })
        assertEquals("通用四样 + 聊天记录", 5, wechat.size)
        val taobao = whatsOfPkg("卸载微信", "com.taobao.taobao")
        assertFalse("别的 App 不该跟着报聊天记录", taobao.any { "聊天记录" in it })
        assertEquals("别的 App 仍是通用四样", 4, taobao.size)
    }

    @Test
    fun `拿不到包名或脏包名都退回通用规则`() {
        listOf("", "   ", "com.tencent.mm/a:Pay", "com tencent mm", "a." + "b".repeat(128)).forEach { pkg ->
            val whats = whatsOfPkg("卸载微信", pkg)
            assertEquals("包名「$pkg」应退回通用", 4, whats.size)
            assertFalse("不套微信规则", whats.any { "聊天记录" in it })
        }
    }

    @Test
    fun `同 id 的 App 规则顶掉通用那条而不是并存`() {
        val rules = Effects.activeRules(Effects.RULES, "com.tencent.mm")
        val uninstall = rules.filter { it.id == "uninstall" }
        assertEquals("同 id 只能留一条", 1, uninstall.size)
        assertEquals("留下的是微信专属那条", "com.tencent.mm", uninstall.single().app)
        assertEquals("生效列表里 id 不重复", rules.size, rules.map { it.id }.toSet().size)
    }

    @Test
    fun `两个 App 都叫退款不共用一条规则`() {
        val table = listOf(
            Effects.Rule(
                id = "refund", app = "com.a", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("A 的运费险用掉", Effects.Kind.SPENDS))
            ),
            Effects.Rule(
                id = "refund", app = "com.b", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("B 的红包不退", Effects.Kind.LOSES))
            )
        )
        assertEquals(
            "com.a 只用 A 的规则",
            listOf("A 的运费险用掉"),
            Effects.hitsOf("申请退款", false, "com.a", table).map { it.effect.what }
        )
        assertEquals(
            "com.b 只用 B 的规则",
            listOf("B 的红包不退"),
            Effects.hitsOf("申请退款", false, "com.b", table).map { it.effect.what }
        )
        assertEquals(
            "没有通用兜底时拿不到包名就不报",
            emptyList<String>(),
            Effects.hitsOf("申请退款", false, "", table).map { it.effect.what }
        )
    }

    @Test
    fun `App 没有专属规则时按 App 回退通用`() {
        val table = listOf(
            Effects.Rule(
                id = "refund", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("通用运费险用掉", Effects.Kind.SPENDS))
            ),
            Effects.Rule(
                id = "refund", app = "com.a", anyOf = listOf("退款"),
                effects = listOf(Effects.Effect("A 的红包不退", Effects.Kind.LOSES))
            )
        )
        assertEquals(
            "com.b 没专属 → 通用",
            listOf("通用运费险用掉"),
            Effects.hitsOf("申请退款", false, "com.b", table).map { it.effect.what }
        )
        assertEquals(
            "com.a 有专属 → 顶掉通用",
            listOf("A 的红包不退"),
            Effects.hitsOf("申请退款", false, "com.a", table).map { it.effect.what }
        )
    }

    @Test
    fun `包名形状校验与坑图同一口径`() {
        assertEquals("com.tencent.mm", Effects.appOf(" com.tencent.mm "))
        assertEquals("", Effects.appOf(""))
        assertEquals("", Effects.appOf("android"))
        assertEquals("", Effects.appOf("com/x"))
        assertEquals("", Effects.appOf("com.tencent.mm/a:Pay"))
        assertEquals("", Effects.appOf("a." + "b".repeat(128)))
    }
}
