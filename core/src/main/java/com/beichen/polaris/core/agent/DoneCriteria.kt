package com.beichen.polaris.core.agent

import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.ToolMessage

/**
 * 完成判据：把「凭什么叫做完了」变成一个数据对象（总表 §11.21.8 ①）。
 *
 * ## 它补的是哪一段
 *
 * 一次任务跑完，界面上只有模型自己那句「已完成」。§11.8 引 Apple 的原话：`end_turn`
 * 与空 `tool_calls` 都不算完成，**完成必须是可检查的断言**。而在此之前，判据只活在
 * 模型的一句话里（计划摘要），既存不下、也判不了、更带不走——总表把它记成「还不是
 * 一个数据对象」。
 *
 * 所以这里只做三件事：**写得出**（[parse]）、**判得了**（[judge]）、**说得清**
 * （[Report.line]）。不做的事同样明确：不替模型决定该写什么判据，也不给「没核到」
 * 打圆场。
 *
 * ## 为什么判据必须能自动核
 *
 * 「做完了吗」如果由模型自己回答，就等于没有判据（§3.2：模型自报成功率 70–75%，
 * 实际 20–35%）。所以只认两类**观察**：
 *
 * | 类型 | 证据 | 例 |
 * |---|---|---|
 * | [Kind.SCREEN] | 本回合 `ui_tree` 读到的屏幕内容 | `出现：退款成功` |
 * | [Kind.TOOL] | 本回合某个工具调用成功 / 失败 | `工具成功：write_file` |
 *
 * 写在 `expect` 里的其他句子不会被丢掉，而是记为 `kind == null`——它是**人话**，
 * 只给人看，判定结果永远写「没法核对」。把看不懂的判据当「通过」是最坏的沉默：
 * 用户以为系统核过了。
 *
 * ## 三态，而且「没有证据」不是「没通过」
 *
 * | 结论 | 含义 | 界面上怎么说 |
 * |---|---|---|
 * | [Verdict.Met] | 见到了 | 判据都见到了 |
 * | [Verdict.Unmet] | 见到了**相反**的东西 | 最后读到的那一屏上没有「X」 |
 * | [Verdict.Unchecked] | 这一回合根本没有可用证据 | 没读到屏幕，「X」没法核对 |
 *
 * 把 [Verdict.Unchecked] 并进 [Verdict.Unmet] 会冤枉一次真的成功；并进 [Verdict.Met]
 * 就是伪造完成。两种都比不说话更坏，所以宁可单独报「没法核」。
 *
 * ## 为什么只认计划批准之后的观察
 *
 * 证据取自历史的**最后一条 `plan_propose` 之后**（[evidence]）。批准之前也读过屏——
 * 那几屏属于「探查阶段」，若拿它们当证据，`不出现：请输入支付密码` 这种判据会因为
 * 批准前那一屏没有验证码而凭空通过。
 *
 * 零 Android、纯函数：坏 JSON、空屏、失败读屏、跨轮残留都能在 JVM 上直接跑。
 */
object DoneCriteria {

    /** 一条判据最多占几行；再多用户不会看，也说明该拆任务。 */
    const val MAX_ITEMS: Int = 8

    /** 单条判据（含前缀）最长字符数。 */
    const val MAX_LEN: Int = 80

    /**
     * 给模型看的写法示例。
     *
     * 只在「被退回过一次」时出现在结果里——平时塞进 schema 会占掉本就紧张的
     * 提示词预算，而模型通常照着 description 就能写对。
     */
    const val EXAMPLE: String = "出现：退款成功\n不出现：请输入支付密码\n工具成功：write_file"

    /** 判据种类。`null` 见 [Criterion.kind]：那句是人话，核不了。 */
    enum class Kind { SCREEN, TOOL }

    /**
     * 一条判据。
     *
     * @param line 原文（去掉项目符号与序号后），回执里引用它，不做改写
     * @param kind 判定方式；`null` = 没法自动核对
     * @param value 文案或工具名
     * @param negate 仅对 [Kind.SCREEN] 有意义：要求「不出现」
     */
    data class Criterion(
        val line: String,
        val kind: Kind?,
        val value: String,
        val negate: Boolean = false
    ) {
        /** 去重键：同一条判据写两遍（`出现：退款成功` 与 `出现: 退款成功`）只留一条。 */
        val key: String
            get() = when (kind) {
                Kind.SCREEN -> "s" + (if (negate) "-" else "+") + norm(value)
                Kind.TOOL -> "t" + norm(value).lowercase()
                null -> "h" + norm(line).lowercase()
            }

        /** 给人看的一句话（回执里引用）。 */
        fun describe(): String = when (kind) {
            Kind.SCREEN -> if (negate) "屏幕上不出现「$value」" else "屏幕上出现「$value」"
            Kind.TOOL -> "「$value」这一回合成功"
            null -> "「$line」"
        }
    }

