package com.beichen.polaris.core.ir

import java.text.Normalizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * §11.19.1 Action IR：**动作不是坐标，是语义。**
 *
 * ## 为什么要有这一层
 *
 * 现在的界面动作是 `tap(540, 1200)` / `input("张三", 540, 800)`——坐标 + 文本。
 * 换分辨率就废，App 改版就废，回放出来是「它点了 (540,1200)」而不是「它选了订单
 * 20261127001」。语义动作（`select(订单 20261127001)` / `fill(收件人, 张三)` /
 * `commit(确认退款)`）把**要对什么做什么**写在前面，坐标只是执行时的翻译结果。
 *
 * ## 为什么是纯函数
 *
 * 零 Android、零 Compose。三层匹配（文案 / resource-id / 结构可编辑）与「验证」
 * 恰恰是「写歪了也不崩，只在真机上烂」的那一类——必须能在 JVM 上逐条断言。
 * 真机只负责「取快照 → 调这里 → 按结果执行」。
 *
 * ## 这一层不做什么
 *
 * 不读屏、不点、不审批、不改任何既有判定。它只回答三个问题：
 * ① 这个语义动作在这一屏上指向哪个节点（[IrResolver]）；
 * ② 做完之后有没有直接证据说明它成了（[IrVerify]）；
 * ③ 回放时怎么用一句人话把它说出来（[IrAction.describe]）。
 */

/** 语义动作。与「用谁的手、点哪个坐标」无关。 */
sealed interface IrAction {

    /** 要操作的对象（人话里的那个宾语）。 */
    val target: String

    /** 选中一个对象：按可见文案定位并点它（如「订单 20261127001」）。 */
    data class Select(override val target: String) : IrAction

    /** 在名为 [target] 的输入框里填 [value]。 */
    data class Fill(override val target: String, val value: String) : IrAction

    /** 提交一个动作：点与 [target] 文案匹配的可提交控件（如「确认退款」）。 */
    data class Commit(override val target: String) : IrAction

    /**
     * 回放可读：一句人话，**不含坐标**。
     *
     * 「它选了订单 20261127001」比「它点了 (540,1200)」多出来的不只是好看——
     * 事后追责时，用户要能一眼看出它当时理解的目标对不对（§11.19.3 意图回声同源）。
     */
    fun describe(): String = when (this) {
        is Select -> "选中【$target】"
        is Fill -> "在【$target】填【$value】"
        is Commit -> "提交【$target】"
    }
}

/**
 * 一屏上的一个节点（从 `ui_tree` 的 JSON 条目解析而来）。
 *
 * 字段与 `ui_tree` 产出一一对应：`text` / `desc` / `id` / `cls` / `bounds` /
 * `clickable` / `editable` / `checked`。刻意不引入父指针：快照的 JSON 是扁平数组，
 * 没有 parent；「可点击祖先上溯」由执行层（无障碍服务的 [clickByText]）负责，
 * 这一层只负责「命中哪个节点」。
 */
data class IrNode(
    val index: Int,
    val text: String = "",
    val desc: String = "",
    val id: String = "",
    val cls: String = "",
    val bounds: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val checked: Boolean = false,
) {
    /** 参与匹配的标签：优先可见文本，无文本时退回 contentDescription。 */
    val label: String get() = text.ifBlank { desc }

    /** bounds 的中心点；bounds 非法或宽高为 0 时 null（不编一个假坐标）。 */
    val center: Pair<Int, Int>?
        get() {
            val parts = bounds.split(',')
            if (parts.size != 4) return null
            val l = parts[0].trim().toIntOrNull() ?: return null
            val t = parts[1].trim().toIntOrNull() ?: return null
            val r = parts[2].trim().toIntOrNull() ?: return null
            val b = parts[3].trim().toIntOrNull() ?: return null
            if (r <= l || b <= t) return null
            return (l + r) / 2 to (t + b) / 2
        }
}

