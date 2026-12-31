package com.beichen.polaris.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ui_tree` 紧凑线格式 + `@N` 别名（P1-3，2026-12-31）。
 *
 * ## 为什么这些必须钉死
 *
 * 编码改错是**静默**的：模型照样拿到一个 JSON，只是字段没了/编号错了，然后照着点错地方；
 * 复核改错更安静：`ref` 本该拦住过期别名，退回「恒放行」时一切看起来都能点、都能成。
 * 所以四类断言一条都不能少：
 *
 * 1. **省略**：空串与 false 不写（省 token 的全部来源）；
 * 2. **编号**：`ref` 从 `@1` 起、按输出顺序；解析拒绝 `@0`；
 * 3. **兼容**：旧版九键 JSON 读得动（没有 `ref` 时按序号补）；
 * 4. **复核**：同一编号同一元素才 `Same`；换了元素、挪了位置、屏变短都分别给出结论。
 */
class UiTreeWireTest {

    private fun node(
        text: String = "",
        desc: String = "",
        id: String = "",
        cls: String = "",
        bounds: String = "",
        clickable: Boolean = false,
        scrollable: Boolean = false,
        editable: Boolean = false,
        checked: Boolean = false,
        src: String = "",
    ) = UiTreeWire.Node(text, desc, id, cls, bounds, clickable, scrollable, editable, checked, src)

    private fun objs(json: String): List<JsonObject> =
        (Json.parseToJsonElement(json) as JsonArray).map { it as JsonObject }

    // ———————————————————————————— 编码：省略 ————————————————————————————

    @Test
    fun `紧凑编码：空串与 false 一律不写，有值的字段保留`() {
        val json = UiTreeWire.encode(
            listOf(
                node(text = "确定", cls = "Button", bounds = "100,200,300,260", clickable = true),
                node(id = "btn_ok", bounds = "10,10,20,20"),
            )
        )
        val a = objs(json)[0]
        assertEquals("确定", a["text"]!!.jsonPrimitive.content)
        assertEquals("Button", a["cls"]!!.jsonPrimitive.content)
        assertEquals("100,200,300,260", a["bounds"]!!.jsonPrimitive.content)
        assertEquals("true", a["clickable"]!!.jsonPrimitive.content)
        assertNull("空 desc 不该写出来", a["desc"])
        assertNull("空 id 不该写出来", a["id"])
        assertNull("false 的 scrollable 不该写出来", a["scrollable"])
        assertNull("false 的 editable 不该写出来", a["editable"])
        assertNull("false 的 checked 不该写出来", a["checked"])
        assertNull("真树没有 src", a["src"])

        val b = objs(json)[1]
        assertEquals("btn_ok", b["id"]!!.jsonPrimitive.content)
        assertNull("空 text 不该写出来", b["text"])
        assertNull("不可点不该写出 clickable", b["clickable"])
    }

    @Test
    fun `紧凑编码：src 只在有值时出现（OCR 伪树）`() {
        val json = UiTreeWire.encode(
            listOf(node(text = "立即购买", cls = "Text", bounds = "0,0,10,10", clickable = true, src = "ocr"))
        )
        assertEquals("ocr", objs(json).single()["src"]!!.jsonPrimitive.content)
    }

    @Test
    fun `紧凑输出比旧版九键明显更短`() {
        val nodes = listOf(
            node(text = "确定", cls = "Button", bounds = "100,200,300,260", clickable = true),
            node(text = "取消", cls = "Button", bounds = "320,200,500,260", clickable = true),
            node(id = "title", cls = "TextView", bounds = "10,10,900,80"),
            node(text = "同意", desc = "勾选同意", cls = "CheckBox", bounds = "10,300,60,350", clickable = true, checked = true),
        )
        val old = nodes.joinToString(",", "[", "]") { n ->
            """{"text":"${n.text}","desc":"${n.desc}","id":"${n.id}","cls":"${n.cls}","bounds":"${n.bounds}","clickable":${n.clickable},"scrollable":${n.scrollable},"editable":${n.editable},"checked":${n.checked}}"""
        }
        val compact = UiTreeWire.encode(nodes)
        assertTrue(
            "紧凑版应至少省三分之一（旧 ${old.length} / 新 ${compact.length}）",
            compact.length < old.length * 2 / 3
        )
    }

    // ———————————————————————————— 编码：编号 ————————————————————————————

    @Test
    fun `ref 从 @1 起按输出顺序编号`() {
        val json = UiTreeWire.encode(listOf(node(text = "甲"), node(text = "乙"), node(text = "丙")))
        assertEquals(listOf("@1", "@2", "@3"), objs(json).map { it["ref"]!!.jsonPrimitive.content })
    }

    @Test
    fun `parseRef 认 @3 与 3，拒绝 @0 与乱写`() {
        assertEquals(3, UiTreeWire.parseRef("@3"))
        assertEquals(3, UiTreeWire.parseRef("3"))
        assertEquals(3, UiTreeWire.parseRef(" @3 "))
        assertNull("0 不是合法编号", UiTreeWire.parseRef("@0"))
        assertNull("负数不合法", UiTreeWire.parseRef("@-2"))
        assertNull("非数字不合法", UiTreeWire.parseRef("abc"))
        assertNull("空串不合法", UiTreeWire.parseRef(""))
    }

    // ———————————————————————————— 解码与兼容 ————————————————————————————

    @Test
    fun `decode 吃旧版九键 JSON，没有 ref 时按序号补编号`() {
        val old = """[{"text":"订单 20261127001","desc":"","id":"order_item","cls":"TextView","bounds":"40,200,1080,300","clickable":true,"scrollable":false,"editable":false,"checked":false},{"text":"","desc":"收件人","id":"et_name","cls":"EditText","bounds":"40,400,1080,480","clickable":true,"scrollable":false,"editable":true,"checked":false}]"""
        val entries = UiTreeWire.decode(old)
        assertNotNull("旧版必须读得动", entries)
        assertEquals(2, entries!!.size)
        assertEquals(1, entries[0].ref)
        assertEquals(2, entries[1].ref)
        assertEquals("订单 20261127001", entries[0].node.text)
        assertEquals("et_name", entries[1].node.id)
        assertTrue("editable 要读出来", entries[1].node.editable)
        assertEquals("缺 desc 时为空串", "", entries[0].node.desc)
    }

    @Test
    fun `decode 与 encode 往返一致`() {
        val nodes = listOf(
            node(text = "立即购买", desc = "购买按钮", id = "buy", cls = "Button", bounds = "1,2,3,4", clickable = true, scrollable = true, editable = true, checked = true),
            node(text = "", desc = "", bounds = "5,6,7,8"),
        )
        val back = UiTreeWire.decode(UiTreeWire.encode(nodes))!!
        assertEquals(nodes, back.map { it.node })
        assertEquals(listOf(1, 2), back.map { it.ref })
    }

    @Test
    fun `decode 读不出的给 null，空数组给空列表`() {
        assertNull("空串不是屏", UiTreeWire.decode(""))
        assertNull("非数组不是屏", UiTreeWire.decode("{\"text\":\"x\"}"))
        assertNull("坏 JSON 不吞成空", UiTreeWire.decode("[{"))
        assertEquals("空数组 = 这一屏没有节点", 0, UiTreeWire.decode("[]")!!.size)
    }

    // ———————————————————————————— 复核：checkRef ————————————————————————————

    private val screenA = UiTreeWire.encode(
        listOf(
            node(text = "标题", cls = "TextView", bounds = "10,10,900,80"),
            node(text = "删除", cls = "Button", bounds = "100,300,300,360", clickable = true),
            node(text = "取消", cls = "Button", bounds = "320,300,520,360", clickable = true),
        )
    )

    @Test
    fun `checkRef：同一编号同一元素 → Same`() {
        val c = UiTreeWire.checkRef(screenA, 2, screenA)
        assertTrue("应当判定为同一个元素，实际 $c", c is UiTreeWire.RefCheck.Same)
        assertEquals("删除", (c as UiTreeWire.RefCheck.Same).entry.node.text)
        assertEquals(2, c.entry.ref)
    }

    @Test
    fun `checkRef：同一编号换了元素 → Stale，并带上旧新两边`() {
        val screenB = UiTreeWire.encode(
            listOf(
                node(text = "标题", cls = "TextView", bounds = "10,10,900,80"),
                node(text = "确认支付", cls = "Button", bounds = "100,300,300,360", clickable = true),
                node(text = "取消", cls = "Button", bounds = "320,300,520,360", clickable = true),
            )
        )
        val c = UiTreeWire.checkRef(screenA, 2, screenB)
        assertTrue("换了一个按钮必须拒点，实际 $c", c is UiTreeWire.RefCheck.Stale)
        c as UiTreeWire.RefCheck.Stale
        assertEquals("旧元素", "删除", c.was.text)
        assertEquals("新元素", "确认支付", c.now.text)
    }

    @Test
    fun `checkRef：文案一样但位置挪了 → 也算 Stale（签名含 bounds）`() {
        val moved = UiTreeWire.encode(
            listOf(
                node(text = "标题", cls = "TextView", bounds = "10,10,900,80"),
                node(text = "删除", cls = "Button", bounds = "100,500,300,560", clickable = true),
                node(text = "取消", cls = "Button", bounds = "320,300,520,360", clickable = true),
            )
        )
        val c = UiTreeWire.checkRef(screenA, 2, moved)
        assertTrue("挪了位置不再算同一个元素，实际 $c", c is UiTreeWire.RefCheck.Stale)
    }

    @Test
    fun `checkRef：这一屏变短、编号没了 → Gone`() {
        val shorter = UiTreeWire.encode(listOf(node(text = "标题", cls = "TextView", bounds = "10,10,900,80")))
        val c = UiTreeWire.checkRef(screenA, 3, shorter)
        assertTrue("编号没了要单独报 Gone，实际 $c", c is UiTreeWire.RefCheck.Gone)
        assertEquals("取消", (c as UiTreeWire.RefCheck.Gone).was.text)
    }

    @Test
    fun `checkRef：上一次记录读不出、编号不在上次表里、本次读不出 → Unreadable`() {
        assertTrue("上次坏 JSON", UiTreeWire.checkRef("not-json", 1, screenA) is UiTreeWire.RefCheck.Unreadable)
        assertTrue("上次没有 @9", UiTreeWire.checkRef(screenA, 9, screenA) is UiTreeWire.RefCheck.Unreadable)
        assertTrue("本次读不出", UiTreeWire.checkRef(screenA, 1, "") is UiTreeWire.RefCheck.Unreadable)
    }

    @Test
    fun `checkRef：空屏（界面读不到节点）与上次有内容 → Gone 而不是 Same`() {
        val c = UiTreeWire.checkRef(screenA, 1, "[]")
        assertTrue("空屏必须拒点，实际 $c", c is UiTreeWire.RefCheck.Gone)
    }

    @Test
    fun `labelOf 按 文案 → 描述 → id → 类名 取，全空给占位`() {
        assertEquals("删除", UiTreeWire.labelOf(node(text = "删除", desc = "删掉", id = "del", cls = "Button")))
        assertEquals("删掉", UiTreeWire.labelOf(node(desc = "删掉", id = "del", cls = "Button")))
        assertEquals("del", UiTreeWire.labelOf(node(id = "del", cls = "Button")))
        assertEquals("Button", UiTreeWire.labelOf(node(cls = "Button")))
        assertEquals("（无文字）", UiTreeWire.labelOf(node()))
    }

    @Test
    fun `signature 只由 文案、描述、id、类名、bounds 决定，与点击属性无关`() {
        val a = node(text = "确定", cls = "Button", bounds = "1,2,3,4", clickable = true)
        val b = node(text = "确定", cls = "Button", bounds = "1,2,3,4", clickable = false, checked = true)
        assertEquals(UiTreeWire.signature(a), UiTreeWire.signature(b))
        assertFalse(UiTreeWire.signature(a) == UiTreeWire.signature(a.copy(bounds = "1,2,3,5")))
    }
}