    /** 本回合的一条工具结局（[ok] = 业务成功，失败也算 false）。 */
    data class ToolRun(val name: String, val ok: Boolean)

    /**
     * 本回合可用的观察证据。
     *
     * [screens] 按时间顺序，只放**读成功**的 `ui_tree`：读屏失败不是「屏幕上没有」，
     * 把它当空屏会让 `不出现：X` 全部通过——一次无障碍没开就变成「都核过了」。
     */
    data class Evidence(
        val screens: List<String> = emptyList(),
        val tools: List<ToolRun> = emptyList()
    ) {
        val lastScreen: String? get() = screens.lastOrNull()
    }

    sealed interface Verdict {
        /** 见到了。 */
        data object Met : Verdict

        /** 见到了相反的东西；[why] 是完整的一句话，可直接拼进回执。 */
        data class Unmet(val why: String) : Verdict

        /** 这一回合没有可用证据。[why] 同样是一句完整的话。 */
        data class Unchecked(val why: String) : Verdict
    }

    data class Item(val criterion: Criterion, val verdict: Verdict)

    /** 一次判定。[items] 与输入判据同序、同数量（不合并、不静默丢弃）。 */
    data class Report(val items: List<Item>) {
        val total: Int get() = items.size
        val met: Int get() = items.count { it.verdict is Verdict.Met }
        val unmet: Int get() = items.count { it.verdict is Verdict.Unmet }
        val unchecked: Int get() = items.count { it.verdict is Verdict.Unchecked }

        /**
         * 回执那一行；没有判据时返回 null（**不打扰**：普通问答不该多一句）。
         *
         * 排序刻意是「不过 > 没核到 > 都见到」：用户最需要知道的是「没过」，
         * 而「都见到」只在确实全部核过时才说——`unchecked` 不算通过。
         */
        fun line(): String? {
            if (items.isEmpty()) return null
            val firstUnmet = items.firstOrNull { it.verdict is Verdict.Unmet }
            val firstUnchecked = items.firstOrNull { it.verdict is Verdict.Unchecked }
            val head = if (met == total) "判据都见到了（$total 条）" else "判据 $met/$total 条见到"
            val why = when {
                firstUnmet != null -> (firstUnmet.verdict as Verdict.Unmet).why
                firstUnchecked != null -> (firstUnchecked.verdict as Verdict.Unchecked).why
                else -> null
            }
            return if (why == null) head else "$head；$why"
        }
    }

    // —— 写得出 ——

