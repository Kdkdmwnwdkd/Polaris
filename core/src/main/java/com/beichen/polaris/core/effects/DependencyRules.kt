package com.beichen.polaris.core.effects

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * §11.21.4 ④：**语义依赖的人工表**——用户自己写「这个动作还会顺带怎样」。
 *
 * ## 为什么需要用户来写
 *
 * 内置规则表能覆盖全行业通用的连带影响（卸载丢登录态、退款丢优惠券），但
 * 「卸载微信 → 小程序登录态没了」这种事，**系统里没有任何可查的事实**：
 * 不是权限、不是系统角色、也不在任何 PackageManager 能读到的接口里。上一轮做
 * 「系统角色」时已经改判过：观察积累这条路也走不通——绝大多数连带影响要等用户
 * 几天后打开另一个 App 才发作，观不到、也推不出。剩下的唯一来源就是**人**。
 *
 * 所以把这张表从「开发者写死在代码里」变成「用户自己也能往上面加一条」：
 * 写一句动作词、写几条后果，存在本机，审批卡 / 计划卡片 / 执行日志三处自然带上。
 *
 * ## 三条口径（每条都对着一种「不报错、只是悄悄说错」）
 *
 * | 口径 | 写歪了会怎样 |
 * |---|---|
 * | **只补充、不替换内置规则** | 用户写「卸载微信」一条，内置的「登录态失效、草稿丢失」反而全消失——最具体优先把内置的顶掉了 |
 * | **动作词至少 2 个字** | 写一个「退」字，屏幕上任何带「退」的按钮都弹这句后果；误报三次以后真实提示也没人看 |
 * | **只对非只读动作生效（沿用 [Effects.of]）** | 搜索框里打「卸载微信」，结果弹一句后果 |
 *
 * 校验与净化都在这里（零 Android），存储 [DependencyBook] 只管落盘，
 * 界面只管把 `AddResult.Rejected.reason` 原样显示——两边不各写一套规则。
 */
@Serializable
data class DependencyRule(
    /** 动作里出现的词（按钮文案 / 计划步骤里的字），匹配前与 [Effects] 同一套归一。 */
    val action: String,
    /** 「还会顺带」的后果短语，顺序即展示顺序。 */
    val effects: List<String> = emptyList()
)

object DependencyRules {

    /** 最多存几条：人工表要能一眼扫完，30 条已经够覆盖常见 App。 */
    const val MAX_RULES = 30

    /** 动作词最短长度：太短会到处命中，把功能变成噪音。 */
    const val MIN_ACTION_CHARS = 2

    /** 动作词最长长度：写长了按钮上不会出现这几个字，规则永远不会响。 */
    const val MAX_ACTION_CHARS = 24

    /** 一条规则最多几条后果：再多就没人读了。 */
    const val MAX_EFFECTS = 8

    /** 每条后果最长字数：够说清一件事，又不至于撑爆审批卡。 */
    const val MAX_EFFECT_CHARS = 40

    /**
     * 信息页排除词：动作文案里带这些词时**不算动作**（点「退款详情 / 退款说明 / 退款记录」
     * 不是退款）。内置规则各自写过一份；用户规则没法逐条填排除词，统一用这张最保守的
     * 噪音表——宁可漏报一次，也别在点开说明页时弹一句后果。
     */
    private val NOISE = listOf(
        "教程", "说明", "记录", "详情", "进度", "规则", "政策", "客服",
        "列表", "帮助", "攻略", "怎么", "如何"
    )

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /** 新增结果：要么给出新表，要么给出拒收理由（界面原样显示）。 */
    sealed class AddResult {
        data class Ok(val rules: List<DependencyRule>) : AddResult()
        data class Rejected(val reason: String) : AddResult()
    }

