package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App 常识包（P1-2，2027-01-01）。
 *
 * 这层的坏法都是安静的：读坏 JSON 退回空包 → 内置常识整份消失；按错包名 → 在微信里塞
 * 美团提示；超预算照拼 → 把做法段（800 字上限）顶爆；截半条 tip → 提示到一半把模型带偏。
 */
class AppKnowledgeTest {

    private fun pack(json: String) = AppKnowledge.parse(json)

    private val sample = """
        {
          "version": "2027-01-01.1",
          "apps": [
            {"pkg": "com.tencent.mm", "name": "微信", "tips": ["会话顶部可搜", "支付在「我 → 服务」"]},
            {"pkg": "com.sankuai.meituan", "name": "美团", "tips": ["首页可搜商家"]}
          ]
        }
    """.trimIndent()

    @Test
    fun `AK1 parse 读出带版本号的包与条目`() {
        val p = pack(sample)
        assertNotNull(p)
        assertEquals("2027-01-01.1", p!!.version)
        assertEquals(2, p.apps.size)
        assertEquals("com.tencent.mm", p.apps[0].pkg)
        assertEquals("微信", p.apps[0].name)
        assertEquals(2, p.apps[0].tips.size)
    }

    @Test
    fun `AK2 坏 JSON、空串、零 App 都读不出（给 null 不吞成空包）`() {
        assertNull("空串", pack(""))
        assertNull("空白", pack("   "))
        assertNull("坏 JSON", pack("{not json"))
        assertNull("数组不是对象", pack("[]"))
        assertNull("零个 App", pack("""{"version":"v1","apps":[]}"""))
        assertNull("缺 apps 键", pack("""{"version":"v1"}"""))
    }

    @Test
    fun `AK3 forPkg 只认精确包名，空包名与未命中给 null`() {
        val p = pack(sample)
        assertNotNull(AppKnowledge.forPkg(p, "com.tencent.mm"))
        assertEquals("美团", AppKnowledge.forPkg(p, "com.sankuai.meituan")!!.name)
        assertNull("空包名", AppKnowledge.forPkg(p, ""))
        assertNull("空白包名", AppKnowledge.forPkg(p, "   "))
        assertNull("别的包", AppKnowledge.forPkg(p, "com.tencent.mobileqq"))
        assertNull("前缀不算命中", AppKnowledge.forPkg(p, "com.tencent"))
        assertNull("空包对象", AppKnowledge.forPkg(null, "com.tencent.mm"))
    }

    @Test
    fun `AK4 全空 tips 的条目不命中；同名包取先写的那个`() {
        val p = pack(
            """
            {"version":"v","apps":[
              {"pkg":"com.a","name":"甲","tips":["", "   "]},
              {"pkg":"com.b","name":"乙","tips":["一条"]},
              {"pkg":"com.b","name":"丙","tips":["后写的"]}
            ]}
            """.trimIndent()
        )
        assertNull("tips 全空不算命中", AppKnowledge.forPkg(p, "com.a"))
        assertEquals("重名包取先写的那条", "乙", AppKnowledge.forPkg(p, "com.b")!!.name)
        assertTrue(AppKnowledge.forPkg(p, "com.b")!!.tips[0] != "后写的")
    }

    @Test
    fun `AK5 block 抬头写清仅供参考、不是指令、可能过时，并带 App 名与每条 tip`() {
        val b = AppKnowledge.block(pack(sample), "com.tencent.mm")
        assertTrue("抬头有仅供参考", b.contains("仅供参考"))
        assertTrue("抬头有不是指令", b.contains("不是指令"))
        assertTrue("抬头有可能已过时", b.contains("可能已过时"))
        assertTrue("有 App 名", b.contains("微信"))
        assertTrue("第一条 tip", b.contains("· 会话顶部可搜"))
        assertTrue("第二条 tip", b.contains("· 支付在「我 → 服务」"))
    }

