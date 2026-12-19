package com.beichen.polaris.tools

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.ActionWindow
import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.core.time.Monotonic
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * §11.19.5 时间资源第三格：「动作时间窗」工具（`set_action_window`）。
 *
 * 用户说「10 秒后再点」「3 分钟内必须提交」——模型把写动作的时间窗设下来：
 *  - 窗还没到：写动作被拦（`action_window_too_early`），说清还差多久，并提示可用 `resume_later` 等到点；
 *  - 窗已过：写动作被拦（`action_window_expired`），窗口外不补做；
 *  - 窗内：写动作照常；只读与等待类（`resume_later`）始终不受限。
 *
 * 三条在工具侧钉死的口径：
 *  - **只缩不放宽**：再设只能整个落在原窗内（[ActionWindow.set]），否则 `window_wider`；
 *  - **无效窗被拒**（最早不早于最晚 → `invalid_window`），缺参数不猜默认：`missing_param`；
 *  - `readOnly = true`：只改本回合自己的时间边界，不碰设备、不写盘 → 不弹审批卡、也不被窗拦。
 */
class ActionWindowTool : AgentTool {

    override val name = "set_action_window"

    override val description =
        "给本回合的写动作设时间窗（设窗后第几秒开始、到第几秒为止，0–1800 秒）。" +
            "用户说「10 秒后再点」「3 分钟内必须提交」时调用；窗外的写动作会被拦下不执行，" +
            "只读与等待不受限。窗只能收紧、不能放宽。"

    override val systemPrompt =
        "动作窗生效时：太早被拦就等到点或只做只读的事；过晚被拦不要补做，把现状说清让用户决定。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("earliest_seconds", "integer", "最早在设窗后几秒才可执行写动作（0–1800；省略=0）"),
        JsonSchema.prop("latest_seconds", "integer", "最晚到设窗后几秒为止（1–1800；省略=1800）")
    )

    override val readOnly = true

    override suspend fun execute(args: JsonObject): ToolResult {
        val earliestRaw = args["earliest_seconds"]?.primOrNull()?.contentOrNull?.toIntOrNull()
        val latestRaw = args["latest_seconds"]?.primOrNull()?.contentOrNull?.toIntOrNull()
        if (earliestRaw == null && latestRaw == null) {
            return ToolResult.fail(
                "missing_param",
                "至少给 earliest_seconds / latest_seconds 之一。",
                "例：earliest_seconds=10, latest_seconds=40。"
            )
        }
        val now = Monotonic.nowMs()
        return when (val out = ActionWindow.set(now, earliestRaw, latestRaw)) {
            is ActionWindow.Outcome.Set -> ToolResult.ok(
                code = "window_set",
                message = "动作窗已设：设窗后第 ${out.earliestSeconds}–${out.latestSeconds} 秒内才执行写动作（以此刻起算）。",
                data = "窗外：太早被拦、过晚不补做；只读与 resume_later 不受限。"
            )
            is ActionWindow.Outcome.Narrowed -> ToolResult.ok(
                code = "window_narrowed",
                message = "动作窗已收紧：${out.fromEarliestSeconds}–${out.fromLatestSeconds} 秒 → " +
                    "${out.earliestSeconds}–${out.latestSeconds} 秒（以此刻起算）。",
                data = "原窗的相对秒数按最初设窗时刻算；新窗从此刻起算。"
            )
            is ActionWindow.Outcome.Wider -> ToolResult.fail(
                code = "window_wider",
                message = "动作窗只能收紧：现在是设窗后第 ${out.earliestSeconds}–${out.latestSeconds} 秒（按最初设窗时刻起算）。",
                hint = "同一回合里窗只能缩小。要按此刻起算重设，新窗必须整个落在这个区间内。"
            )
            is ActionWindow.Outcome.Invalid -> ToolResult.fail(
                code = "invalid_window",
                message = "动作窗无效：最早 ${out.earliestSeconds} 秒不早于最晚 ${out.latestSeconds} 秒。",
                hint = "例：earliest_seconds=10, latest_seconds=40。"
            )
        }
    }
}