    /**
     * 把界面里那段多行文本拆成后果短语。
     *
     * 认「换行」与「、」两种分隔：界面的占位提示写「一行一条」，但用户习惯性会写
     * 「运费险用掉、优惠券不退」——只认换行会把整句当一条，读着像没拆。
     * **不拆中英文逗号**：后果本身常带逗号（「先扣回，再退回」），拆了会变成两条半句。
     */
    fun parseEffects(raw: String): List<String> =
        raw.split('\n', '、')
            .map { it.trim().trimStart('-', '·', '•').trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /**
     * 动作词的匹配键：小写 + 去掉全部空白，与 [Effects.of] 的归一完全一致。
     *
     * 两条都是同一表达式而没有互调：`Effects.normalize` 是私有的，而这里需要
     * 可测试的键来做去重；行为由 `DependencyRulesTest` 里「带空格的动作词也能命中」钉住。
     */
    internal fun keyOf(action: String): String =
        action.trim().lowercase().replace(Regex("""\s+"""), "")

    /** 校验一条规则；通过返回 null，否则返回给人看的理由。 */
    fun check(action: String, effects: List<String>, existing: List<DependencyRule>): String? {
        val shown = action.trim()
        if (shown.isEmpty()) return "先写一个动作词（按钮上或计划步骤里出现的字）"
        val key = keyOf(shown)
        if (key.length < MIN_ACTION_CHARS) {
            return "动作词至少 $MIN_ACTION_CHARS 个字——太短会到处命中，提示就不准了"
        }
        if (shown.length > MAX_ACTION_CHARS) {
            return "动作词最多 $MAX_ACTION_CHARS 个字，写长了不会跟按钮文字对上"
        }
        val clean = effects.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return "至少写一条会顺带发生什么"
        if (clean.size > MAX_EFFECTS) return "一条规则最多 $MAX_EFFECTS 条后果"
        clean.firstOrNull { it.length > MAX_EFFECT_CHARS }?.let {
            return "每条后果最多 $MAX_EFFECT_CHARS 个字：${it.take(12)}…"
        }
        if (existing.any { keyOf(it.action) == key }) {
            return "「$shown」已经有一条规则了；要改先把它删掉"
        }
        if (existing.size >= MAX_RULES) return "最多存 $MAX_RULES 条规则；先删掉用不上的"
        return null
    }

    /** 往表里加一条（界面与 [DependencyBook] 共用同一个入口）。 */
    fun add(existing: List<DependencyRule>, action: String, rawEffects: String): AddResult {
        val effects = parseEffects(rawEffects)
        check(action, effects, existing)?.let { return AddResult.Rejected(it) }
        return AddResult.Ok(existing + DependencyRule(action.trim(), effects))
    }

    /** 按动作词删一条；没有对应条目时原样返回（界面据此判断要不要刷新）。 */
    fun remove(existing: List<DependencyRule>, action: String): List<DependencyRule> {
        val key = keyOf(action)
        return existing.filterNot { keyOf(it.action) == key }
    }

    /**
     * 转成 [Effects.Rule] 交给规则引擎。坏条目（太短 / 空后果）在这里静默跳过：
     * 人工表是用户写的，可能被手改过，跳过一条比整表失效好。
     *
     * 后果统一记 [Effects.Kind.LOSES]：用户写的后果不分「坏了 / 花了 / 丢了」，
     * 统一排在内置的 BREAKS/SPENDS 之后；同 Kind 的稳定排序保留用户写的顺序。
     */
    fun toRules(rules: List<DependencyRule>): List<Effects.Rule> =
        rules.mapNotNull { d ->
            val key = keyOf(d.action)
            val effects = d.effects.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (key.length < MIN_ACTION_CHARS || key.length > MAX_ACTION_CHARS || effects.isEmpty()) {
                return@mapNotNull null
            }
            Effects.Rule(
                id = "user:$key",
                anyOf = listOf(key),
                notWith = NOISE,
                effects = effects.take(MAX_EFFECTS).map { Effects.Effect(it, Effects.Kind.LOSES) }
            )
        }

    /**
     * 净化：读盘 / 手动导入 / 备份恢复都过这一道。
     *
     * 逐条按 [check] 过（同时完成去重、长度、条数上限），坏条目**跳过而不是截断**——
     * 半截后果（被剪掉一半的短语）比没有更误导。上限之外的多余条目直接忽略。
     */
    fun sanitize(raw: List<DependencyRule>): List<DependencyRule> {
        val out = ArrayList<DependencyRule>()
        for (r in raw) {
            val action = r.action.trim()
            val effects = r.effects.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (check(action, effects, out) != null) continue
            out += DependencyRule(action, effects)
        }
        return out
    }

    /** 解析落盘文本；不是合法 JSON 数组返回 null（调用方据此回退 `.bak`）。 */
    fun decodeOrNull(text: String?): List<DependencyRule>? {
        if (text.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<List<DependencyRule>>(text) }.getOrNull()
    }

    /** 解析并净化；坏文件当空表（不崩、不挡住对话）。 */
    fun decode(text: String?): List<DependencyRule> =
        sanitize(decodeOrNull(text).orEmpty())

    fun encode(rules: List<DependencyRule>): String = json.encodeToString(sanitize(rules))

    /**
     * 备份恢复用的合并：**本机已有的动作词优先保留，包里多出来的补进来**。
     *
     * 与坑图 / 判据库同一条语义——两台机器各自写的表是各自的经验，覆盖会抹掉本机写的；
     * 但同动作词也不把两边的后果拼在一起（可能重复或口径不一致），保留本机那条即可。
     * 返回值是合并后的整表（再走一遍上限净化）。
     */
    fun merge(local: List<DependencyRule>, incoming: List<DependencyRule>): List<DependencyRule> {
        val keys = local.map { keyOf(it.action) }.toSet()
        return sanitize(local + incoming.filter { keyOf(it.action) !in keys })
    }
}
