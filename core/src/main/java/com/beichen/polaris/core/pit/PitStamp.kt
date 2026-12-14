package com.beichen.polaris.core.pit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 坑图的**结构指纹**：从一屏的无障碍树里算出「这是同一个 App 的哪一屏」（§11.21.8 最后一格）。
 *
 * ## 要解决的问题
 *
 * 页面段（[PitPage]）只认 Activity 类名，于是**单 Activity 架构的 App 全部退化成
 * App 级**：微信的首页与支付页、淘宝的首页与结算页、小红书的笔记页与评论页，在坑图里
 * 是同一条记录。用户被告知「这里历史上错过 5 次」，其中 3 次其实在别的屏——坑图越攒越厚，
 * 预警越指越偏。这类 App 不是少数：Flutter / ReactNative / Compose / 单 Activity+Fragment
 * 已经是主流，且恰恰是最需要「别点错」的那批（支付、下单、注销）。
 *
 * ## 为什么用资源 id，不用屏幕文本
 *
 * 文本看起来更贴切，但它有两个致命问题：
 *
 *  - **时序**：`UiScreenText` 在每个动作后被 `invalidate()`，同一屏连点两次会一次带页面、
 *    一次不带——键在两极之间跳，`PitBook.WARN_HITS = 3` 永远够不到。这正是 [PitPage]
 *    类注释里记的那个坏法：代码齐全、数据为零、不报错。
 *  - **内容**：消息列表每来一条、金额每变一次、倒计时每秒跳一下，文本都变。按文本算，
 *    每一条记录都是一个新坑。
 *
 * 资源 id（`btn_pay_confirm`）是**布局**的一部分：换台手机、换个语言、列表滚动，
 * 同一个按钮的 id 都不变。它恰好是「这一屏长什么样」里唯一稳定的那一层。
 *
 * ## 为什么把数字抹成 `*`
 *
 * 列表项的 id 常带位置或计数：`msg_item_3`、`tab_0`、`coupon_12`。不抹的话，滚一下列表
 * 就是另一屏；抹了之后 `msg_item_*` 始终在集合里，**滚动与新增都不改变指纹**。
 * 这不是「顺手做的美化」，它是让指纹在列表页上稳定的唯一手段。
 *
 * ## 为什么至少 3 个地标才发指纹
 *
 * 1 个 id 的「指纹」把所有只有那个 id 的屏并成一屏；2 个也不够可靠。宁可返回空串——
 * 空串意味着「没有页面证据」，键退回 Activity 级（今天的形态），**不会指错**。
 * 错误的分组比不分组更误导：用户会按分好的组去修一个并不存在的问题。
 *
 * 自绘界面（小游戏 / 部分 Flutter）与 WebView 往往一个 id 都没有，[of] 对它们返回空串，
 * 行为与改造前逐字相同——这一半靠 OCR 伪树也补不了（伪树的 id 是空串）。
 *
 * ## 已知局限（写出来，不假装没有）
 *
 *  - **条件出现的具名控件**：促销条、红点、悬浮客服按钮带自己的 id，出现或消失会改变
 *    指纹，同一屏被算成两屏。代价是那两屏各自攒次数；查询会退回 Activity 级，但不报错。
 *  - **长表单滚动到新区域**：新出现的输入框有自己的名字，于是「表单上半屏」与「表单下半屏」
 *    是两屏。列表不受影响（数字已抹成 `*`），表单没有更好的判据——只能靠这一条写明。
 *  - **改版即失忆**：id 随版本变，旧记录查不到，与文案锚点同一条命运（见 [PitPortability]）。
 *
 * 指纹只进键，不参与任何「要不要拦」的判定——与坑图整体同一条纪律（见 `PitBook` 类注释）。
 */
object PitStamp {

    /**
     * 指纹段前缀。键是 `pkg/a:Pay/s:1a2b3c4d/ui_tap#确认`。
     *
     * 为什么要前缀：键要能被**由细到粗**地拆（见 [PitSite.ancestors]），而锚点文案里
     * 完全可能出现斜杠（「转账/收款」）。`a:` / `s:` 开头不可能是包名（包名必须点分），
     * 于是成了无歧义的分隔标记。`s` 取 structural 的首字母，与 `a:`（activity）并列。
     */
    const val PREFIX = "s:"

    /**
     * 至少要这么多个不同的地标才认。见类注释「为什么至少 3 个地标才发指纹」。
     *
     * 取 3 而不是 5：一屏真实界面通常只有 5~15 个带 id 的控件，门槛再高就会把
     * 「只有一个输入框 + 一个按钮」的表单页整片排除——而那恰恰是最需要分清的一类。
     */
    const val MIN_LANDMARKS = 3

