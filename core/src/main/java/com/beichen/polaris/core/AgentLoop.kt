package com.beichen.polaris.core


/** 记忆使用引导：仅在启用记忆库时拼进系统提示，告诉模型“可以写、可以搜”。 */
internal const val MEMORY_USAGE_PROMPT =
    "<memory_usage>你可调用 memory_write 记录用户偏好/关键事实，用 memory_search 回忆过往信息。以下是当前记忆摘要：</memory_usage>"

/**
 * AgentLoop 执行过程事件（Hotfix2：过程透明化）。
 *
 * 旧模式：run() 整轮跑完才返回完整历史，UI 只能「事后」渲染——执行期间用户在
 * 黑盒里干等，AI 调过什么工具、被什么拦截，一概不可见。现在关键节点实时抛事件，
 * UI 边跑边渲染（工具卡「执行中 → 已完成/已失败/已拒绝」）。
 *
 * T01：本类型**留在 core 包原位置**（不许挪）。新 loop（RealAgentLoop）与适配层
 * 共用本定义。
 *
 * Phase 2 DoD③（断网/失败自动恢复且 UI 可见）：新增 [RetryStarted] / [RetryFinished]
 * 两个子类型，把供应商瞬时失败的重试过程从「黑盒干等」变为可见——UI 据此显示
 * 「正在恢复（n/N）· 原因」横幅，恢复成功 / 最终失败 / 用户取消时清除。
 *
 * ⚠️ Kotlin 1.9 对 sealed 的 `when` 有**穷尽性硬约束**：新增子类型后，所有对
 * [AgentEvent] 做穷尽 `when` 的地方（当前唯一一处为 `ui/ChatViewModel.kt` 的
 * `handleAgentEvent`）必须**同步补分支**，否则编译失败。改动本类型时请全仓搜索
 * `is AgentEvent` / `when (ev)` 逐个核对。
 */
sealed interface AgentEvent {
    /** 工具调用开始执行（参数已定，结果未出）。 */
    data class ToolStarted(val call: ToolCall) : AgentEvent

    /** 工具调用结束（成功 / 失败 / 审批被拒 / 被熔断 / 取消闭合，携带回填的 ToolMessage）。 */
    data class ToolFinished(val message: ToolMessage) : AgentEvent

    /**
     * 一步「只想没答」的助手消息已定稿：模型思考完，但这一步的正文是空的（它决定去调工具）。
     *
     * ## 为什么必须单独发
     *
     * 旧实现里中间轮只在回合结束时随 history 一起遍历，而遍历处写着
     * `if (msg.content.isNotBlank())`——纯思考的中间轮 content 恰好是空的，
     * 于是**整条被丢掉**，连 reasoning 一起。界面上就是：工具一个接一个，
     * 思考只剩最后一条，而且永远在工具下面（用户看到的「分成两层」）。
     *
     * 更要紧的是**顺序**：工具是实时落的（ToolStarted/ToolFinished），
     * 助手消息要是等回合结束才补，就只能追加在工具之后——不管内容多全，链都是断的。
     * 所以这一步必须在**派发工具之前**发出去，落库顺序才和发生顺序一致。
     *
     * 只发 content 为空的步：有正文的那条是「回答」，走变体（variants），
     * 混进来会变成一轮多个变体。
     */
    data class AssistantStep(val message: AssistantMessage) : AgentEvent

    /**
     * 一次 LLM 调用遭遇**可重试**错误、即将发起第 [attempt] 次重试（共 [max] 次）。
     *
     * @param attempt 1-based 重试序号（第 1 次重试 = 上一次调用失败后的下一次尝试）。
     * @param max 配置的最大重试次数（= providerRetry）；总请求数上限 = max + 1。
     * @param reason 面向用户的可读原因（如「服务端错误（500）」「网络超时」）。
     */
    data class RetryStarted(val attempt: Int, val max: Int, val reason: String) : AgentEvent

    /**
     * 重试过程收尾：LLM 调用最终成功、最终失败、或用户取消。
     *
     * 语义 = 「重试状态已结束，UI 可清除『正在恢复』横幅」。**取消也算收尾**——
     * T05 不变量：用户点停止后不得残留「正在恢复」（取消不是失败，但重试状态必须清）。
     */
    data object RetryFinished : AgentEvent

    /**
     * 本轮回答因**输出长度上限**被截断（厂商明确报告 `finish_reason=length`）。
     *
     * 为什么要上报而不只是打日志：截断后的回答是「说到一半就停」，但界面上看起来
     * 与「模型自己说完了」完全一样——用户会以为是模型敷衍，而不是撞到了上限。
     * 每回合最多上报一次（多步循环里同一原因会重复出现，刷屏反而让人忽略）。
     *
     * `reason` 保留厂商原值（已归一化为 [com.beichen.polaris.core.llm.FinishReason.LENGTH]），
     * 供日志与后续「自动续写」判断使用；`null` 表示字段缺失，此时不会上报本事件。
     */
    data class OutputTruncated(val reason: String?) : AgentEvent
}

