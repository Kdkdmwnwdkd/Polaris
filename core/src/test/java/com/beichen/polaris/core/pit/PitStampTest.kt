package com.beichen.polaris.core.pit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坑图的结构指纹（§11.21.8 最后一格：单 Activity 的页面特征）。
 *
 * 这些断言守的是「同一屏算不算同一屏」——坏法全是安静的：
 *  - 把滚动/列表位置算成换屏 → 同一位置永远攒不到 3 次，预警不响；
 *  - 地标门槛太低 → 两屏并成一个坑，预警指错地方；
 *  - 节点顺序进哈希 → 无障碍遍历顺序抖动就换指纹。
 */
class PitStampTest {

    private fun tree(vararg ids: String): String =
        ids.joinToString(prefix = "[", postfix = "]") { """{"text":"x","id":"$it"}""" }

    @Test
    fun `同一屏两次算出的指纹相同，形态是 s 冒号八位小写十六进制`() {
        val a = PitStamp.of(tree("btn_home", "btn_pay", "tv_title"))
        val b = PitStamp.of(tree("btn_home", "btn_pay", "tv_title"))
        assertEquals(a, b)
        assertTrue("形态不对：$a", PitStamp.isStamp(a))
        assertEquals("长度固定", PitStamp.MAX_STAMP, a.length)
        assertTrue("空屏不能发指纹", a.isNotEmpty())
    }

    @Test
    fun `节点顺序不影响指纹`() {
        val a = PitStamp.of(tree("btn_home", "btn_pay", "tv_title"))
        val b = PitStamp.of(tree("tv_title", "btn_home", "btn_pay"))
        assertEquals("排序是为了让列表插入/遍历抖动不换屏", a, b)
    }

    @Test
    fun `数字归一：列表项位置和数量变化不换屏`() {
        val a = PitStamp.of(tree("msg_item_3", "btn_send", "tab_0"))
        val b = PitStamp.of(tree("msg_item_9", "btn_send", "tab_1"))
        assertEquals("数字不抹的话滚一下列表就是另一屏", a, b)
    }

    @Test
    fun `全数字的 id 不当地标`() {
        assertEquals("整个 id 就是个数，认不出是什么控件", "", PitStamp.of(tree("1", "2", "3")))
        assertEquals("抹完只剩星号同理", "", PitStamp.of(tree("12", "34", "56")))
        // 关键边界：两个真实地标 + 一个纯数字 id。数字若当地标就凑够 3 个发指纹，
        // 等于虚构出第三个地标，把不同表单并成一屏。
        assertEquals("纯数字不能凑第三个地标", "", PitStamp.of(tree("btn_a", "btn_b", "123")))
    }

    @Test
    fun `至少三个不同地标才发指纹，两个宁可退回 Activity 级`() {
        assertEquals("两个地标不可靠", "", PitStamp.of(tree("btn_a", "btn_b")))
        assertTrue("三个就够", PitStamp.of(tree("btn_a", "btn_b", "btn_c")).isNotEmpty())
    }

    @Test
    fun `重复 id 只算一个地标`() {
        assertEquals(
            "同一个 id 出现五次还是一个地标",
            "",
            PitStamp.of(tree("btn_a", "btn_a", "btn_a", "btn_a", "btn_a"))
        )
    }

    @Test
    fun `两屏有不同的地标集合就不同指纹`() {
        val home = PitStamp.of(tree("home_title", "home_btn", "home_tab"))
        val pay = PitStamp.of(tree("pay_amount", "pay_confirm", "pay_cancel"))
        assertNotEquals("首页与支付页必须分开", home, pay)
    }

    @Test
    fun `空串、空数组、畸形 JSON 一律返回空串而不是抛异常`() {
        assertEquals("", PitStamp.of(""))
        assertEquals("", PitStamp.of("[]"))
        assertEquals("", PitStamp.of("{"))
        assertEquals("", PitStamp.of("null"))
        assertEquals("", PitStamp.of("[1,2,3]"))
        assertEquals("", PitStamp.of("""[{"text":"no id"}]"""))
    }

    @Test
    fun `没有 id、空 id、非字符串 id 的节点被跳过`() {
        val json = """[{"text":"a"},{"id":""},{"id":123},{"id":"btn_a"},{"id":"btn_b"},{"id":"btn_c"}]"""
        assertEquals("只认三个字符串地标", PitStamp.of(tree("btn_a", "btn_b", "btn_c")), PitStamp.of(json))
    }

    @Test
    fun `紧凑格式（缺 desc 与 clickable 等键、带 ref）与旧版九键算出同一个指纹`() {
        // P1-3 起 ui_tree 省略空串与 false。指纹只认 id，但节点形状变了——这条钉住
        // 「同一屏换编码后仍是同一个坑」，别因为换了线格式就整屏失忆。
        val compact = """[{"ref":"@1","id":"btn_a","bounds":"1,2,3,4"},{"ref":"@2","text":"x","id":"btn_b"},{"ref":"@3","id":"btn_c","clickable":true}]"""
        assertEquals("紧凑与旧版算同一个指纹", PitStamp.of(tree("btn_a", "btn_b", "btn_c")), PitStamp.of(compact))
    }

    @Test
    fun `带包名前缀的 resource id 与短 id 算出同一个指纹`() {
        val short = PitStamp.of(tree("btn_a", "btn_b", "btn_c"))
        val full = PitStamp.of(tree("com.x:id/btn_a", "com.x:id/btn_b", "com.x:id/btn_c"))
        assertEquals("真树给短名、调试通道可能给全名", short, full)
    }

    @Test
    fun `超长 id 与带空白的 id 被当成脏值忽略`() {
        val clean = PitStamp.of(tree("btn_a", "btn_b", "btn_c"))
        val dirty = tree("btn_a", "btn_b", "btn_c", "x".repeat(PitStamp.MAX_ID + 1), "btn d")
        assertEquals(clean, PitStamp.of(dirty))
    }

    @Test
    fun `of 与 ofIds 同一口径，空列表没有指纹`() {
        assertEquals("", PitStamp.ofIds(emptyList()))
        val ids = listOf("btn_a", "btn_b", "btn_c")
        assertEquals(PitStamp.ofIds(ids), PitStamp.of(tree(*ids.toTypedArray())))
    }

    @Test
    fun `连续数字一起抹成一个星号`() {
        val a = PitStamp.of(tree("coupon_12_3", "btn_pay", "tv_title"))
        val b = PitStamp.of(tree("coupon_99_1", "btn_pay", "tv_title"))
        assertEquals("coupon 编号不应让同屏换指纹", a, b)
    }

    @Test
    fun `isStamp 只认小写八位的合法形态`() {
        assertTrue(PitStamp.isStamp("s:1a2b3c4d"))
        assertTrue(PitStamp.isStamp("s:00000000"))
        assertFalse("大写不接受", PitStamp.isStamp("s:1A2B3C4D"))
        assertFalse("少一位", PitStamp.isStamp("s:1a2b3c4"))
        assertFalse("多一位", PitStamp.isStamp("s:1a2b3c4d0"))
        assertFalse("没有前缀", PitStamp.isStamp("1a2b3c4d"))
        assertFalse("页面段", PitStamp.isStamp("a:Pay"))
        assertFalse("空串", PitStamp.isStamp(""))
    }

    @Test
    fun `大写地标名保留区分，不被压平`() {
        val a = PitStamp.of(tree("Btn_A", "Btn_B", "Btn_C"))
        val b = PitStamp.of(tree("btn_a", "btn_b", "btn_c"))
        assertNotEquals("大小写不同是不同布局 id", a, b)
    }
}