    /** 单个 id 的长度上限。超过它的一定是脏值（整段类名、序列化串、日志行）。 */
    const val MAX_ID = 48

    /** 指纹段总长度（`s:` + 8 位十六进制）。解析侧据此拒绝畸形段。 */
    const val MAX_STAMP = PREFIX.length + 8

    private val DIGITS = Regex("""\d+""")

    /** 合法指纹段：`s:` + 8 位小写十六进制。见 [isStamp]。 */
    private val SHAPE = Regex("""^s:[0-9a-f]{8}$""")

    /**
     * 算这一屏的结构指纹。纯函数：同输入同输出，不含时间、不含随机、不看环境。
     *
     * @param treeJson 无障碍树快照（`ui_tree` 的 `data`，扁平 JSON 数组）。
     *   空串、`[]`、畸形 JSON、自绘界面一律返回空串——**拿不到证据就不发指纹**。
     * @return `s:` + 8 位十六进制；空串 = 这一屏没有可用的结构证据。
     */
    fun of(treeJson: String): String {
        if (treeJson.isEmpty()) return ""
        val ids = runCatching { idsOf(treeJson) }.getOrNull() ?: return ""
        return ofIds(ids)
    }

    /**
     * 从一批资源 id 算指纹。拆出来是为了让判定能在不构造 JSON 的情况下被 JVM 直测，
     * 也为了让「树怎么读」与「指纹怎么算」两件事各自可换。
     */
    fun ofIds(rawIds: List<String>): String {
        if (rawIds.isEmpty()) return ""
        // 排序 + 去重：指纹要的是「这一屏有哪些地标」，不是「按什么顺序摆」。
        // 不排序的话，节点顺序抖动（列表插入、无障碍遍历顺序变化）就会换指纹。
        val landmarks = sortedSetOf<String>()
        for (raw in rawIds) {
            landmarks.add(landmark(raw) ?: continue)
        }
        if (landmarks.size < MIN_LANDMARKS) return ""
        return PREFIX + fnv1a32(landmarks.joinToString("\n"))
    }

    /** 这段是不是结构指纹（供键解析用）。形态不对一律不认，避免把锚点里的字当成段。 */
    fun isStamp(segment: String): Boolean = SHAPE.matches(segment)

    /**
     * 单个 id 归一成「地标」。
     *
     * 三条拒绝，任一命中就当这一条不存在（不是当整屏不存在）：
     *  - 空串：绝大多数容器节点没有 id；
     *  - 超长 / 带空白：脏值，塞进集合会让指纹随日志抖动；
     *  - 抹完数字只剩 `*`：整个 id 就是个数，认不出是什么控件。
     */
    private fun landmark(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_ID) return null
        // 真树给的是后缀（`btn_ok`），调试通道与部分 ROM 给全名（`com.x:id/btn_ok`）。
        // 取最后一段让两种来源算出同一个指纹——否则同一屏在两条通道下是两个坑。
        val name = trimmed.substringAfterLast('/')
        if (name.isEmpty() || name.any { it.isWhitespace() }) return null
        val normalized = DIGITS.replace(name, "*")
        if (normalized.isEmpty() || normalized.all { it == '*' }) return null
        return normalized
    }

    /** 取 JSON 数组里每个节点的 `id`。字段名与 `AgentAccessibilityService.traverse` 一致。 */
    private fun idsOf(treeJson: String): List<String> {
        // 软转换：与 JsonSafe 同一条口径——JSON 里显式 null 不是数组，硬转会抛；
        // 这里拿到非数组就当「没有结构证据」。
        val arr = Json.parseToJsonElement(treeJson) as? JsonArray ?: return emptyList()
        val out = ArrayList<String>(arr.size)
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val p = obj["id"] as? JsonPrimitive ?: continue
            if (!p.isString) continue
            out.add(p.content)
        }
        return out
    }

    /**
     * FNV-1a 32bit，输出 8 位十六进制。
     *
     * 与 `FailureGuard.fnv1a64` 同一族，但这里刻意用 32 位：指纹要进键、要被人看见
     * （日志、坑图页），16 位十六进制会让键长到读不懂。32 位足够分开「同一 App 的几十屏」，
     * 碰撞的后果只是两屏并成一个坑——与今天「整个 App 一个坑」相比不是退步。
     */
    private fun fnv1a32(input: String): String {
        var hash = 0x811c9dc5.toInt()
        for (c in input) {
            hash = hash xor c.code
            hash *= 0x01000193
        }
        return hash.toUInt().toString(16).padStart(8, '0')
    }
}
