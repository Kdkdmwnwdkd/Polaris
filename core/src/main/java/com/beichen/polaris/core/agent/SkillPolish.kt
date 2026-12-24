package com.beichen.polaris.core.agent

import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.UserMessage

/**
 * §11.17.5 第七格：模型润色 /「改一改」——让模型改写一张**待收下**草稿的标题与步骤。
 *
 * ## 补的是哪一半
 *
 * 前六格把「起草 → 收下 → 进提示 → 落盘 → 合并删除 → 用中修正 / 置信度 / App 维度 →
 * 对话内卡片」都做通了，但起草出来的步骤是工具名逐条翻的模板，标题是目标原话的开头；
 * 用户觉得「太啰嗦 / 说法怪」时只能收下或不要。这一格补上 DSH-Go 卡上的「改一改」：
 * 用户写一句要求（可留空 = 默认润色），模型给一版**提案**，用户点「用这一版」才落回草稿。
 *
 * 本对象只做纯逻辑（零 Android、零状态；不进 `AppGraph`），模型调用在 `ui/SkillPolishRunner`：
 *
 * 1. **起草仍然零模型**：只有用户主动点「改一改」才发这一次请求；不自动润色、不在起草时
 *    调模型，也不因为改了字就把草稿变成「已收下」。
 * 2. **模型只能出提案，不能直接改状态**：解析结果是 [Rewrite.Changed] 后由界面展示，
 *    用户点「用这一版」才进 [SkillDraftBox.revise]；不点「用这一版」草稿一字不动。
 * 3. **输入先打码、输出再打码**：送进提示词的标题 / 目标 / 步骤 / 要求都过同一个
 *    [SkillDraft.scrub]（幂等）；模型回来的标题与每条步骤**再**过一遍——模型可能把
 *    占位符还原成具体值，也可能凭空写出卡号 / 金额 / 引号里的名字。
 * 4. **格式宁缺毋滥**：只认「标题：…」一行 + 编号 / 项目符号步骤；整段散文、没有标题、
 *    没有步骤一律 [Rewrite.Rejected]——不把解释文字当成步骤。步骤去重、封顶
 *    [SkillDraft.MAX_STEPS]、与现有完全一致时返回 [Rewrite.Same]（界面说「没改成」，
 *    不假装改过）。
 *
 * 零 Android、零依赖（只复用一个纯数据接口 [ChatMessage] 与 [SkillDraft.scrub]），
 * 全部纯函数，JVM 可直接断言。
 */
object SkillPolish {

    /** 用户「改一改」要求的上限（字符）：一句话就够，太长只会把模型带偏。 */
    const val INSTRUCTION_MAX: Int = 80

    /** 模型回复参与解析的最大字符数：再多也不是一张卡上的步骤。 */
    const val REPLY_MAX_CHARS: Int = 4000

    /** 要求留空时的默认口径（拼进提示词给模型看）。 */
    const val DEFAULT_ASK: String = "没有额外要求，按默认润色"

    // —— 面向用户的结果文案（runner / 对话框 / 日志共用一处，别各写一套） ——

    /** 本地模型档：与标题生成同一条规矩——不额外调模型，也不静默失败。 */
    const val TEXT_LOCAL: String = "本地模型档不额外调模型做润色；切到云端模型再试。草稿没动"

    /** 模型改完与现在完全一样。 */
    const val TEXT_SAME: String = "模型改完和现在一样，没有可用的改动；草稿没动"

    /** 模型回复不成步骤 / 没有标题。 */
    const val TEXT_UNUSABLE: String = "模型这次的回复不成步骤；草稿没动"

    /** 点「用这一版」后落回草稿。 */
    const val TEXT_APPLIED: String = "已改成这一版（草稿仍是待收下，收下之后才生效）"

    /** 点「用这一版」时草稿已经和提案一致。 */
    const val TEXT_UNCHANGED: String = "和现在一样，没有可改的"

    /** 点「用这一版」时草稿已过 30 天。 */
    const val TEXT_EXPIRED: String = "这张草稿已经过期了，没改成"

    /** 点「用这一版」时草稿已被收下（已进提示 / 试用），不能再改。 */
    const val TEXT_NOT_PENDING: String = "这张草稿已经不在待收下状态，不能再改"

