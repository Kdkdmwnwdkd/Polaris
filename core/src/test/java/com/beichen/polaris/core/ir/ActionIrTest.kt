package com.beichen.polaris.core.ir

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Action IR 纯口径（§11.19.1）。
 *
 * 每条都对应一种「安静地坏掉」的错法：
 * - 解析器把坏 JSON 吞成空列表：界面读不到与界面为空被当成同一件事；
 * - 匹配不做归一化：全角/换行/附带字对不上，永远「未找到」；
 * - 多命中随便取第一个：多个「确认」时点错对象；
 * - 把「页面变了」当「点对了」：Change 被说成 Verified；
 * - fill 只认 text 不认 editable：空输入框（text 为空）永远匹配不上。
 */
class ActionIrTest {

    private fun screen(vararg nodes: IrNode) = IrScreen(nodes.toList())

    @Test
    fun `解析：合法数组给出节点，坏 JSON 与非数组返回 null`() {
        val raw = """
            [
              {"text":"订单 20261127001","desc":"","id":"order_item","cls":"TextView",
               "bounds":"40,200,1080,300","clickable":true,"scrollable":false,"editable":false,"checked":false},
              {"text":"","desc":"收件人","id":"et_name","cls":"EditText",
               "bounds":"40,400,1080,480","clickable":true,"scrollable":false,"editable":true,"checked":false}
            ]
        """.trimIndent()
        val s = IrScreen.parse(raw)
        assertNotNull("合法数组必须解析成功", s)
        assertEquals(2, s!!.nodes.size)
        assertEquals("订单 20261127001", s.nodes[0].text)
        assertTrue(s.nodes[0].clickable)
        assertEquals("收件人", s.nodes[1].desc)
        assertTrue(s.nodes[1].editable)

        assertNull("非数组不是屏", IrScreen.parse("{\"text\":\"x\"}"))
        assertNull("坏 JSON 不是空屏", IrScreen.parse("not json"))
        val empty = IrScreen.parse("[]")
        assertNotNull("空数组是合法的空屏", empty)
        assertTrue(empty!!.isEmpty())
    }

    @Test
    fun `解析：ui_tree 紧凑格式（省略空串与 false、带 ref）也读得动`() {
        // P1-3 起 ui_tree 不再写空 desc/id、不再写 false 的 flag，并给每条加 ref。
        // 这里钉住「省略 = 默认值」：解析器必须照旧给出空串与 false，而不是当成脏数据。
        val compact = """[{"ref":"@1","text":"确认支付","cls":"Button","bounds":"40,900,1040,980","clickable":true},{"ref":"@2","id":"et_name","editable":true,"bounds":"40,400,1080,480"}]"""
        val s = IrScreen.parse(compact)
        assertNotNull("紧凑格式必须解析成功", s)
        assertEquals(2, s!!.nodes.size)
        assertEquals("确认支付", s.nodes[0].text)
        assertTrue("有 clickable:true 才算可点", s.nodes[0].clickable)
        assertEquals("缺 desc 按空串", "", s.nodes[0].desc)
        assertEquals("缺 id 按空串", "", s.nodes[0].id)
        assertEquals("et_name", s.nodes[1].id)
        assertTrue("editable:true 要读出来", s.nodes[1].editable)
        assertTrue("缺 clickable 按不可点", !s.nodes[1].clickable)
    }

    @Test
    fun `回放文本：三种动作都说人话，且不含坐标`() {
        assertEquals("选中【订单 20261127001】", IrAction.Select("订单 20261127001").describe())
        assertEquals("在【收件人】填【张三】", IrAction.Fill("收件人", "张三").describe())
        assertEquals("提交【确认退款】", IrAction.Commit("确认退款").describe())
        assertTrue("回放不能出现坐标数字", !IrAction.Select("订单 20261127001").describe().contains("540"))
    }

    @Test
    fun `中心点：合法 bounds 给中心，非法给 null`() {
        assertEquals(560 to 250, IrNode(0, bounds = "40,200,1080,300").center)
        assertNull("缺字段", IrNode(0, bounds = "1,2,3").center)
        assertNull("零宽", IrNode(0, bounds = "10,10,10,20").center)
        assertNull("空 bounds", IrNode(0).center)
    }

