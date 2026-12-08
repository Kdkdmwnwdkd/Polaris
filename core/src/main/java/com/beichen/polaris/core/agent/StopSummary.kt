package com.beichen.polaris.core.agent

import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.ToolMessage

/**
 * 停止时给用户的一句话总结（总表 §11.21.7「可中断性」的最小可交付）。
 *
 * ## 问题
 *
 * 用户点停止，现在只会得到一句固定的「⏹ 已根据请求停止。」——**不看前面做过什么**。
 * 于是两种情况长得一模一样：
 *  - 只查了三页、什么都没动；
 *  - 刚点了「提交订单」，第 4 步被停掉。
 *
 * 用户不知道要不要去核对，只能自己翻记录。这正是「不敢让它跑长任务」的直接来源：
 * **不知道停下来会不会留个烂摊子。**
 *
 * ## 这条为什么容易做错，而且不报错
 *
 * 摘要说「没有改动任何东西」，用户就不去看了。所以这句话一旦说错，代价不是一次报错，
 * 而是一次没人核对的外部副作用。三条口径必须钉死：
 *
 * 1. **拿不到工具定义时按「写」处理**（[stepOf] 的 `readOnly == null`）。
 *    注意这与 [ToolExecutor.onInterrupt] 的 `?: true` **方向相反**，不是笔误：
 *    那边判的是「这次调用有没有产生副作用」，未知工具根本没被执行，确实没有；
 *    这边是对用户的一句承诺，宁可信其有。
 * 2. **失败 ≠ 生效**。写工具报错要说「没成功」，不能因为它是写工具就归进「已生效」。
 * 3. **被中断的写操作单独一句**。它既不是成功也不是失败，只能报「不确定」。
 *    把它并进「没有改动」是本文最严重的错法。
 *
 * ## 为什么放在 core 且零 Android
 *
 * 文案规则全是纯字符串判定，harness 可以直接测。真机上这类错的表现是
 * 「界面一切正常，用户默默少看了一眼」——没有崩溃、没有日志，只能靠判据拦。
 */
object StopSummary {

    /** 停止语的前缀。harness 与 UI 都按这一句识别「本轮是被用户停的」，不可改。 */
    const val PREFIX: String = "⏹ 已根据请求停止。"

    /** 一句里最多列几个工具名（再多就换成计数，避免摘要变成第二条历史）。 */
    private const val MAX_NAMES: Int = 3

    /**
     * 本回合跑过的一步。
     *
     * @param name 工具名（给用户看的就是这个，不做美化——他要知道是哪个动作）
     * @param readOnly 只读（true）/ 有副作用（false）。**拿不到定义时见 [stepOf]**
     * @param ok 这一步是否成功（业务失败也算 false）
     */
    data class Step(val name: String, val readOnly: Boolean, val ok: Boolean)

    /**
     * 构造一步，`readOnly == null`（拿不到工具定义）按**有副作用**处理。
     *
     * 见类注释第 1 条：这里保守，是因为这句话是承诺。
     */
    fun stepOf(name: String, readOnly: Boolean?, ok: Boolean): Step =
        Step(name, readOnly ?: false, ok)

    /**
     * 生成停止语。
     *
     * @param steps 本回合**已定案**的调用（成功与业务失败都算；被中断的不在此列）
     * @param haltedWrite 被中断的**写**工具名（[ToolCallOutcome.Unknown]）。
     *   只读工具被中断不传——它确定没发生什么，提一句只会制造焦虑。
     */
    fun line(steps: List<Step>, haltedWrite: List<String> = emptyList()): String {
        val wrote = steps.filter { !it.readOnly && it.ok }
        val failed = steps.filter { !it.readOnly && !it.ok }
        val readOnlyCount = steps.count { it.readOnly }

        val sb = StringBuilder(PREFIX)

        when {
            // 一步没跑：连工具都没选，或第一轮就被停。这时候「什么都没改」是确定的。
            steps.isEmpty() && haltedWrite.isEmpty() -> sb.append("还没动手，什么都没改。")

            // 没有任何写操作落定（成功的写、失败的写都没有）：
            // 只读多少步就说多少步；一步都没有（刚选好动作就被停）就什么都不说，
            // 把版面留给后面那句 ⚠️——被中断的写才是这时候唯一要用户动一下的东西。
            wrote.isEmpty() && failed.isEmpty() -> {
                if (readOnlyCount > 0) {
                    sb.append("跑了 ").append(readOnlyCount).append(" 步查看")
                    // 有被中断的写时不能说「没有改动」——那句会和下面的 ⚠️ 打架，
                    // 而用户只会读到前半句。
                    sb.append(if (haltedWrite.isEmpty()) "，没有改动任何东西。" else "。")
                }
            }

            else -> {
                val parts = mutableListOf<String>()
                if (wrote.isNotEmpty()) {
                    parts += "${wrote.size} 步改动已生效（${names(wrote.map { it.name })}）"
                }
                if (failed.isNotEmpty()) {
                    // 失败不写成「已生效」——写工具报错时，用户最该知道的是「没成功」。
                    parts += "${failed.size} 步写操作没成功（${names(failed.map { it.name })}）"
                }
                if (readOnlyCount > 0) {
                    parts += "$readOnlyCount 步查看"
                }
                sb.append("本回合跑了 ").append(steps.size).append(" 步：")
                    .append(parts.joinToString("、")).append("。")
                if (wrote.isNotEmpty()) sb.append("要撤回的话，说一下是哪一步。")
            }
        }

        // 被中断的写操作：既不能算成功也不能算失败，只能报「不确定」。
        // 单独成句，且放在最后——它是用户唯一需要立刻动手核对的东西。
        if (haltedWrite.isNotEmpty()) {
            sb.append("\n⚠️ 「").append(names(haltedWrite))
                .append("」在执行中被中断，是否已生效不确定，建议先看一眼当前界面。")
        }
        return sb.toString()
    }

    /**
     * 从本回合的消息里生成停止语。
     *
     * 只扫 [historyCount] 之后的 ToolMessage：`messages` 里混着多轮历史，靠「全部 ToolMessage」
     * 会把上一轮做过的事算进来——用户看到「3 步改动已生效」，其实这一轮只查了一页。
     *
     * @param readOnlyOf 工具名 → 是否只读；**返回 null 表示拿不到定义**，按写处理（见 [stepOf]）
     */
    fun ofTurn(
        messages: List<ChatMessage>,
        historyCount: Int,
        readOnlyOf: (String) -> Boolean?,
    ): String {
        val steps = messages.drop(historyCount)
            .filterIsInstance<ToolMessage>()
            .map { stepOf(it.name, readOnlyOf(it.name), ok = !it.isError) }
        return line(steps)
    }

    /**
     * 列工具名：≤ [MAX_NAMES] 个全列，多了给计数。
     *
     * 去重但保序：同一步里连点三次同一个按钮，说三遍名字不会让人更清楚。
     */
    private fun names(list: List<String>): String {
        val distinct = list.distinct()
        return if (distinct.size <= MAX_NAMES) {
            distinct.joinToString("、")
        } else {
            distinct.take(MAX_NAMES).joinToString("、") + " 等 ${distinct.size} 个动作"
        }
    }
}