    /** 点「用这一版」时草稿已被删 / 被并掉。 */
    const val TEXT_MISSING: String = "这张草稿已经不在了"

    /** 提案内容为空或不完整（防调用方没解析就传进来）。 */
    const val TEXT_INVALID: String = "改出来的内容不完整，没用这一版"

    /**
     * 写给模型的系统提示：只做「改写法」，不做「加操作」，只输出约定格式。
     *
     * 为什么第一行就把「不要新增没做过的操作」写死：模型很爱把「点击提交」扩成
     * 「确认订单 → 选择支付方式 → …」——那是它编出来的步骤，用户收下后照着走会点空。
     * 至于步骤里的敏感内容：这一层已经先打了码；提示里再要求写占位符，是少一半脏输出。
     */
    const val SYSTEM_PROMPT: String =
        "你是「北辰」的做法草稿编辑。用户会给你一张还没收下的做法草稿（标题、当时的目标原话、" +
            "按顺序的抽象步骤），以及一句修改要求。请按要求改写，让步骤更好懂、更可复用。" +
            "不要改变原来的操作顺序和含义，不要凭空增加没做过的操作；用户没提要求时只做润色" +
            "（写清楚、去掉重复、统一说法）。\n" +
            "输出格式（必须遵守）：\n" +
            "- 第一行写「标题：」加一个新标题（不超过 12 个字）。\n" +
            "- 之后每行一步，写成「1. 步骤」「2. 步骤」……，最多 8 步。\n" +
            "- 只输出标题和步骤，不要解释、不要前后缀、不要代码块。\n" +
            "- 步骤里不要出现具体数字、金额、人名、坐标或屏幕上的原文；需要留空的地方写" +
            "【{内容}】【{应用}】这样的占位符；不要使用引号。"

    /** 模型润色结果（已打码）。 */
    sealed interface Rewrite {
        /** 可用的一版新标题与新步骤（已过 scrub / 去重 / 封顶，且与现有不同）。 */
        data class Changed(val title: String, val steps: List<String>) : Rewrite

        /** 与现有标题和步骤完全一致：不假装改过。 */
        data object Same : Rewrite

        /** 没标题 / 没步骤 / 空回复：宁可不成，不把解释文字当步骤。 */
        data object Rejected : Rewrite
    }

    private val FENCE = Regex("""^\s*```""")
    private val TITLE_LINE = Regex("""^(?:标题|题目|名称|title)\s*[:：]\s*(.*)$""", RegexOption.IGNORE_CASE)
    private val STEP_LINE = Regex(
        """^(?:[-*•·]\s+|\d{1,2}\s*[.、)）:：]\s*|步骤\s*\d{1,2}\s*[:：.、]\s*|第\s*\d{1,2}\s*步\s*[:：.、]?\s*)(.+)$"""
    )
    private val EMPHASIS = charArrayOf('*', '_', '`')

    /**
     * 拼出发给模型的 messages：一条系统提示 + 一条用户消息（当前草稿 + 修改要求）。
     *
     * 所有字段在这里**再**过 [SkillDraft.scrub]（幂等）：即便调用方绕过草稿箱拿了未打码的
     * 对象进来，离开设备的副本也不带卡号 / 身份证 / 金额 / 引号里的值 / 4 位以上数字。
     * 步骤最多带 [SkillDraft.MAX_STEPS] 条，要求最多 [INSTRUCTION_MAX] 字；空要求换成
     * [DEFAULT_ASK]（提示词里始终有一句明确的话，不让模型猜「没说要求是什么意思」）。
     */
    fun messages(
        title: String,
        goal: String,
        steps: List<String>,
        instruction: String
    ): List<ChatMessage> {
        val cleanTitle = SkillDraft.scrub(title, SkillDraft.TITLE_MAX)
        val cleanGoal = SkillDraft.scrub(goal, SkillDraft.GOAL_MAX)
        val cleanSteps = steps.asSequence()
            .map { SkillDraft.scrub(it, SkillDraft.STEP_MAX) }
            .filter { it.isNotEmpty() }
            .take(SkillDraft.MAX_STEPS)
            .toList()
        val ask = SkillDraft.scrub(instruction, INSTRUCTION_MAX).ifEmpty { DEFAULT_ASK }
        val body = buildString {
            append("当前标题：").append(cleanTitle.ifEmpty { "（未命名）" }).append('\n')
            if (cleanGoal.isNotEmpty()) append("当时说：").append(cleanGoal).append('\n')
            append("当前步骤：")
            if (cleanSteps.isEmpty()) append("（空）")
            append('\n')
            cleanSteps.forEachIndexed { i, s -> append(i + 1).append(". ").append(s).append('\n') }
            append("用户要求：").append(ask)
        }
        return listOf(SystemMessage(SYSTEM_PROMPT), UserMessage(body))
    }