    @Test
    fun `select 匹配：归一化精确优先，其次包含、前缀、id`() {
        val s = screen(
            IrNode(0, text = "订单 20261127002", clickable = true),
            IrNode(1, text = "订单 20261127001\n未发货", clickable = true),
            IrNode(2, text = "订单", clickable = true),
        )
        val hit = IrResolver.resolve(s, IrAction.Select("订单 20261127001 未发货")) as IrOutcome.Hit
        assertEquals("归一化去空白后应精确命中原节点", 1, hit.node.index)
        assertEquals("text-exact", hit.via)

        val prefix = IrResolver.resolve(screen(IrNode(0, text = "订单", clickable = true)), IrAction.Select("订单 20261127001")) as IrOutcome.Hit
        assertEquals("前缀匹配要能兜住", "text-prefix", prefix.via)

        val byId = IrResolver.resolve(
            screen(IrNode(0, id = "btn_confirm_pay", clickable = true)),
            IrAction.Commit("btn_confirm_pay")
        ) as IrOutcome.Hit
        assertEquals("id-exact", byId.via)
    }

    @Test
    fun `select 未命中：不硬选，给出候选`() {
        val s = screen(
            IrNode(0, text = "订单 20261127001", clickable = true),
            IrNode(1, text = "订单 20261127002", clickable = true),
        )
        val miss = IrResolver.resolve(s, IrAction.Select("订单 20261127999")) as IrOutcome.Miss
        assertTrue("要给出候选让人自己挑", miss.candidates.isNotEmpty())
        assertTrue(miss.candidates.any { "订单" in it })
    }

    @Test
    fun `多命中取更短标签，不跨词合并`() {
        // 两个节点都「包含」同一个 query（同等级），才轮得到「短者优先」这一层。
        val s = screen(
            IrNode(0, text = "确认订单并支付", clickable = true),
            IrNode(1, text = "确认订单吧", clickable = true),
        )
        val hit = IrResolver.resolve(s, IrAction.Commit("确认订单")) as IrOutcome.Hit
        assertEquals("同等级时短标签优先", 1, hit.node.index)

        // 「付款」与「支付」不互认：合并会把「查看付款记录」当成「确认支付」
        val s2 = screen(IrNode(0, text = "查看付款记录", clickable = true))
        assertTrue(
            "不做同义词合并",
            IrResolver.resolve(s2, IrAction.Commit("确认支付")) is IrOutcome.Miss
        )
    }

    @Test
    fun `fill 匹配：可编辑节点优先，只有一个可编辑时直接用它，空 text 靠 desc 也能命中`() {
        val s = screen(
            IrNode(0, text = "收件人", desc = "", clickable = false),
            IrNode(1, text = "", desc = "收件人（必填）", id = "et_name", editable = true, clickable = true),
        )
        val hit = IrResolver.resolve(s, IrAction.Fill("收件人", "张三")) as IrOutcome.Hit
        assertEquals("应命中可编辑节点而不是 label", 1, hit.node.index)
        assertEquals("editable", hit.via)

        val sole = screen(
            IrNode(0, text = "搜索", editable = true, clickable = true),
        )
        val hit2 = IrResolver.resolve(sole, IrAction.Fill("输入关键词", "天气")) as IrOutcome.Hit
        assertEquals("只有这一个输入框时用它", 0, hit2.node.index)
        assertEquals("sole-editable", hit2.via)

        val miss = IrResolver.resolve(
            screen(IrNode(0, text = "确定", clickable = true)),
            IrAction.Fill("收件人", "张三")
        )
        assertTrue("没有可编辑节点又不匹配时要如实未命中", miss is IrOutcome.Miss)
    }

    @Test
    fun `验证：四态各说各知道多少——页面变了不等于点对了`() {
        val before = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
        )
        val same = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
        )
        assertEquals(IrVerdict.UNCHANGED, IrVerify.verdict(IrAction.Fill("收件人", "张三"), before, same))

        val filled = screen(
            IrNode(0, text = "张三", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
        )
        assertEquals(IrVerdict.VERIFIED, IrVerify.verdict(IrAction.Fill("收件人", "张三"), before, filled))

        val changedButEmpty = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
            IrNode(2, text = "请填写收件人", clickable = true),
        )
        assertEquals(
            "界面变了但没有直接证据",
            IrVerdict.CHANGED, IrVerify.verdict(IrAction.Fill("收件人", "张三"), before, changedButEmpty)
        )

        val checked = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = true),
        )
        assertEquals(IrVerdict.VERIFIED, IrVerify.verdict(IrAction.Select("订单 20261127001"), before, checked))

        assertEquals(IrVerdict.UNKNOWN, IrVerify.verdict(IrAction.Select("x"), null, filled))
        assertEquals(IrVerdict.UNKNOWN, IrVerify.verdict(IrAction.Select("x"), before, null))
    }
}