    /**
     * 解析 `expect` 文本（一行一条）。
     *
     * 认的前缀（全角/半角冒号都行，前缀后可带冒号）：
     *
     * ```
     * 出现：退款成功          -> 屏幕上要出现这段话
     * 不出现：请输入支付密码   -> 屏幕上不该再出现
     * 工具成功：write_file    -> 这个工具这一回合成功过
     * ```
     *
     * 其余行不丢弃，记为 `kind == null`：写不清楚是模型的问题，但**沉默地改判**
     * 是我们的问题。
     */
    fun parse(raw: String?): List<Criterion> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Criterion>(4)
        val seen = HashSet<String>(4)
        for (rawLine in text.lines()) {
            val line = stripBullet(rawLine)
            if (line.isEmpty()) continue
            // 超长的一行不丢：丢掉等于「用户没提这条要求」，而它明明写了。
            // 记成「人话」并截断显示，回执会说「没法自动核对」——比沉默诚实。
            val c = if (line.length > MAX_LEN) {
                Criterion(line = line.take(MAX_LEN - 1) + "…", kind = null, value = line)
            } else {
                parseOne(line) ?: continue
            }
            if (seen.add(c.key)) out += c
            if (out.size >= MAX_ITEMS) break
        }
        return out
    }

    /** 单行解析；`null` 表示这行空得没有意义（例如只有前缀）。 */
    private fun parseOne(line: String): Criterion? {
        for ((prefix, kind) in PREFIXES) {
            if (!line.startsWith(prefix)) continue
            val rest = line.substring(prefix.length).trimStart('：', ':', ' ', '　').trim()
            if (rest.isEmpty()) return null
            val negate = prefix.contains("不出现")
            return Criterion(line = line, kind = kind, value = rest, negate = negate)
        }
        return Criterion(line = line, kind = null, value = line)
    }

    /**
     * 前缀表。**顺序即优先级**：长前缀必须先试，否则「不出现：X」会被
     * 「出现」先认走，negate 丢掉——判定方向反了，而且不报错。
     */
    private val PREFIXES: List<Pair<String, Kind>> = listOf(
        "屏幕上不出现" to Kind.SCREEN,
        "屏幕不出现" to Kind.SCREEN,
        "界面上不出现" to Kind.SCREEN,
        "不出现" to Kind.SCREEN,
        "屏幕上出现" to Kind.SCREEN,
        "屏幕出现" to Kind.SCREEN,
        "界面上出现" to Kind.SCREEN,
        "出现" to Kind.SCREEN,
        "工具成功" to Kind.TOOL,
        "工具" to Kind.TOOL,
    )

    /** 去掉 `1.` `-` `•` 之类的前缀，与计划步骤同一套清洗。 */
    private fun stripBullet(line: String): String {
        var s = line.trim()
        s = s.replaceFirst(Regex("^\\d{1,2}\\s*[.、)．]\\s*"), "")
        s = s.replaceFirst(Regex("^[-*•·]\\s*"), "")
        return s.trim()
    }

    // —— 判得了 ——

    /**
     * 从本回合历史里取证据。
     *
     * 只认**最后一条 `plan_propose` 之后**的观察：之前那几屏属于探查阶段，
     * 拿它当证据会让「不出现：X」因为批准前没看到 X 而凭空通过。
     *
     * @param history 本回合的完整消息流（`RealAgentLoop.send` 的返回值就是这个范围）
     */
    fun evidence(history: List<ChatMessage>, planTool: String = "plan_propose"): Evidence {
        val start = history.indexOfLast { it is ToolMessage && it.name == planTool }
        if (start < 0) return Evidence()
        val screens = ArrayList<String>(8)
        val tools = ArrayList<ToolRun>(8)
        for (i in start + 1 until history.size) {
            val m = history[i] as? ToolMessage ?: continue
            if (m.name.isEmpty()) continue
            tools += ToolRun(m.name, !m.isError)
            // 失败读屏不是「空屏」：不能进 screens（见 Evidence 的说明）。
            if (m.name == "ui_tree" && !m.isError && m.content.isNotBlank()) screens += m.content
        }
        return Evidence(screens, tools)
    }

    /** 按判据逐条判；与输入同序同数量。 */
    fun judge(criteria: List<Criterion>, evidence: Evidence): Report =
        Report(criteria.map { Item(it, verdictOf(it, evidence)) })

    private fun verdictOf(c: Criterion, ev: Evidence): Verdict = when (c.kind) {
        null -> Verdict.Unchecked("「${c.line}」是句人话，没法自动核对")

        Kind.TOOL -> {
            val runs = ev.tools.filter { it.name == c.value }
            when {
                runs.any { it.ok } -> Verdict.Met
                runs.isNotEmpty() -> Verdict.Unmet("「${c.value}」这一回合失败了")
                else -> Verdict.Unchecked("这一回合没调用「${c.value}」")
            }
        }

        Kind.SCREEN -> screenVerdict(c, ev)
    }

    private fun screenVerdict(c: Criterion, ev: Evidence): Verdict {
        val screens = ev.screens
        if (screens.isEmpty()) {
            return Verdict.Unchecked(
                if (c.negate) "这一回合没读到屏幕，「${c.value}」是不是还在没法核对"
                else "这一回合没读到屏幕，「${c.value}」没法核对"
            )
        }
        val last = screens.last()
        return if (!c.negate) {
            when {
                // 出现过就算见到：成功提示常常一闪而过，后面翻页就没了。
                // 用「最后一屏」判会出现「明明显示过退款成功，却报没过」。
                screens.any { it.contains(c.value) } -> Verdict.Met
                else -> Verdict.Unmet("最后读到的那一屏上没有「${c.value}」")
            }
        } else {
            when {
                last.contains(c.value) -> Verdict.Unmet("最后读到的那一屏上仍有「${c.value}」")
                // 早先有、最后没有 = 已经消失，判据成立（例如验证码框已经关掉）。
                else -> Verdict.Met
            }
        }
    }

    /** 归一：折叠空白、去首尾——模型多打一个空格不该算另一条判据。 */
    private fun norm(s: String): String =
        s.trim().replace(Regex("\\s+"), " ")
}