/** 一屏节点的只读快照。 */
class IrScreen(val nodes: List<IrNode>) {

    fun isEmpty(): Boolean = nodes.isEmpty()

    companion object {

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * 从 `ui_tree` 返回的 JSON 字符串解析一屏节点。
         *
         * 解析不了一律返回 null（**不**吞成空列表）：空列表意味着「这一屏确实没有
         * 可读节点」，而解析失败意味着「不知道屏幕上是什么」——[IrVerify] 对这两种
         * 情形要给出不同的结论。
         */
        fun parse(raw: String): IrScreen? {
            val arr = runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return null
            val out = ArrayList<IrNode>(arr.size)
            arr.forEachIndexed { i, el ->
                val o = el as? JsonObject ?: return@forEachIndexed
                out += IrNode(
                    index = i,
                    text = o.str("text"),
                    desc = o.str("desc"),
                    id = o.str("id"),
                    cls = o.str("cls"),
                    bounds = o.str("bounds"),
                    clickable = o.bool("clickable"),
                    editable = o.bool("editable"),
                    checked = o.bool("checked"),
                )
            }
            return IrScreen(out)
        }

        private fun JsonObject.str(key: String): String =
            (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

        private fun JsonObject.bool(key: String): Boolean =
            (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
    }
}

/**
 * 归一化：NFKC（全角→半角）→ 去掉所有空白 → 转小写。
 *
 * 与无障碍服务的 `UiNodeMatcher.normalize` 同一口径：设置页的真实文案常带换行与
 * 附带字（「字体大小\n默认」），不归一化就永远对不上。
 */
fun irNormalize(raw: String): String {
    if (raw.isEmpty()) return ""
    val folded = Normalizer.normalize(raw, Normalizer.Form.NFKC)
    val sb = StringBuilder(folded.length)
    for (ch in folded) {
        if (!ch.isWhitespace()) sb.append(ch.lowercaseChar())
    }
    return sb.toString()
}

/** 解析结果：命中一个节点，或没命中并给出屏幕上最接近的候选。 */
sealed interface IrOutcome {
    data class Hit(val node: IrNode, val via: String) : IrOutcome
    data class Miss(val candidates: List<String>) : IrOutcome
}

/**
 * 语义动作 → 节点的解析器（三层匹配：文案 / resource-id / 结构可编辑）。
 *
 * 匹配等级与 `UiNodeMatcher` 一致：0 归一化精确 / 1 包含 / 2 前缀；多命中时取
 * 「等级优先 → 标签短者优先 → 序号小者优先」。不合并同义词：误放行（点错对象）
 * 的代价比多扫一眼候选大得多。
 */
object IrResolver {

    /** 未命中时给的候选条数上限（与 `UiNodeMatcher.MAX_CANDIDATES` 一致）。 */
    const val MAX_CANDIDATES: Int = 5

    fun resolve(screen: IrScreen, action: IrAction): IrOutcome = when (action) {
        is IrAction.Select -> resolveClick(screen, action.target)
        is IrAction.Commit -> resolveClick(screen, action.target)
        is IrAction.Fill -> resolveFill(screen, action.target)
    }

    /** 按文案 / resource-id 定位一个可点的目标（select 与 commit 共用）。 */
    private fun resolveClick(screen: IrScreen, target: String): IrOutcome {
        val q = irNormalize(target)
        if (q.isEmpty()) return IrOutcome.Miss(candidates(screen, ""))

        var best: IrNode? = null
        var bestLevel = Int.MAX_VALUE
        var bestVia = ""
        for (n in screen.nodes) {
            val textLevel = minOf(
                level(n.text, q) ?: Int.MAX_VALUE,
                level(n.desc, q) ?: Int.MAX_VALUE,
            )
            val idLevel = idLevel(n.id, q) ?: Int.MAX_VALUE
            val level = minOf(textLevel, idLevel)
            if (level == Int.MAX_VALUE) continue
            val via = when {
                textLevel <= idLevel -> if (textLevel == 0) "text-exact" else if (textLevel == 1) "text-contains" else "text-prefix"
                else -> if (idLevel == 0) "id-exact" else "id-contains"
            }
            if (better(level, n, bestLevel, best)) {
                best = n
                bestLevel = level
                bestVia = via
            }
        }
        return if (best == null) IrOutcome.Miss(candidates(screen, q))
        else IrOutcome.Hit(best, bestVia)
    }

    /**
     * 定位一个输入框：先在**可编辑节点**里匹配；匹配不上但整屏只有一个可编辑节点时
     * 直接用它（「只有一个输入框」的表单页）；再不行退回 label 文案节点（点它通常
     * 能把焦点带到同组的输入框上）——每一步都在 [IrOutcome.Hit.via] 里写明来路。
     */
    private fun resolveFill(screen: IrScreen, field: String): IrOutcome {
        val q = irNormalize(field)
        if (q.isEmpty()) return IrOutcome.Miss(screen.nodes.filter { it.editable }.map { it.label }.take(MAX_CANDIDATES))

        val editable = screen.nodes.filter { it.editable }
        var best: IrNode? = null
        var bestLevel = Int.MAX_VALUE
        var bestVia = ""
        for (n in editable) {
            val level = minOf(
                level(n.text, q) ?: Int.MAX_VALUE,
                level(n.desc, q) ?: Int.MAX_VALUE,
                idLevel(n.id, q) ?: Int.MAX_VALUE,
            )
            if (level == Int.MAX_VALUE) continue
            if (better(level, n, bestLevel, best)) {
                best = n
                bestLevel = level
                bestVia = "editable"
            }
        }
        if (best != null) return IrOutcome.Hit(best, bestVia)
        if (editable.size == 1) return IrOutcome.Hit(editable[0], "sole-editable")

        // 退回普通文案节点：`ui_tree` 是扁平数组，没有父子关系；label 与输入框
        // 通常是同一行的兄弟，点 label 一侧的节点往往能把焦点带过去。
        for (n in screen.nodes) {
            val level = minOf(
                level(n.text, q) ?: Int.MAX_VALUE,
                level(n.desc, q) ?: Int.MAX_VALUE,
            )
            if (level == Int.MAX_VALUE) continue
            if (better(level, n, bestLevel, best)) {
                best = n
                bestLevel = level
                bestVia = "label"
            }
        }
        if (best != null) return IrOutcome.Hit(best, bestVia)

        return IrOutcome.Miss(
            (if (editable.isNotEmpty()) editable else screen.nodes)
                .map { it.label }.filter { it.isNotBlank() }.take(MAX_CANDIDATES)
        )
    }

    /** 等级越小越好；同等级取标签更短者，再取序号更小者。 */
    private fun better(level: Int, node: IrNode, bestLevel: Int, best: IrNode?): Boolean {
        if (best == null) return true
        if (level != bestLevel) return level < bestLevel
        val a = irNormalize(node.label).length
        val b = irNormalize(best.label).length
        if (a != b) return a < b
        return node.index < best.index
    }

    /** 节点文本对 query 的匹配等级；null = 不命中。 */
    private fun level(text: String, q: String): Int? {
        val n = irNormalize(text)
        if (n.isEmpty()) return null
        return when {
            n == q -> 0
            n.contains(q) -> 1
            q.startsWith(n) -> 2
            else -> null
        }
    }

    /** resource-id 的匹配等级：0 相等或 `id:` 后缀相等，1 包含。 */
    private fun idLevel(id: String, q: String): Int? {
        val n = irNormalize(id)
        if (n.isEmpty()) return null
        return when {
            n == q || n == "id:$q" || n.endsWith(":$q") -> 0
            n.contains(q) -> 1
            else -> null
        }
    }

    /** 未命中的候选：按包含/前缀打分的标签，最多 [MAX_CANDIDATES] 个。 */
    private fun candidates(screen: IrScreen, q: String): List<String> {
        if (q.isEmpty()) return screen.nodes.map { it.label }.filter { it.isNotBlank() }.take(MAX_CANDIDATES)
        return screen.nodes
            .map { it.label }.filter { it.isNotBlank() }
            .sortedBy { label ->
                val n = irNormalize(label)
                when {
                    n.contains(q) || q.contains(n) -> 0
                    commonPrefix(n, q) >= 2 -> 1
                    else -> 2
                }
            }
            .take(MAX_CANDIDATES)
    }

    private fun commonPrefix(a: String, b: String): Int {
        var i = 0
        while (i < a.length && i < b.length && a[i] == b[i]) i++
        return i
    }
}

/**
 * 语义动作的「自带验证」三态（§11.19.1 最后一条：`select` 之后能读回来确认，
 * 这是把 `Unknown` 态砍掉一大半的地方）。
 *
 * 四态而不是两态，**每一态都说自己知道多少**：
 *
 * | 值 | 含义 | 什么时候 |
 * |---|---|---|
 * | [VERIFIED] | 有直接证据 | `fill` 的字出现在可编辑节点里 / 目标节点变成 checked |
 * | [CHANGED] | 界面变了，但没有直接证据 | 点击后页面变了——变的是不是「这一步的结果」不知道 |
 * | [UNCHANGED] | 前后一模一样 | 可能没生效，也可能还在加载 |
 * | [UNKNOWN] | 快照读不到/解析不了 | 不知道的事不说知道 |
 */
enum class IrVerdict(val wire: String) {
    VERIFIED("verified"),
    CHANGED("changed"),
    UNCHANGED("unchanged"),
    UNKNOWN("unknown");

    /** 给用户/模型看的一句短语。 */
    fun phrase(): String = when (this) {
        VERIFIED -> "已有直接证据"
        CHANGED -> "界面已变化"
        UNCHANGED -> "界面没有变化"
        UNKNOWN -> "无法确认"
    }
}

/**
 * 执行前后的快照比对，给出 [IrVerdict]。
 *
 * 纪律：**不把「页面变了」说成「点对了」**。界面变化只能说明有反应，不能说明
 * 反应对；只有拿得到直接证据（填写的字真的在框里 / 目标真的被勾上）才给
 * [IrVerdict.VERIFIED]。
 */
object IrVerify {

    fun verdict(action: IrAction, before: IrScreen?, after: IrScreen?): IrVerdict {
        if (before == null || after == null) return IrVerdict.UNKNOWN
        if (fingerprint(before) == fingerprint(after)) return IrVerdict.UNCHANGED
        return when (action) {
            is IrAction.Fill -> {
                val v = irNormalize(action.value)
                val hit = v.isNotEmpty() && after.nodes.any { it.editable && irNormalize(it.text).contains(v) }
                if (hit) IrVerdict.VERIFIED else IrVerdict.CHANGED
            }
            is IrAction.Select, is IrAction.Commit -> {
                val t = irNormalize(action.target)
                val checkedNow = after.nodes.any { isTarget(it, t) && it.checked }
                val checkedBefore = before.nodes.any { isTarget(it, t) && it.checked }
                if (checkedNow && !checkedBefore) IrVerdict.VERIFIED else IrVerdict.CHANGED
            }
        }
    }

    private fun isTarget(n: IrNode, normalizedTarget: String): Boolean =
        irNormalize(n.text) == normalizedTarget || irNormalize(n.desc) == normalizedTarget

    /** 一屏的结构签名：只看会改变「这是什么屏」的字段，不参与任何判定。 */
    private fun fingerprint(s: IrScreen): String =
        s.nodes.joinToString("\n") { "${it.text}\u0001${it.desc}\u0001${it.id}\u0001${it.checked}\u0001${it.editable}" }
}
