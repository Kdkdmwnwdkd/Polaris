package com.beichen.polaris.core.agent

/**
 * §11.17.5 人工关卡的**对话内卡片**（第六格）：把待收下的技能草稿递到对话页。
 *
 * 前五格把「起草 → 收下 → 进提示 → 落盘 → 合并删除 → 用中修正 / 置信度 / App 维度」
 * 都做通了，但那张待收下的卡只出现在「设置 → 数据 → 技能草稿」——用户办完一件事
 * 不会专门去设置页找，**草稿攒着没人收就等于没有学**。这一格把卡片放回它该在的地方：
 * 对话页输入栏上方的槽位（与 `PlanCard` / `AskCard` / `RelayCard` 同一条）。
 *
 * 本对象只做**纯选择与措辞**（零 Android、零状态），界面只画它给出的结果——
 * 这样「挑哪张、截几步、说什么话」都能在 JVM 单测里钉住，坏法都是「不报错但选错」：
 *
 * 1. **只给待收下且没过期的**：试用中 / 常用 / 已停用不是「等用户决定」的东西，
 *    放进卡里会让人以为还能再收一次；过了 `expiresAtMs` 的（`now >= expiresAtMs`）
 *    在 `sweep` 跑之前可能还留在列表里，卡片不能把它递出来——点「收下」只会得到
 *    「已过期」，白占一个槽位挡住下一张。
 * 2. **多张时先给最新起草的那张（id 最大）**：这张卡挂在对话页，要紧跟**刚刚办完的那件事**；
 *    给最旧的那张会让用户刚做完 A、卡片却在讲三天前的 B。旧的不饿死：卡上有
 *    「另有 N 张待收下」与「查看全部」入口；收下 / 不要一张后自动落到下一张。
 * 3. **步骤最多显示 [MAX_STEPS] 步**：草稿步骤封顶 [SkillDraft.MAX_STEPS]（24）步，
 *    全画出来会把输入栏挤出屏幕；超出部分只报数，完整步骤在技能草稿页看。
 * 4. **回执文案按「结果」说，不按按钮说**：点「收下」可能得到已接受、已过期或已不在；
 *    修订版被收下时 `SkillDraftBox.accept` 返回的是**原技能**（id 与被点的卡不同），
 *    这时不能说「先在试用中」——原做法本来就可能在常用里。
 */
object SkillChatCard {

    /** 卡片里最多列几步（其余只报数，完整步骤在技能草稿页）。 */
    const val MAX_STEPS: Int = 5

    private const val EXPIRED_TEXT = "已超过 30 天，这张草稿过期了"
    private const val GONE_TEXT = "这张草稿已经不在了"

    /**
     * 一张要显示的卡。
     *
     * @param draft 选中的那张待收下草稿（最新起草的未过期待收下）
     * @param steps 卡上要画出来的步骤（最多 [MAX_STEPS] 步）
     * @param hiddenSteps 没画出来的步数（`draft.steps.size - steps.size`，≥ 0）
     * @param pendingTotal 当前未过期的待收下总数（≥ 1；减 1 即「另有 N 张」）
     */
    data class Card(
        val draft: SkillDraftBox.Draft,
        val steps: List<String>,
        val hiddenSteps: Int,
        val pendingTotal: Int
    ) {
        /** 修订版（收下后替换原做法步骤，而不是新加一条）。 */
        val revision: Boolean get() = draft.revisionOf > 0L

        /** 除这一张之外还有几张待收下。 */
        val others: Int get() = pendingTotal - 1
    }

    /**
     * 从草稿列表里挑出该显示的一张；没有可显示的返回 null（卡片整个不出现）。
     *
     * 只看 `Status.PENDING` 且 `nowMs < expiresAtMs` 的；按 id 取最大（最新起草的那张），
     * 不依赖传入列表的顺序（界面拿到的是列表快照，排序不该成为调用方的契约）。
     */
    fun of(drafts: List<SkillDraftBox.Draft>, nowMs: Long): Card? {
        val pending = drafts.filter {
            it.status == SkillDraftBox.Status.PENDING && nowMs < it.expiresAtMs
        }
        val top = pending.maxByOrNull { it.id } ?: return null
        val shown = top.steps.take(MAX_STEPS)
        return Card(
            draft = top,
            steps = shown,
            hiddenSteps = top.steps.size - shown.size,
            pendingTotal = pending.size
        )
    }

    /**
     * 点「收下」之后的回执。`was` 是被点的那张卡（要在 accept **之前**取）。
     *
     * 修订版被收下且确实换到了原技能上（返回的 id 与卡不同）时单独说「原做法已换」——
     * 普通文案「先在试用中」对一张已在常用的技能是错的。
     */
    fun acceptText(was: SkillDraftBox.Draft, result: SkillDraftBox.Decide): String = when (result) {
        is SkillDraftBox.Decide.Accepted ->
            if (was.revisionOf > 0L && result.draft.id != was.id) {
                "已收下修订版：原做法的步骤已换掉，使用记录与状态保留"
            } else {
                "已收下：先在试用中，办成一次才转常用"
            }
        is SkillDraftBox.Decide.Expired -> EXPIRED_TEXT
        else -> GONE_TEXT
    }

    /** 点「不要」之后的回执（与技能草稿页同一套话）。 */
    fun dismissText(result: SkillDraftBox.Decide): String = when (result) {
        is SkillDraftBox.Decide.Dismissed -> "已不要：这张草稿撤下了"
        is SkillDraftBox.Decide.Expired -> EXPIRED_TEXT
        else -> GONE_TEXT
    }
}
