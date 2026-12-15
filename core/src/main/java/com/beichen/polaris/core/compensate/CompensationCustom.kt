package com.beichen.polaris.core.compensate

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * §11.20.5：**用户自己写的补偿路径**——覆盖内置九类管不到的境外支付与订阅。
 *
 * ## 为什么必须让用户写
 *
 * 内置规则只收「全行业通用、能说死」的动作（转账 24 小时、聊天消息 2 分钟），
 * 其余一律写明「没有确定期限」——因为编一个期限比没有更坏：用户会照着它去撤，
 * 点开时入口早没了。但「订阅自动续费 / 境外支付」恰恰是每个平台各说各话的一类：
 * 取消期限从「随时」到「提前 30 天」都有，App 里也查不到一条统一规则。
 * 上一版把这条记成了「仍未做（各家差异大，硬写就是编）」。唯一诚实的来源就是**人**：
 * 用户自己写清楚自己的平台怎么撤、找谁、多久内。
 *
 * ## 三条口径（每条都对着一种「不报错、只是悄悄说错」）
 *
 * | 口径 | 写歪了会怎样 |
 * |---|---|
 * | **只补充、不替换内置（更具体才接管）** | 用户写「付款」想顶掉内置、或写「订阅」抢在「确认订单」前面，内置九类反而没了补偿路径 |
 * | **动作词至少 2 个字 + 信息页排除词** | 写一个「订」字，屏幕上「订阅记录 / 订阅管理」全被记成一次出边界动作 |
 * | **期限只能写 1 分钟～30 天，留空=没有确定期限** | 乱写的期限会变成倒计时，用户按它去撤却早过期；留空不许被当成 0 分钟已过期 |
 *
 * 校验、解析、净化都在这里（零 Android）；存储 [CompensationCustomBook] 只管落盘，
 * 界面只管把 `AddResult.Rejected.reason` 原样显示——两边不各写一套规则。
 */
@Serializable
data class CustomCompensation(
    /** 按钮上出现的动作词（至少两个字）。匹配前小写、去空白。 */
    val word: String,
    /** 怎么撤，一句话。 */
    val how: String,
    /** 找谁：对方 / 商户 / 平台客服 / 银行——不许只写「客服」。 */
    val who: String,
    /** 多久内有效；0 = 没有确定期限（[Compensation.NO_WINDOW]）。 */
    val windowMs: Long = 0L
)

object CompensationCustom {

    /** 最多存几条：人工表要能一眼扫完，30 条够覆盖常见订阅与境外服务。 */
    const val MAX_RULES = 30

    const val MIN_WORD_CHARS = 2
    const val MAX_WORD_CHARS = 16
    const val MIN_HOW_CHARS = 4
    const val MAX_HOW_CHARS = 100
    const val MIN_WHO_CHARS = 2
    const val MAX_WHO_CHARS = 40

    /** 自定义期限的下限与上限：1 分钟 ~ 30 天。 */
    const val MIN_WINDOW_MS: Long = 60_000L
    const val MAX_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000

    /**
     * 信息页排除词：动作文案里带这些词时不算出边界动作（点「订阅管理 / 订阅记录」
     * 不是订阅，点「取消订阅」是在撤不是在订）。内置规则各自写过一份；用户规则
     * 没法逐条填排除词，统一用这张最保守的噪音表。
     */
    private val NOISE = listOf(
        "教程", "说明", "记录", "详情", "进度", "规则", "政策", "客服",
        "列表", "帮助", "攻略", "怎么", "如何", "管理", "设置", "取消"
    )

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /** 期限解析结果：要么毫秒数（0 = 没有确定期限），要么一句拒收理由。 */
    sealed class WindowResult {
        data class Ok(val ms: Long) : WindowResult()
        data class Rejected(val reason: String) : WindowResult()
    }

    /** 新增结果：要么给出新表，要么给出拒收理由（界面原样显示）。 */
    sealed class AddResult {
        data class Ok(val rules: List<CustomCompensation>) : AddResult()
        data class Rejected(val reason: String) : AddResult()
    }

