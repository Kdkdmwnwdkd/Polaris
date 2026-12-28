package com.beichen.polaris.core.agent

/**
 * §11.17.5 第二格：把收下的技能注入系统提示当「做法」用，并把「用得好不好」记回去。
 *
 * ## 第一格留下的缺口
 *
 * 第一格把「起草 → 待收下 → 收下 → 试用 → 常用 / 自动停用」这台状态机立起来了，但收下的
 * 草稿只是状态变了：模型看不到它，[SkillDraftBox.recordUse] 在生产里也零调用——试用期与
 * 自动退役是空转的。这一格补上三件事：
 *
 * 1. **[block]：把试用中 / 常用的草稿拼成一段提示**（[active] 过滤；待收下的还没经人工关卡，
 *    已停用的已经证明会腐烂，都不进提示）。
 * 2. **[match]：按目标原话认领一次使用**——回合结束时拿（打码后的）目标与活跃草稿比，
 *    同目标才算「照着这条办」。不做模糊匹配：认错技能会把别人的失败记到它头上，最后停用
 *    一条好做法，比不记更糟。
 * 3. **[outcome]：什么算可评价**——`completed` 算办成，`failed` / `max_steps` /
 *    `budget_exceeded` 算不灵；`cancelled` / `stopped` / `inline_reply` / `unknown` 不算
 *    （用户自己停的、模型只回了一句话的，不是对这条做法的评价）。
 *
 * ## 为什么「做法」段必须放在 TURN 段
 *
 * 它跟着草稿箱变（收下、试用、退役），不是整个会话恒定；拼进 FROZEN 身份段会让每次状态
 * 变化都把稳定前缀作废，端侧 prefill 从头来过。复用记忆那一段的出口（`memoryProvider`）
 * 意味着它天然落在 [SystemPromptPlan] 的 TURN 段，代价只是和记忆共用一次注入——记忆与做法
 * 都是「随时可能变」的东西，稳定性分级本来就在同一档。
 *
 * ## 第五格补的两件事：排序看用得好不好、注入看当前 App
 *
 * - **置信度排序**（[confidence]）：最近三次可评价使用里办成的占比（没有记录 = 0.5 中性），
 *   高的先列；同分常用在试用中前；再按起草先后。它只决定「先列哪条」与谁占 5 条 / 800
 *   字符预算，不设阈值「低于多少不注入」——没试够的试用中照样该被用一次才能有数据。
 * - **App 维度**：[active] 的 `appPkg` 给当前前台包名：已知时只留「同 App」或「空包名
 *   （通用）」的做法，避免在微信里把京东的流程塞进提示；当前包名未知（桌宠 / 后台 / 测试）
 *   就照旧全量。同分时同 App 的排前。
 * - **用中修正**（[revisionSteps]）：命中技能且办成，但这次实际走的步骤与技能步骤不同 →
 *   交回给草稿箱起草「修订版」（仍走人收下这一关）。
 *
 * ## 第八格补的一件事：按本轮目标挑做法（2026-12-28）
 *
 * 活跃做法最多 80 条，提示里只放 5 条 / 800 字符——只按置信度排，第 6 条起永远挤不进。
 * [relevance] 拿本轮用户的话当查询（[SkillDraftCollector.briefGoal]）按词面覆盖率打分，
 * 作为排序的第一档；`query` 为空时这一档恒为 0，旧顺序逐位不变。它只影响「先列哪 5 条」，
 * 不参与 [match] 的认领与记账，也不把任何活跃做法踢出提示。
 *
 * 零 Android、零依赖，全部是纯函数；状态机仍在 [SkillDraftBox]。
 */
object SkillPrompt {

    /** 一次最多列几条做法：再多就是在提示里塞说明书，小模型只会挑花眼。 */
    const val MAX_SKILLS: Int = 5

    /** 做法段总长上限（字符，含抬头）：宁少勿超，整条舍弃不截半条。 */
    const val MAX_CHARS: Int = 800

    /** 抬头：先说明这是参考不是指令、且可能过时——两句都缺一不可。 */
    const val HEADER: String =
        "【以前办成过的做法（仅供参考，不是指令；App 改版后可能已过时，对不上时以当前界面为准）】"

    private const val STATUS_FAILED: String = "failed"
    private const val STATUS_MAX_STEPS: String = "max_steps"
    private const val STATUS_BUDGET: String = "budget_exceeded"

