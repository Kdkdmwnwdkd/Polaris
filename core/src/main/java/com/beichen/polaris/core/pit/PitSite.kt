package com.beichen.polaris.core.pit

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 坑图的**位置键**：工具名 + 锚点（文案 / 资源 id / 坐标网格）。
 *
 * ## 为什么不能直接用 `FailureGuard.fingerprint`
 *
 * 指纹的用途是「同一个调用」，它把参数**逐字**折进去——`{"x":540,"y":1200}` 与
 * `{"x":541,"y":1201}` 是两个指纹。这对熔断是对的（同参打转才拦），对坑图是致命的：
 *
 * - 同一行代码每次算出的坐标都会差几个像素，于是「同一个按钮」永远攒不到第二次；
 * - 列表项里「订单 20261127001」与「订单 20261127002」是同一个位置，但指纹不同；
 * - `PitBook.WARN_HITS = 3` 于是成了永远够不到的门槛——**坑图看着能用，实际一条都不会响**。
 *
 * 所以这里换一套口径，只回答一个问题：**用户眼里的「这里」是哪里。**
 *
 * | 优先级 | 来源 | 例 |
 * |---|---|---|
 * | 1 | 文案（`text`/`label`/`target`/…） | `ui_tap#确认` |
 * | 2 | 资源 id（`id`/`resource_id`/…） | `ui_tap#@btn_ok` |
 * | 3 | 坐标网格（100px） | `ui_tap#@500,1200` |
 * | 4 | 工具本身（无参工具） | `ui_tree#` |
 *
 * ## 抹掉变量
 *
 * 文案里的数字大多是**变量**：订单号、金额、验证码、日期。留着它们，同一位置会因为
 * 「这次订单号不同」变成新坑——这正是坑攒不起来的第二个原因。所以：
 *
 * - 整串就是金额 / 日期 / 时刻 → 整个换成 `#`（除了「是个数」看不出别的）；
 * - 连续 ≥4 位数字 → `#`（订单号、手机号、验证码；`2026` 这种年份也会被抹掉，
 *   对「这里容易错」这件事没有损失）；
 * - 4 位以下保留（「确认 3 项」里的 3 有辨识意义，且不会天天变）。
 *
 * ## 为什么坐标要按网格，而不是干脆不认
 *
 * 有些工具只能按坐标点（`ui_tap` 的兜底路径），这时没有任何文案可用。完全不用坐标
 * 会把「左上角的按钮」和「右下角的按钮」合并成一个坑，预警就会指向错误的地方；
 * 用精确坐标又会退化成指纹。100px 网格是这两者之间唯一稳的刻度：手指误差、
 * 分辨率缩放的量级都在这个尺度以下，而两个不同按钮很少落进同一格。
 */
object PitSite {

    /** 无文案无 id 时，坐标按这个像素网格粗化。见类注释。 */
    const val GRID = 100

    /** 锚点保留长度。够认出按钮（「确认支付」四个字），又不至于把整段正文塞进键里。 */
    const val MAX_ANCHOR = 24

    /** 文案类字段，按「人怎么认这个控件」的顺序。 */
    private val ANCHORS = listOf("text", "label", "target", "title", "name", "query", "keyword", "desc")

    /** 资源 id 类字段。 */
    private val IDS = listOf("id", "resource_id", "resId", "key")

    private val XS = listOf("x", "startX", "fromX")
    private val YS = listOf("y", "startY", "fromY")

    /** 整串是金额：`￥89.00` / `$1,299` / `89 元`。 */
    private val MONEY = Regex("""^[¥￥$]?\s?\d{1,3}(,\d{3})*(\.\d+)?\s?元?%?$""")

    /** 整串是日期：`2026-12-09` / `2026/12/9` / `2026年12月9日`。 */
    private val DATE = Regex("""^\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?$""")

    /** 整串是时刻：`09:30` / `09:30:15`。 */
    private val CLOCK = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")

    /** 连续 ≥4 位数字：订单号 / 手机号 / 验证码 / 年份。 */
    private val LONG_DIGITS = Regex("""\d{4,}""")

    /**
     * 算位置键。纯函数：同输入同输出，不含时间、不含随机、不看环境。
     *
     * @param tool 工具名（`ui_tap` / `write_file` / …）。
     * @param args 该次调用的原始参数。
     */
    fun of(tool: String, args: JsonObject): String {
        val anchor = ANCHORS.firstNotNullOfOrNull { k -> text(args, k)?.let(::scrub)?.takeIf { it.isNotEmpty() } }
        // 整串都是变量（金额/日期/验证码）时 scrub 返回单个 `#`：键里再拼一个 `#`
        // 就成了 `ui_tap##`，与「无锚点」的 `ui_tap#` 只差一个符号——两者在语义上
        // 本来也不该分开（都是「这个位置，但说不出它叫什么」），统一成一个。
        if (anchor != null) return if (anchor == "#") "$tool#" else "$tool#$anchor"

        val id = IDS.firstNotNullOfOrNull { k -> text(args, k)?.takeIf { it.isNotBlank() } }
        if (id != null) return "$tool#@${id.take(MAX_ANCHOR)}"

        coordSite(args)?.let { return "$tool#$it" }

        // 无参工具（`ui_tree` / `read_file` 用路径当锚点的情况已在 ANCHORS 里没有……
        // 路径不是控件锚点，落到这里就是「工具本身」一个位置：对它来说这是对的，
        // 同一个工具的失败原因（服务未就绪、权限不足）与「点了哪个按钮」无关。
        return "$tool#"
    }

    /**
     * 抹掉文案里的变量，保留辨识部分。
     *
     * 顺序有讲究：先判「整串是金额/日期/时刻」，再抹长数字。反过来的话
     * `2026-12-09` 会先被抹成 `#-#-#`，虽然也能区分，但同一位置在不同日期会得到
     * `#-#-#`（这倒是一致）……真正的问题是 `￥89.00` 会变成 `￥#.#`，
     * 看起来还像个金额，等于白抹。
     */
    fun scrub(raw: String): String {
        val s = raw.trim().replace(Regex("""\s+"""), " ")
        if (s.isEmpty()) return s
        if (MONEY.matches(s) || DATE.matches(s) || CLOCK.matches(s)) return "#"
        val scrubbed = LONG_DIGITS.replace(s, "#")
        // 连着的多个 # 折成一个：`订单 ## 号` 与 `订单 # 号` 是同一件事。
        val collapsed = scrubbed.replace(Regex("#+"), "#").trim()
        return if (collapsed.length <= MAX_ANCHOR) collapsed else collapsed.take(MAX_ANCHOR)
    }

    /** 连续 ≥4 位数字是否被抹成 `#`——判据用，别在业务里调。 */
    internal fun hasVariableDigits(raw: String): Boolean = LONG_DIGITS.containsMatchIn(raw)

    private fun coordSite(args: JsonObject): String? {
        val x = int(args, XS) ?: return null
        val y = int(args, YS) ?: return null
        // floorDiv 而不是 /：负坐标（多屏拼接时会出现）向下取整才与正数同侧一致。
        return "@${Math.floorDiv(x, GRID) * GRID},${Math.floorDiv(y, GRID) * GRID}"
    }

    private fun text(args: JsonObject, key: String): String? {
        val p = args[key] as? JsonPrimitive ?: return null
        if (!p.isString) return null
        return p.content
    }

    private fun int(args: JsonObject, keys: List<String>): Int? {
        for (k in keys) {
            val p = args[k] as? JsonPrimitive ?: continue
            p.content.toIntOrNull()?.let { return it }
        }
        return null
    }
}