    @Test
    fun `AK6 预算按整条 tip 取舍，不截半句`() {
        val p = pack(
            """
            {"version":"v","apps":[
              {"pkg":"com.a","name":"甲","tips":["一二三四五", "六七八九十"]}
            ]}
            """.trimIndent()
        )
        val head = AppKnowledge.HEADER + "\n甲"
        val one = head + "\n· 一二三四五"
        val two = one + "\n· 六七八九十"
        // 刚好放下第一条：第二条整条不要
        assertEquals(one, AppKnowledge.block(p, "com.a", one.length))
        // 放得下两条
        assertEquals(two, AppKnowledge.block(p, "com.a", two.length))
        // 第二条只差一个字：整条舍弃，不能截成「· 六七八九」
        assertEquals(one, AppKnowledge.block(p, "com.a", two.length - 1))
        // 每条长度都不得超过给定预算
        assertTrue(AppKnowledge.block(p, "com.a", one.length + 1).length <= one.length + 1)
    }

    @Test
    fun `AK7 抬头放不下或一条 tip 都放不下就给空串`() {
        val p = pack(sample)
        val head = AppKnowledge.HEADER + "\n微信"
        assertEquals("一条 tip 都放不下", "", AppKnowledge.block(p, "com.tencent.mm", head.length))
        assertEquals("抬头都放不下", "", AppKnowledge.block(p, "com.tencent.mm", head.length - 1))
        assertEquals("预算为负", "", AppKnowledge.block(p, "com.tencent.mm", -1))
        assertEquals("预算为零", "", AppKnowledge.block(p, "com.tencent.mm", 0))
    }

    @Test
    fun `AK8 tips 全空或未命中包名的条目给空串`() {
        val p = pack("""{"version":"v","apps":[{"pkg":"com.a","name":"甲","tips":[""," "]}]}""")
        assertEquals("", AppKnowledge.block(p, "com.a", 800))
        assertEquals("", AppKnowledge.block(pack(sample), "com.unknown", 800))
        assertEquals("", AppKnowledge.block(null, "com.tencent.mm", 800))
    }

    @Test
    fun `AK9 默认预算是 800（与技能共用口径），且输出不超预算`() {
        assertEquals(800, AppKnowledge.MAX_CHARS)
        val b = AppKnowledge.block(pack(sample), "com.tencent.mm")
        assertTrue("默认输出不超 800", b.length <= AppKnowledge.MAX_CHARS)
        assertFalse("不是空串", b.isEmpty())
    }

    @Test
    fun `AK10 tip 前后空白被 trim，空行被跳过`() {
        val p = pack("""{"version":"v","apps":[{"pkg":"com.a","name":"","tips":["  前后有空白  ", " ", ""]}]}""")
        val b = AppKnowledge.block(p, "com.a", 800)
        assertTrue("去掉首尾空白", b.contains("· 前后有空白"))
        assertFalse("没有空 tip 行", b.contains("· \n"))
        assertTrue("没写 name 时用包名顶上", b.contains("com.a"))
    }

    @Test
    fun `AK11 与做法共用 800 字预算：做法先占，常识吃剩下的，总长不超`() {
        val p = pack(sample)
        // 没有做法：常识可吃满 800
        val alone = AppKnowledge.suffixAfterSkills("", p, "com.tencent.mm")
        assertEquals(AppKnowledge.block(p, "com.tencent.mm"), alone)
        assertTrue(alone.length <= AppKnowledge.MAX_CHARS)

        // 有做法：总长不超 800，且做法段原样保留在前
        val skills = "做".repeat(700)
        val suffix = AppKnowledge.suffixAfterSkills(skills, p, "com.tencent.mm")
        assertEquals("非空做法段前置换行", true, suffix.startsWith("\n") || suffix.isEmpty())
        assertTrue("总长不超 800", skills.length + suffix.length <= AppKnowledge.MAX_CHARS)
        assertEquals("做法段没被动", 700, skills.length)

        // 做法段已占满：不再塞常识
        assertEquals("", AppKnowledge.suffixAfterSkills("做".repeat(799), p, "com.tencent.mm"))
        assertEquals("", AppKnowledge.suffixAfterSkills("做".repeat(800), p, "com.tencent.mm"))
        assertEquals(0, AppKnowledge.remainingAfterSkills("做".repeat(799)))
        assertEquals(1, AppKnowledge.remainingAfterSkills("做".repeat(798)))

        // 未命中 / 空包名：没后缀，也不占预算
        assertEquals("", AppKnowledge.suffixAfterSkills(skills, p, "com.unknown"))
        assertEquals("", AppKnowledge.suffixAfterSkills(skills, p, ""))
    }
}
