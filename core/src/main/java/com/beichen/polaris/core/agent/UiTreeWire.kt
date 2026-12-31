package com.beichen.polaris.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * `ui_tree` 产出的**紧凑线格式**与 `@N` 别名复核（P1-3，2026-12-31）。
 *
 * ## 为什么要换一套编码
 *
 * 三个生产点（无障碍 `traverse` / 调试通道 `Tree.json` / OCR 伪树）以前每个节点都写满九~十个键：
 *
 * ```
 * {"text":"","desc":"","id":"btn_ok","cls":"Button","bounds":"100,200,300,260",
 *  "clickable":true,"scrollable":false,"editable":false,"checked":false}   // 148 字符
 * ```
 *
 * 一屏 100 个有效节点就是 1.5 万字符的上下文，其中大半是 `""` 和 `false`——模型既不为它们
 * 做判断，也不该为它们付钱。这里定三条：
 *
 * 1. **空串与 false 一律不写**。缺 `clickable` 即不可点、缺 `id` 即没有资源 id——
 *    消费侧（`IrScreen.parse` / `PitStamp.idsOf` / `UiScreenText`）本来就按「缺省为空」读，
 *    行为一个字没变；模型靠 `ui_tree` 描述里的一句话就能读懂。
 * 2. **每条带 `ref`（`@1` 起，按输出顺序编号）**。它让 `ui_click` 能指名道姓地点
 *    「第 3 条」，重名文案（两个「确定」、列表里同样的「删除」）也能分得清。
 * 3. **不做文本截断**。截短能再省一点，但同一份 JSON 也是审批层判高危的读屏来源
 *    （`UiScreenText`），把按钮文案截掉一半等于让「转账」变成「转」——省下的 token
 *    换不来一次漏判。这条写下来，免得以后有人「顺手优化」。
 *
 * ## 别名为什么是位置，不是指纹
 *
 * 模型看到的是一张编号表；它照着表点 `@3`。要防的是「表过期了」：点了别的动作、
 * 界面换了、列表滚了之后 `@3` 已不是原来那个元素。所以点前复核只做一件事——
 * 把**上次那张表里 @3 的签名**（文案/描述/id/类名/bounds）与**此刻同一编号的签名**
 * 比一遍：一样才许点，变了就拒点并要求重新 `ui_tree`（[checkRef]）。
 *
 * 不做「按指纹算别名」是因为指纹要进哈希，短了会撞、长了要占上下文；位置编号零成本，
 * 而且「过期」这件事本来就该由复核来兜，不该靠别名自己稳定。
 *
 * ## 兼容
 *
 * [decode] 吃两种输入：本对象产出的紧凑 JSON，以及旧版写满九个键的 JSON（没有 `ref`
 * 就按序号 `i+1` 补）。所以上线前后的存档、日志、测试样例都读得动。
 *
 * 纯 Kotlin，只依赖 kotlinx.serialization；零 Android，JVM 直测。
 */
object UiTreeWire {

    /** 别名前缀。`@3` = 本次输出里的第 3 个节点（1 起）。 */
    const val REF_PREFIX = "@"

    /**
     * 一个节点（与 `ui_tree` 旧版九个键一一对应，另加 [src]）。
     *
     * @param src 只给 OCR 伪树用（`"ocr"`）；真树永远为空串、编码时省略。
     */
    data class Node(
        val text: String = "",
        val desc: String = "",
        val id: String = "",
        val cls: String = "",
        val bounds: String = "",
        val clickable: Boolean = false,
        val scrollable: Boolean = false,
        val editable: Boolean = false,
        val checked: Boolean = false,
        val src: String = "",
    )

    /** 解码后的一条：编号（1 起）+ 节点。 */
    data class Entry(val ref: Int, val node: Node)

    /**
     * 点前复核的结论。四种都要给调用方一个能转成人话的说法，所以分开列——
     * 合成一个 `Boolean` 的话，「界面变了」与「编号根本没发过」会得到同一条提示。
     */
    sealed interface RefCheck {
        /** 同一编号还是同一个元素（签名一致）——可以点。 */
        data class Same(val entry: Entry) : RefCheck

        /** 编号还在，但已经是另一个元素（或同一个元素挪了位置）。 */
        data class Stale(val was: Node, val now: Node) : RefCheck

        /** 当前这一屏没有这个编号（界面变短/换屏）。 */
        data class Gone(val was: Node) : RefCheck

        /** 上一屏记录或当前树读不出来、或上一屏里没有这个编号。 */
        data class Unreadable(val why: String) : RefCheck
    }

