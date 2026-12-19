package com.beichen.polaris.tools

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.TaskDeadline
import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.core.time.Monotonic
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * §11.19.5 时间资源第二格：「任务交期」工具（`set_deadline`）。
 *
 * 用户说「我 10 分钟后出门」「8 点前必须搞定」——模型把它落成本回合的交期：
 *  - 到点前：只剩 60 秒起，loop 每一步给模型追加一行交期提醒，让它收尾；
 *  - 到点：步边界收尾，用交期文案（「到你说的时间了」）而不是系统预算文案；
 *  - 单次调用：等待被剩余时间裁剪（[TaskDeadline.capEndsAt]），不会「说好 1 分钟、工具跑 10 分钟」。
 *
 * 三条在工具侧钉死的口径：
 *  - **只缩不延**：同一回合里再设更晚的时刻 → 拒绝（`deadline_longer`），要延长先问用户；
 *  - **分钟数先夹紧**（1–30）；缺参数不猜一个默认值，直接报 `missing_param`；
 *  - `readOnly = true`：它不碰设备、不写盘，只改本回合自己的时间边界 → 并发批可并行、不弹审批卡。
 */
class DeadlineTool : AgentTool {

    override val name = "set_deadline"

    override val description =
        "给当前任务定交期（多少分钟内做完，1–30）。用户说「我 10 分钟后出门」时调用；" +
            "到点会在下一步前停手，并告诉用户做到哪了。同一回合里只能缩短、不能延长。"

    override val systemPrompt =
        "交期快到时会收到一行「交期提醒」：从那以后不要再开新步骤，把手头这步做完就收尾，说清做成的和没做完的。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("minutes", "integer", "分钟数（1–30；超过 30 按 30 算）")
    )

    override val readOnly = true

    override suspend fun execute(args: JsonObject): ToolResult {
        val raw = args["minutes"]?.primOrNull()?.contentOrNull?.toIntOrNull()
            ?: return ToolResult.fail(
                "missing_param",
                "缺少 minutes（多少分钟内做完）。",
                "例：minutes=10。"
            )
        val now = Monotonic.nowMs()
        return when (val out = TaskDeadline.set(now, raw)) {
            is TaskDeadline.Outcome.Set -> ToolResult.ok(
                code = "deadline_set",
                message = "交期已定：${out.minutes} 分钟后到点。到点会在下一步前停手，把做成的结果与停在哪告诉你。",
                data = "剩余 ${TaskDeadline.describeRemaining(out.endsAtMono - now)}；" +
                    "最后 ${TaskDeadline.WARN_MS / 1000} 秒起每步都会提醒收尾。"
            )
            is TaskDeadline.Outcome.Shortened -> ToolResult.ok(
                code = "deadline_shortened",
                message = "交期已缩短：${out.fromMinutes} 分钟 → ${out.minutes} 分钟（还剩 " +
                    "${TaskDeadline.describeRemaining(out.endsAtMono - now)}）。",
                data = "新的交期 ${out.minutes} 分钟，从此刻起算。"
            )
            is TaskDeadline.Outcome.Longer -> ToolResult.fail(
                code = "deadline_longer",
                message = "交期不能往后延：还在原定的 ${out.minutes} 分钟（还剩 " +
                    "${TaskDeadline.describeRemaining(out.endsAtMono - now)}）。",
                hint = "同一回合里交期只能缩短。要延长请先问用户、由用户说新时间；不改就按原交期继续。"
            )
        }
    }
}