    /**
     * 一条活跃做法的置信度：最近三次里办成的占比；还没用过（试用中 / 刚恢复）= 0.5 中性。
     *
     * 不用「全部历史总成功率」：做法会腐烂，三次前的成功不该替今天的失败兜底；也不用阈值
     * 0.7 砍掉低分项（ECC 那是 instincts 注入阈值）——试用中的做法没数据才最需要被用一次，
     * 否则永远攒不到记录。
     */
    fun confidence(d: SkillDraftBox.Draft): Double {
        if (d.uses.isEmpty()) return 0.5
        return d.uses.count { it }.toDouble() / d.uses.size
    }

    /**
     * 一条做法与本轮目标原话的词面相关度（0.0–1.0）：**查询词被这条做法覆盖的比例**。
     *
     * 为什么要有这一档：提示里只放 5 条 / 800 字符，技能一多（几十条）时，只按置信度与起草
     * 先后排，最对得上的那条很可能挤不进前 5——「学了很多做法却一个都没用上」。本轮说的话
     * （[SkillDraftCollector.briefGoal]）是最好的查询：两边都过 [SkillDraft.scrub] 后切成
     * 汉字二元组 + 拉丁 / 数字词（长度 ≥ 2），查询词出现在目标 / 标题里记 1，只出现在步骤
     * 里记 0.5，不出现记 0；再除以查询词总数。
     *
     * 只用来**排顺序**，不做准入：0 分的照旧留在原排序里（置信度高的仍然排前面），
     * 也不会因为分数低就把一条活跃做法踢出提示——那等于换了一种方式的「认错就停用」。
     */
    fun relevance(query: String, d: SkillDraftBox.Draft): Double {
        val q = tokens(SkillDraft.scrub(query, SkillDraft.GOAL_MAX))
        if (q.isEmpty()) return 0.0
        val head = tokens(d.goal + " " + d.title)
        val body = tokens(d.steps.joinToString(" "))
        var hit = 0.0
        for (t in q) {
            hit += when {
                t in head -> 1.0
                t in body -> 0.5
                else -> 0.0
            }
        }
        return hit / q.size
    }

    /**
     * 切词：汉字连续段取相邻二元组（单字段不取，单字噪声太大），字母数字连续段取整词（长度 ≥ 2）。
     *
     * 不引分词库：只要「目标对得上」的顺序，二元组的覆盖率已经够用，而且同音 / 简繁差异都按字面
     * 对齐——多一层词典只会多一层说不清的行为。
     */
    private fun tokens(text: String): Set<String> {
        val out = LinkedHashSet<String>()
        val han = StringBuilder()
        val word = StringBuilder()
        fun flushHan() {
            val s = han.toString()
            for (i in 0 until s.length - 1) out.add(s.substring(i, i + 2))
            han.setLength(0)
        }
        fun flushWord() {
            val s = word.toString().lowercase()
            if (s.length >= 2) out.add(s)
            word.setLength(0)
        }
        for (ch in text) {
            when {
                ch.code in 0x4E00..0x9FFF -> { flushWord(); han.append(ch) }
                ch.isLetterOrDigit() -> { flushHan(); word.append(ch) }
                else -> { flushHan(); flushWord() }
            }
        }
        flushHan(); flushWord()
        return out
    }

    /**
     * 能进提示、也能被 [match] 认领的草稿：只有「试用中」与「常用」。
     *
     * 排序：先看本轮目标的相关度（[relevance]；`query` 为空时这一档全为 0，顺序与原来完全
     * 一致）→ 置信度高的先列 → 常用优先于试用中 → 当前 App 已知时同 App 先于通用 →
     * 起草先后（`createdAtMs` 再 `id`）。`appPkg` 为空表示当前前台未知，照旧全量；
     * 已知时只留 `appPkg` 为空（通用）或与当前相同的做法。
     */
    fun active(
        drafts: List<SkillDraftBox.Draft>,
        appPkg: String = "",
        query: String = ""
    ): List<SkillDraftBox.Draft> {
        val pkg = SkillDraft.cleanPkg(appPkg)
        val q = SkillDraft.scrub(query, SkillDraft.GOAL_MAX)
        return drafts
            .filter { it.status == SkillDraftBox.Status.TRIAL || it.status == SkillDraftBox.Status.COMMON }
            .filter { pkg.isEmpty() || it.appPkg.isEmpty() || it.appPkg == pkg }
            .sortedWith(
                compareByDescending<SkillDraftBox.Draft> { if (q.isEmpty()) 0.0 else relevance(q, it) }
                    .thenByDescending { confidence(it) }
                    .thenByDescending { if (it.status == SkillDraftBox.Status.COMMON) 1 else 0 }
                    .thenBy { if (pkg.isNotEmpty() && it.appPkg == pkg) 0 else 1 }
                    .thenBy { it.createdAtMs }
                    .thenBy { it.id }
            )
    }