    /** 编码：紧凑 JSON 数组，每条带 `ref`，空串与 false 省略。 */
    fun encode(nodes: List<Node>): String = buildJsonArray {
        nodes.forEachIndexed { i, n ->
            add(
                buildJsonObject {
                    put("ref", REF_PREFIX + (i + 1))
                    if (n.text.isNotEmpty()) put("text", n.text)
                    if (n.desc.isNotEmpty()) put("desc", n.desc)
                    if (n.id.isNotEmpty()) put("id", n.id)
                    if (n.cls.isNotEmpty()) put("cls", n.cls)
                    if (n.bounds.isNotEmpty()) put("bounds", n.bounds)
                    if (n.clickable) put("clickable", true)
                    if (n.scrollable) put("scrollable", true)
                    if (n.editable) put("editable", true)
                    if (n.checked) put("checked", true)
                    if (n.src.isNotEmpty()) put("src", n.src)
                }
            )
        }
    }.toString()

    /**
     * 解码。返回 null = 不是 JSON 数组（读不出来，**不**吞成空列表）：
     * 空数组是「这一屏确实没有节点」，读不出是「不知道屏幕上是什么」——复核要分得开。
     *
     * 旧版（无 `ref`）按序号 `i+1` 补编号；`ref` 写坏了的条目也退回序号。
     */
    fun decode(json: String): List<Entry>? {
        if (json.isBlank()) return null
        val arr = runCatching { Json.parseToJsonElement(json) as? JsonArray }.getOrNull() ?: return null
        val out = ArrayList<Entry>(arr.size)
        arr.forEachIndexed { i, el ->
            val o = el as? JsonObject ?: return@forEachIndexed
            out.add(Entry(ref = parseRef(str(o, "ref")) ?: (i + 1), node = nodeOf(o)))
        }
        return out
    }

    /**
     * 解析别名：`@3` / `3` / 带空白的都认；必须 ≥ 1。
     *
     * 不认 0 与负数：编号从 1 起，`@0` 只能是模型自己写错了——宁可报「格式不对」让它
     * 重看，也不要默默拿第 1 条去点。
     */
    fun parseRef(raw: String): Int? {
        val s = raw.trim().removePrefix(REF_PREFIX).trim()
        val n = s.toIntOrNull() ?: return null
        return if (n >= 1) n else null
    }

    /**
     * 元素签名：文案 / 描述 / id / 类名 / bounds 五项拼起来。
     *
     * 为什么含 bounds：列表滚一下，「第 3 条」的文案可能一样（都叫「删除」）但位置早换了人；
     * 不算 bounds 的话复核会放行一次注定点错的点击。
     */
    fun signature(n: Node): String =
        listOf(n.text, n.desc, n.id, n.cls, n.bounds).joinToString("\u0001")

    /**
     * 点前复核：上次 `ui_tree` 的 [prevJson] 里编号 [ref] 的元素，此刻的 [nowJson] 里
     * 同一编号是否还是同一个元素。
     */
    fun checkRef(prevJson: String, ref: Int, nowJson: String): RefCheck {
        val prev = decode(prevJson) ?: return RefCheck.Unreadable("上一次读屏的记录读不出来")
        val was = prev.firstOrNull { it.ref == ref }?.node
            ?: return RefCheck.Unreadable("上一次读屏里没有 $REF_PREFIX$ref 这一条")
        val now = decode(nowJson) ?: return RefCheck.Unreadable("当前界面读不出来")
        val cur = now.firstOrNull { it.ref == ref }?.node ?: return RefCheck.Gone(was)
        return if (signature(cur) == signature(was)) {
            RefCheck.Same(Entry(ref, cur))
        } else {
            RefCheck.Stale(was, cur)
        }
    }

    /** 节点的可读标签：文案 → 描述 → id → 类名；全空给「（无文字）」。给提示语用。 */
    fun labelOf(n: Node): String =
        n.text.ifBlank { n.desc }.ifBlank { n.id }.ifBlank { n.cls }.ifBlank { "（无文字）" }

    private fun nodeOf(o: JsonObject): Node = Node(
        text = str(o, "text"),
        desc = str(o, "desc"),
        id = str(o, "id"),
        cls = str(o, "cls"),
        bounds = str(o, "bounds"),
        clickable = bool(o, "clickable"),
        scrollable = bool(o, "scrollable"),
        editable = bool(o, "editable"),
        checked = bool(o, "checked"),
        src = str(o, "src"),
    )

    private fun str(o: JsonObject, key: String): String =
        (o[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun bool(o: JsonObject, key: String): Boolean =
        (o[key] as? JsonPrimitive)?.booleanOrNull ?: false
}
