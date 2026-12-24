package com.beichen.polaris.ui

import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.LlmHttpException
import com.beichen.polaris.core.agent.SkillDraftBox
import com.beichen.polaris.core.agent.SkillPolish
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * §11.17.5 第七格：`SkillPolish` 的**唯一模型出口**（「改一改」点下去到出提案这一段）。
 *
 * 为什么单独一层（照 `ConversationTitler` 的先例）：
 *  - 纯逻辑与措辞都在 `SkillPolish`，这里只做「要不要调、调谁、失败怎么说」三件事；
 *  - 不持状态、不缓存客户端（每次现取：设置页刚改的档案 / Key 立刻生效）；
 *  - 阈值与失败口径能用假客户端在 JVM 里逐条跑——不需要真网络。
 *
 * 三条刻意写死的边界：
 * 1. **本地模型档不调模型**：与标题生成同一条规矩（本地档会抢 prefill、还可能被轻聊提示
 *    整条替换）。直接回 [SkillPolish.TEXT_LOCAL]，不静默、不把草稿改坏。
 * 2. **超时/取消分开**：调用方取消（关掉弹窗）原样抛 [CancellationException]，不能被
 *    当成「这次没改成」写进界面；其它异常才翻成中文失败文案。
 * 3. **异常不原样回显**：上游报错里可能带响应体 / Key 片段，只按类型与状态码说人话。
 */
internal class SkillPolishRunner(
    /** 当前生效的是不是本地模型档（本地档不调模型）。 */
    private val isLocal: () -> Boolean,
    /** 轻量任务客户端（优先任务模型档案，否则当前主配置）；每次现取。 */
    private val taskClient: () -> LLMClient,
    private val io: CoroutineDispatcher = Dispatchers.IO
) {

    /** 一次「改一改」的结果：要么一版可用提案，要么一句说清的失败。 */
    sealed interface Outcome {
        data class Ready(val title: String, val steps: List<String>) : Outcome
        data class Failed(val message: String) : Outcome
    }

    /**
     * 让模型改写一张草稿的标题与步骤；**不改任何状态**（落到草稿要用户点「用这一版」）。
     *
     * @param draft 用户正在看的那张待收下草稿（只在 IO 线程读它的值）
     * @param instruction 用户写的要求（可空；空 = 默认润色）
     */
    suspend fun request(draft: SkillDraftBox.Draft, instruction: String): Outcome = withContext(io) {
        if (isLocal()) return@withContext Outcome.Failed(SkillPolish.TEXT_LOCAL)
        try {
            val reply = taskClient().chat(
                SkillPolish.messages(draft.title, draft.goal, draft.steps, instruction),
                emptyList()
            )
            when (val r = SkillPolish.rewrite(reply.content, draft.title, draft.steps)) {
                is SkillPolish.Rewrite.Changed -> Outcome.Ready(r.title, r.steps)
                SkillPolish.Rewrite.Same -> Outcome.Failed(SkillPolish.TEXT_SAME)
                SkillPolish.Rewrite.Rejected -> Outcome.Failed(SkillPolish.TEXT_UNUSABLE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Outcome.Failed(failureText(t))
        }
    }

    companion object {
        /**
         * 把异常翻成一句能上屏的话（不原样回显 message：可能带整段响应 JSON 或 Key 片段）。
         *
         * 顺序是行为：[LlmHttpException] 也是 `IOException`，先判它才能按状态码说
         * 「Key 不对 / 限流 / 服务端错误」；[SocketTimeoutException] 也是 `IOException`，
         * 先判它才能与「网络不通」分开。每条都带上「草稿没动」——用户最担心的是被改坏。
         */
        fun failureText(t: Throwable): String = when {
            t is PolishUnavailable -> "这次没改成：${t.reason}；草稿没动"
            t is SocketTimeoutException ->
                "这次没改成：模型等太久没回，草稿没动"
            t is LlmHttpException -> when (t.code) {
                401, 403 -> "这次没改成：模型说 Key 不对（${t.code}），去模型页检查后再试；草稿没动"
                429 -> "这次没改成：模型限流了（429），稍后再试；草稿没动"
                in 500..599 -> "这次没改成：模型服务暂时出错（${t.code}），稍后再试；草稿没动"
                else -> "这次没改成：请求被拒绝（${t.code}）；草稿没动"
            }
            t is IOException -> "这次没改成：网络不通，草稿没动"
            else -> "这次没改成（${t.javaClass.simpleName}），草稿没动"
        }
    }
}

/** 生产侧在发出请求前就能判定的「这次不用发」：只带一句写好的中文原因，不带任何配置细节。 */
internal class PolishUnavailable(val reason: String) : Exception(reason)