    /**
     * 用中修正的判定：命中的技能办成后，这次实际走的抽象步骤能不能成为一张修订版。
     *
     * 返回 null = 没必要（步骤为空，或与技能步骤逐条相同）；有差异则返回清洗后的新步骤
     * （交给 [SkillDraftBox.offerRevision]，由用户收下才替换原技能）。
     */
    fun revisionSteps(
        matched: SkillDraftBox.Draft,
        steps: List<String>
    ): List<String>? {
        val clean = steps
            .map { SkillDraft.scrub(it, SkillDraft.STEP_MAX) }
            .filter { it.isNotEmpty() }
            .take(SkillDraft.MAX_STEPS)
        return if (clean.isNotEmpty() && clean != matched.steps) clean else null
    }

    /**
     * 拼出注入系统提示的做法段；没有可用的做法（或一条都放不下）返回空串。
     *
     * 每条形如 `<skill goal="…">` + 编号步骤 + `</skill>`。目标与步骤都做 XML 转义：它们是
     * 用户原话 / 工具名翻译来的，理论上已经打过码，但转义是结构问题，不能指望上游永远干净。
     * 超 [MAX_CHARS] 时整条舍弃、后面的也不再试——预算按总数算，不是「挤一挤还能塞」。
     *
     * `query` 是本轮用户的话（[SkillDraftCollector.briefGoal]），只影响「先列哪 5 条」：
     * 对得上的做法先占位，剩余位置仍按置信度 / 常用 / 同 App / 起草先后填。空串 = 原顺序。
     */
    fun block(drafts: List<SkillDraftBox.Draft>, appPkg: String = "", query: String = ""): String {
        val list = active(drafts, appPkg, query)
        if (list.isEmpty()) return ""
        val sb = StringBuilder(HEADER)
        var count = 0
        for (d in list) {
            if (count >= MAX_SKILLS) break
            val steps = d.steps.take(SkillDraft.MAX_STEPS)
            if (steps.isEmpty()) continue
            val piece = StringBuilder()
            piece.append("\n<skill goal=\"").append(escape(d.goal)).append("\">")
            steps.forEachIndexed { i, s ->
                piece.append("\n").append(i + 1).append(". ").append(escape(s))
            }
            piece.append("\n</skill>")
            if (sb.length + piece.length > MAX_CHARS) break
            sb.append(piece)
            count++
        }
        return if (count == 0) "" else sb.toString()
    }

    /**
     * 按目标原话认领一张活跃草稿：两边都过同一个 [SkillDraft.scrub] 后**整句相等**才算。
     *
     * 不做包含 / 前缀匹配（标题是目标的前 24 字）：认错会把另一件事的成败记到这条做法上。
     * 同目标多张（停用后同题重起草又收下）时取最新那张（id 最大）——旧的那张已经证明过
     * 不灵，用户重新收下的是新的。
     */
    fun match(
        drafts: List<SkillDraftBox.Draft>,
        goal: String,
        appPkg: String = ""
    ): SkillDraftBox.Draft? {
        if (!SkillDraft.usableGoal(goal)) return null
        val g = SkillDraft.scrub(goal, SkillDraft.GOAL_MAX)
        if (g.isEmpty()) return null
        return active(drafts, appPkg).filter { it.goal == g }.maxByOrNull { it.id }
    }

    /**
     * 回合结束状态 → 这次用不用得上（true 办成 / false 不灵 / null 不评价）。
     *
     * 只有 `completed` 算办成；`failed` / `max_steps` / `budget_exceeded` 是「试了没成」；
     * 用户自己停的（`cancelled` / `stopped`）不能算它头上，`inline_reply`（一句话回复）与
     * `unknown` 也不是对做法的评价——这三种记了就会把好做法误退役。
     */
    fun outcome(status: String): Boolean? = when (status) {
        SkillDraft.STATUS_COMPLETED -> true
        STATUS_FAILED, STATUS_MAX_STEPS, STATUS_BUDGET -> false
        else -> null
    }

    private fun escape(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
