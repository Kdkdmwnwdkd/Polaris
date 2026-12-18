package com.beichen.polaris.tools

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.workflow.ResumeLater
import com.beichen.polaris.workflow.WorkflowStore
import com.beichen.polaris.workflow.WorkflowTrigger
import com.beichen.polaris.workflow.describeTrigger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * §11.19.5「定时继续」工具：让 agent 能说「20 分钟后我再接着看」。
 *
 * 落点复用已有的定时任务账本与通知链路（[WorkflowStore] + 一次性触发 + 通知点开执行）：
 *  - 生成的是一条 `once` 触发的工作流，`prompt` 固定为「继续」；
 *  - 到点只提醒一次（`lastRunAt` 落盘即不再触发）；
 *  - 点通知 → MainActivity 带 id 回来 → 前台对话发「继续」——**不后台硬跑**
 *    （无障碍/截图/前台应用依赖界面状态，同 `WorkflowNotifier` 的取舍）。
 *
 * 为什么不做成「到点直接后台跑」：后台拿到的屏幕状态不可信，且 Android 限制严格；
 * 通知 + 一键继续，用户看得到也停得下。
 */
class ResumeLaterTool(
    private val store: WorkflowStore,
    private val onChanged: () -> Unit
) : AgentTool {

    override val name = "resume_later"

    override val description =
        "安排稍后自动继续当前任务（代你等）：到点会发通知，点开通知就在对话里发「继续」接着做。" +
            "适用于「20 分钟后再帮我看进度」「等验证码冷却后再继续」这类要等一段时间的事。minutes 范围 1–1440。"

    override val systemPrompt =
        "调用后把「多久之后会继续」告诉用户；一次只排一条，改时间再排一条新的（旧的可在「定时任务」里删）。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("minutes", "integer", "多少分钟后继续（1–1440）"),
        JsonSchema.prop("note", "string", "可选：到点提醒的事由，如「外卖该到了」，会显示在通知标题里")
    )

    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult {
        val rawMinutes = args["minutes"]?.primOrNull()?.contentOrNull?.toIntOrNull()
            ?: return ToolResult.fail(
                "missing_param",
                "缺少 minutes（多少分钟后继续）。",
                "例：minutes=20。"
            )
        val minutes = ResumeLater.clampMinutes(rawMinutes)
        val note = args["note"]?.primOrNull()?.contentOrNull?.trim().orEmpty()
        val trigger = WorkflowTrigger.once(ResumeLater.dueAt(System.currentTimeMillis(), minutes))
        val wf = store.create(
            name = if (note.isBlank()) ResumeLater.DEFAULT_NAME else note.take(30),
            prompt = ResumeLater.PROMPT,
            trigger = trigger
        )
        onChanged()
        return ToolResult.ok(
            code = "resume_later_set",
            message = "已安排在 ${ResumeLater.describe(minutes)}后继续（${describeTrigger(trigger)}）。",
            data = "id=${wf.id}\n到点会发通知；点开通知即在对话里发「${ResumeLater.PROMPT}」接着做。" +
                "要取消可在「定时任务」里停用或删除。"
        )
    }
}