    /**
     * 解析模型回复成一版提案。
     *
     * 容忍常见的 Markdown 变体（代码围栏行、整行 `**加粗**`、标题前的 `#` / `**`、
     * `1.` / `1、` / `1)` / `- 一条` 这类列表标记、结尾多写的一句说明），但不猜格式：
     * 没有标题行、或没有任何步骤行，就返回 [Rewrite.Rejected]。
     *
     * 步骤与标题再走 [SkillDraft.scrub]（同输入口径）；步骤按出现顺序去重、
     * 封顶 [SkillDraft.MAX_STEPS]。清理后与 `wasTitle` / `wasSteps` 完全一致 → [Rewrite.Same]。
     */
    fun rewrite(reply: String, wasTitle: String, wasSteps: List<String>): Rewrite {
        if (reply.isBlank()) return Rewrite.Rejected
        var title: String? = null
        val steps = mutableListOf<String>()
        for (raw in reply.take(REPLY_MAX_CHARS).lineSequence()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || FENCE.containsMatchIn(trimmed)) continue
            if (trimmed.startsWith("#")) {
                val heading = trimmed.trimStart('#').trim().trim(*EMPHASIS).trim()
                val tm = TITLE_LINE.matchEntire(heading)
                if (tm != null) {
                    if (title == null) title = tm.groupValues[1]
                } else if (title == null && steps.isEmpty() && heading.isNotEmpty() &&
                    !heading.contains("步骤") && !heading.contains("做法")
                ) {
                    // 只有「还没出现任何步骤」时的第一个标题型 heading 才当标题；
                    // 「## 步骤」这种小标题不能被当成新标题。
                    title = heading
                }
                continue
            }
            val line = trimmed.trim(*EMPHASIS).trim()
            if (line.isEmpty()) continue
            val tm = TITLE_LINE.matchEntire(line)
            if (tm != null) {
                if (title == null) title = tm.groupValues[1]
                continue
            }
            val sm = STEP_LINE.matchEntire(line)
            if (sm != null) {
                val cleaned = SkillDraft.scrub(sm.groupValues[1].trim().trim(*EMPHASIS).trim(), SkillDraft.STEP_MAX)
                if (cleaned.isNotEmpty()) steps.add(cleaned)
            }
        }
        val cleanTitle = SkillDraft.scrub(title.orEmpty().trim(*EMPHASIS).trim(), SkillDraft.TITLE_MAX)
        val finalSteps = steps.distinct().take(SkillDraft.MAX_STEPS)
        if (cleanTitle.isEmpty() || finalSteps.isEmpty()) return Rewrite.Rejected
        return if (cleanTitle == wasTitle && finalSteps == wasSteps) Rewrite.Same
        else Rewrite.Changed(cleanTitle, finalSteps)
    }

    /** 点「用这一版」后的回执：按 [SkillDraftBox.revise] 的**结果**说，不按按钮说。 */
    fun applyText(result: SkillDraftBox.Revise): String = when (result) {
        is SkillDraftBox.Revise.Revised -> TEXT_APPLIED
        is SkillDraftBox.Revise.Unchanged -> TEXT_UNCHANGED
        is SkillDraftBox.Revise.Expired -> TEXT_EXPIRED
        is SkillDraftBox.Revise.NotPending -> TEXT_NOT_PENDING
        SkillDraftBox.Revise.Missing -> TEXT_MISSING
        SkillDraftBox.Revise.Invalid -> TEXT_INVALID
    }
}
