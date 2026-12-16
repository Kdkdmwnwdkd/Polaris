package com.beichen.polaris.core.agent

import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.pit.PitSite

/**
 * 路口预警与 loop 的接缝（§11.19.2 ①）。
 *
 * 单独一个文件：`Road.kt` 是纯口径（键 / 计数 / 文案 / 落盘），不引 `ToolCall` 这类契约类型；
 * 本文件只做两件事——**查一句提醒**、**把结果收一下**。它只认 [ToolMessage] 不认
 * `ToolCallOutcome`：后者定义在 `ToolExecutor.kt`，把它拖进来 harness 得连整个执行器
 * 依赖树一起编。分开的收益是 harness / 变异门禁只编 `Road.kt` 就能覆盖全部规则。
 *
 * 两处都只「告知」，不改任何判定：
 *  - 提醒挂在该批第一条工具结果的最前面（模型在决定下一步之前读到，用户展开过程流同看）；
 *  - 失败只写账簿（[RoadBook.record]），不拦调用、不改审批档位、不改变量。
 */
object RoadHook {

    /** 预警行的固定开头（界面与判据按它识别；改文案时这一处跟着改）。 */
    const val PREFIX: String = "⚠️ 路口预警："

    /**
     * 这一步要挂的预警行。没书 / 没任务类 / 没到门槛 / 过期都返回空串。
     *
     * @param pkg 调用发生时的前台包名（与坑图同一条新鲜度；自家包名已由注入方抹掉）
     */
    fun advice(book: RoadBook?, task: String, pkg: String, step: Int): String {
        if (book == null || task.isEmpty()) return ""
        return book.warn(task, pkg.trim(), step)?.let { Road.advice(it) }.orEmpty()
    }

    /**
     * 收尾一条已定案的调用：先记失败，再把预警挂在结果最前面。
     *
     * 为什么挂在结果里而不是另发一条消息：模型与用户看的是**同一份 ToolMessage**——
     * 另塞一条系统消息会让历史里多出模型没请求过的内容，落盘与回放都要跟着改。
     * 为什么只挂在该批第一条：一批里 5 个工具各挂一遍同一句话，等于把提醒变成噪音。
     *
     * @param code 结果码（[ToolMessage] 不带码，判定「算不算没走通」要用它）
     */
    fun after(
        book: RoadBook?,
        message: ToolMessage,
        advice: String,
        code: String,
        task: String,
        pkg: String,
        step: Int,
        turn: String,
        call: ToolCall
    ): ToolMessage {
        if (book == null) return message
        if (message.isError) {
            val site = runCatching { PitSite.of(call.name, call.arguments, pkg) }.getOrDefault("")
            // 记不记由 RoadBook 按结果码判（审批拒绝 / 取消 / 环境未就绪等不算）；
            // 这里只负责把「位置键」一起带上，界面那一行才翻得出「点了「确认」」。
            book.record(
                turn = turn,
                task = task,
                pkg = pkg,
                step = step,
                tool = call.name,
                code = code,
                site = site,
                sample = call.arguments.toString()
            )
        }
        if (advice.isEmpty()) return message
        return message.copy(content = advice + "\n" + message.content)
    }

    /** 预警是否已经挂在消息开头（判据 / 防重复挂用）。 */
    fun hasAdvice(message: ToolMessage): Boolean = message.content.startsWith(PREFIX)
}