    internal fun keyOf(word: String): String = Compensation.normalize(word)

    /**
     * 解析「多久内」。留空 = 没有确定期限（0，不是永久，也不是 0 分钟）。
     *
     * 只认整数 + 「分钟 / 小时 / 天」三种单位：`30分钟`、`24小时`、`7天`。
     * 不接受小数（`1.5小时` 容易被读成 1 小时还是 90 分钟说不清）、负数、
     * 0 与超过 30 天的值——不写「永久」，因为任何平台规则都可能改。
     */
    fun parseWindow(raw: String): WindowResult {
        val s = raw.trim()
        if (s.isEmpty()) return WindowResult.Ok(Compensation.NO_WINDOW)
        val m = Regex("""^(\d+)\s*(分钟|小时|天)$""").matchEntire(s)
            ?: return WindowResult.Rejected("期限写成「30分钟」「24小时」「7天」这样；留空表示没有确定期限")
        val n = m.groupValues[1].toLongOrNull()
            ?: return WindowResult.Rejected("期限数字太大了")
        val unit = m.groupValues[2]
        val maxN = when (unit) {
            "分钟" -> MAX_WINDOW_MS / 60_000L
            "小时" -> MAX_WINDOW_MS / 3_600_000L
            else -> MAX_WINDOW_MS / 86_400_000L
        }
        if (n <= 0L) return WindowResult.Rejected("期限至少 1 分钟")
        if (n > maxN) return WindowResult.Rejected("期限最多 30 天")
        val ms = when (unit) {
            "分钟" -> n * 60_000L
            "小时" -> n * 3_600_000L
            else -> n * 86_400_000L
        }
        return WindowResult.Ok(ms)
    }

    /** 期限的人话写法，给列表看。 */
    fun windowText(ms: Long): String =
        if (ms == Compensation.NO_WINDOW) "没有确定期限，越早越好"
        else "${Compensation.span(ms)}内"

    /** 校验一条规则；通过返回 null，否则返回给人看的理由。 */
    fun check(
        word: String,
        how: String,
        who: String,
        windowMs: Long,
        existing: List<CustomCompensation>
    ): String? {
        val shown = word.trim()
        if (shown.isEmpty()) return "先写一个动作词（按钮上会出现的字）"
        val key = keyOf(shown)
        if (key.length < MIN_WORD_CHARS) {
            return "动作词至少 $MIN_WORD_CHARS 个字——太短会到处命中，清单就不准了"
        }
        if (shown.length > MAX_WORD_CHARS) {
            return "动作词最多 $MAX_WORD_CHARS 个字，写长了不会跟按钮文字对上"
        }
        // 只补充、不替换内置：同长度或更短的词不许盖掉内置；只有严格更具体（如「境外支付」比「支付」长）
        // 才允许接管那一个短语，其余场景仍按内置规则。
        Compensation.of(shown)?.let { built ->
            val builtHit = built.anyOf.filter { shown.contains(it) }.maxOfOrNull { it.length } ?: 0
            if (key.length <= builtHit) {
                return "内置规则已经覆盖「${built.label}」这类动作；这里只补内置没有的，或写得比它更具体（比如「境外支付」）"
            }
        }
        val h = how.trim()
        if (h.isEmpty()) return "写一句怎么撤（点哪里、找什么入口）"
        if (h.length < MIN_HOW_CHARS) return "怎么撤至少 $MIN_HOW_CHARS 个字，太短了照着做不了"
        if (h.length > MAX_HOW_CHARS) return "怎么撤最多 $MAX_HOW_CHARS 个字"
        val w = who.trim()
        if (w.isEmpty()) return "写清找谁（对方 / 商户 / 平台客服 / 银行）"
        if (w.length < MIN_WHO_CHARS) return "找谁至少写 $MIN_WHO_CHARS 个字"
        if (w.length > MAX_WHO_CHARS) return "找谁最多 $MAX_WHO_CHARS 个字"
        if (w == "客服" || w == "联系客服" || w == "找客服") {
            return "只写「客服」等于没说——写清是商户、平台客服、银行还是对方"
        }
        if (windowMs != Compensation.NO_WINDOW &&
            (windowMs < MIN_WINDOW_MS || windowMs > MAX_WINDOW_MS)
        ) {
            return "期限只能写 1 分钟到 30 天之间"
        }
        if (existing.any { keyOf(it.word) == key }) {
            return "「$shown」已经有一条规则了；要改先把它删掉"
        }
        if (existing.size >= MAX_RULES) return "最多存 $MAX_RULES 条规则；先删掉用不上的"
        return null
    }

