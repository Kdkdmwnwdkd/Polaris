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
     * 能进提示、也能被 [match] 认领的草稿：只有「试用中」与「常用」。
     *
     * 排序按起草先后（`createdAtMs` 再 `id`），与状态变化无关——一条草稿从试用转常用时
     * 它在提示里的位置不该跳，否则前缀无谓地变一次。
     */
    fun active(drafts: List<SkillDraftBox.Draft>): List<SkillDraftBox.Draft> =
        drafts
            .filter { it.status == SkillDraftBox.Status.TRIAL || it.status == SkillDraftBox.Status.COMMON }
            .sortedWith(compareBy<SkillDraftBox.Draft> { it.createdAtMs }.thenBy { it.id })

    /**
     * 拼出注入系统提示的做法段；没有可用的做法（或一条都放不下）返回空串。
     *
     * 每条形如 `<skill goal="…">` + 编号步骤 + `</skill>`。目标与步骤都做 XML 转义：它们是
     * 用户原话 / 工具名翻译来的，理论上已经打过码，但转义是结构问题，不能指望上游永远干净。
     * 超 [MAX_CHARS] 时整条舍弃、后面的也不再试——预算按总数算，不是「挤一挤还能塞」。
     */
    fun block(drafts: List<SkillDraftBox.Draft>): String {
        val list = active(drafts)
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
    fun match(drafts: List<SkillDraftBox.Draft>, goal: String): SkillDraftBox.Draft? {
        if (!SkillDraft.usableGoal(goal)) return null
        val g = SkillDraft.scrub(goal, SkillDraft.GOAL_MAX)
        if (g.isEmpty()) return null
        return active(drafts).filter { it.goal == g }.maxByOrNull { it.id }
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
