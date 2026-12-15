package com.beichen.polaris.ui

import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.agent.SafePoint
import com.beichen.polaris.core.agent.ShellCommandRules
import com.beichen.polaris.core.agent.StopSummary
import com.beichen.polaris.core.llm.primOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * 把「本回合的工具卡」翻成一句停止摘要（总表 §11.21.7 的接线层）。
 *
 * ## 为什么在 app 层而不是 loop 里
 *
 * loop 里那条「优雅停止」分支（`shouldContinue == false`）**生产上零调用**——
 * 用户点停止走的是 `Job.cancel()`（见 `AgentLoop` 的 R-19 注释）。把摘要写在
 * 那里等于写了一段永远不会执行的代码，这正是本项目反复出现过的失败形态
 * （实现完整、没人调、读代码的人以为它有用）。
 *
 * 真正能拿到「这一轮做过什么」的地方是显示态：工具卡按 `ToolCall.id` 实时上屏，
 * 取消后仍在 `_messages` 里。用户点停止那一刻，它们就是事实。
 *
 * ## 为什么读 `code=` 而不是某个字段
 *
 * `UiItem.Tool` 没有单独的 code 字段，而「被中断」与「业务失败」必须分开：
 * - 被中断且是写 → 可能已生效，要用户去看一眼；
 * - 业务失败 → 一定没生效，不能写成「已生效」。
 *
 * 两者的唯一区分是 `ToolCallOutcome` 落进 `content` 的那行 `code=`（`cancelled` /
 * `cancelled_unknown` / `not_dispatched`）。解析展示文本不是好做法，但这里没有第二个
 * 来源；`formatToolResult` 是该格式的唯一定义点，改格式会让本文件与它的判据同时红。
 */
object StopNotice {

    /**
     * 中断码 → 归类。只认这三个：其余 code 一律按「有结论的调用」处理。
     *
     * `cancelled_unknown` 必须排在 `cancelled` 之前——前者是后者的前缀，
     * 顺序反了会把「可能已生效」永远读成「确定没发生」。
     */
    private val CODE = Regex("""code=(cancelled_unknown|not_dispatched|cancelled)\b""")

    /**
     * 停止语正文 + 这条气泡要不要挂「去自动备份」动作。
     *
     * [canRetreat] 与第二句里「要退的话去「编辑器 → 自动备份」」**同源**——
     * 都来自同一次 [SafePoint.judge] 的 `retreat`。两处各判一次的话，迟早会出现
     * 「文字说去自动备份、按钮却不出现」或反过来的那种安静不一致。
     */
    data class Notice(val text: String, val canRetreat: Boolean)

    /**
     * @param tail 本回合的界面项（调用方用「最后一条用户气泡之后」截取）
     * @param readOnlyOf 工具名 → 是否只读；null = 拿不到定义，按写处理
     * @return 摘要正文（**不含** `⏹ 已根据请求停止。` 前缀，调用方自己决定开头）+ 是否可退
     */
    /** 只读判定做成参数而不是接注册表：测试不必造一整个注册表，编译闭包也只有三个文件。 */
    fun notice(tail: List<UiItem>, readOnlyOf: (String) -> Boolean?): Notice {
        val halted = ArrayList<String>()
        val steps = ArrayList<StopSummary.Step>()
        val acts = ArrayList<SafePoint.Act>()
        for (item in tail) {
            if (item !is UiItem.Tool) continue
            val name = item.call.name
            val declared = readOnlyOf(name)
            val path = runCatching { item.call.arguments["path"]?.primOrNull()?.contentOrNull }.getOrNull().orEmpty()
            val command = runCatching { item.call.arguments["command"]?.primOrNull()?.contentOrNull }.getOrNull().orEmpty()
            // shell_run 注册表里恒为写；命令本身确定只读时，摘要与停止句都按只读算。
            // 拿不到工具定义（declared == null）时不看命令，维持「未知按写」。
            val readOnly = if (
                name == "shell_run" && declared == false && ShellCommandRules.isReadOnlyCommand(command)
            ) true else declared
            when {
                // 还在转圈：终态事件没到。写操作按「可能已生效」报，只读提都不提。
                item.running -> {
                    if (readOnly != true) halted += name
                    acts += SafePoint.Act(name, readOnly, ok = false, halted = true, target = path, command = command)
                }

                CODE.find(item.result)?.groupValues?.get(1) == "cancelled_unknown" -> {
                    halted += name
                    acts += SafePoint.Act(name, readOnly, ok = false, halted = true, target = path, command = command)
                }

                // cancelled / not_dispatched 都是「确定没发生」，既不算成功也不算失败，
                // 塞进 steps 会被算成「写失败」——那会让人以为有个动作报错了。
                CODE.containsMatchIn(item.result) ->
                    acts += SafePoint.Act(name, readOnly, ok = false, halted = true, target = path, command = command)

                else -> {
                    steps += StopSummary.stepOf(name, readOnly, ok = !item.isError)
                    acts += SafePoint.Act(name, readOnly, ok = !item.isError, target = path, command = command)
                }
            }
        }
        // 两句话分工：前面说「做过什么」，后面说「现在能不能直接走、能退的从哪儿退」。
        // 后者只在这回合真的动过东西时才有内容（全只读时返回 null，不稀释前一句）。
        val verdict = SafePoint.judge(acts)
        val text = listOfNotNull(StopSummary.body(steps, halted), SafePoint.line(verdict)).joinToString("\n")
        return Notice(text, verdict.retreat.isNotEmpty())
    }

    /** 兼容入口：只要正文的那些调用方（测试 / harness）。 */
    fun of(tail: List<UiItem>, readOnlyOf: (String) -> Boolean?): String = notice(tail, readOnlyOf).text
}