    /** 往表里加一条（界面与 [CompensationCustomBook] 共用同一个入口）。 */
    fun add(
        existing: List<CustomCompensation>,
        word: String,
        how: String,
        who: String,
        rawWindow: String
    ): AddResult {
        val parsed = parseWindow(rawWindow)
        if (parsed is WindowResult.Rejected) return AddResult.Rejected(parsed.reason)
        val ms = (parsed as WindowResult.Ok).ms
        check(word, how, who, ms, existing)?.let { return AddResult.Rejected(it) }
        return AddResult.Ok(existing + CustomCompensation(word.trim(), how.trim(), who.trim(), ms))
    }

    /** 按动作词删一条；没有对应条目时原样返回（界面据此判断要不要刷新）。 */
    fun remove(existing: List<CustomCompensation>, word: String): List<CustomCompensation> {
        val key = keyOf(word)
        return existing.filterNot { keyOf(it.word) == key }
    }

    /**
     * 转成 [Compensation.Rule] 交给账本判定。
     *
     * id 前缀 `user:` 与内置规则区分开；[Compensation.Rule.notWith] 统一用噪音表。
     * 坏条目（太短 / 空内容 / 期限越界）在这里静默跳过：规则表可能被手改过，
     * 跳过一条比整表失效好。
     */
    fun toRules(rules: List<CustomCompensation>): List<Compensation.Rule> =
        rules.mapNotNull { c ->
            val word = c.word.trim()
            val key = keyOf(word)
            val how = c.how.trim()
            val who = c.who.trim()
            val ms = c.windowMs
            if (key.length < MIN_WORD_CHARS || key.length > MAX_WORD_CHARS) return@mapNotNull null
            if (how.length < MIN_HOW_CHARS || who.length < MIN_WHO_CHARS) return@mapNotNull null
            if (ms != Compensation.NO_WINDOW && (ms < MIN_WINDOW_MS || ms > MAX_WINDOW_MS)) return@mapNotNull null
            Compensation.Rule(
                id = "user:$key",
                label = word,
                anyOf = listOf(key),
                notWith = NOISE,
                how = how,
                who = who,
                windowMs = ms
            )
        }

    /**
     * 净化：读盘 / 手动改文件都过这一道。
     *
     * 逐条按 [check] 过（同时完成去重、长度、条数上限、内置不冲突），坏条目**跳过**，
     * 上限之外的多余条目直接忽略。
     */
    fun sanitize(raw: List<CustomCompensation>): List<CustomCompensation> {
        val out = ArrayList<CustomCompensation>()
        for (r in raw) {
            val word = r.word.trim()
            val how = r.how.trim()
            val who = r.who.trim()
            if (check(word, how, who, r.windowMs, out) != null) continue
            out += CustomCompensation(word, how, who, r.windowMs)
        }
        return out
    }

    fun decodeOrNull(text: String?): List<CustomCompensation>? {
        if (text.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<List<CustomCompensation>>(text) }.getOrNull()
    }

    fun decode(text: String?): List<CustomCompensation> = sanitize(decodeOrNull(text).orEmpty())

    fun encode(rules: List<CustomCompensation>): String = json.encodeToString(sanitize(rules))
}
