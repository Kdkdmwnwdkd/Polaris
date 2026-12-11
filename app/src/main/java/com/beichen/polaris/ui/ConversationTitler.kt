package com.beichen.polaris.ui

import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.TitleLogic
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 首轮对话后的 AI 标题（W-26，补缺口 #33：抽屉里的会话总叫「新对话」）。
 *
 * ## 为什么单独一层
 * 这段逻辑原先嵌在 `ChatViewModel.maybeGenerateTitle` 里，五十来行，规则不少，
 * 判据为零。它有四条独立的「什么时候该动手」：
 *
 *  1. 内容得有信息量——「你好」「在吗」不值得花一次模型调用；
 *  2. 标题得还是自动生成的——用户手改过的标题**永远不覆盖**；
 *  3. 本地档**不调模型**（真机教训：本地轻聊档会把「标题生成器」的系统提示整条换掉，
 *     模型于是开始自我介绍，1.5 秒换来一个错标题，还和 prefill 抢 CPU）；
 *  4. 失败静默——标题不是主流程，出错保持原标题。
 *
 * 四条都只在真机上才看得见结果，以前只能靠读代码确认。搬出来后
 * `ConversationTitlerTest` 用假存储 + 假客户端逐条跑。
 *
 * ## 线程
 * 生成是网络动作，必须在 IO 上跑；但「读当前标题」「判断是不是自动标题」在调用线程完成，
 * 这样并发两轮对话时判定用的是**发起时**的标题，而不是 1.5 秒后的。
 * 写回（rename + 刷新列表）在 IO 协程里，与生成同一条线，不会出现「先刷新再改名」。
 */
internal class ConversationTitler(
    private val scope: CoroutineScope,
    /** 当前标题；会话不存在返回 null。 */
    private val titleOf: (String) -> String?,
    /** 落盘改名。 */
    private val rename: (String, String) -> Unit,
    /** 改名后刷新抽屉列表。 */
    private val onRenamed: () -> Unit,
    /** 当前是否本地推理档（本地不走模型，直接截取首句）。 */
    private val isLocalProvider: () -> Boolean,
    /** 任务模型客户端（轻量任务专用档案）。 */
    private val taskClient: () -> LLMClient,
    private val log: (String) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO
) {

    /**
     * 首轮回答完成后调用；不满足条件就什么都不做。
     *
     * @param convId 被生成标题的会话（在途生成时可能是后台会话，不是当前显示的那个）
     * @param userText 用户这一轮说的话
     */
    fun maybe(convId: String, userText: String) {
        if (!TitleLogic.worthGenerating(userText)) return

        // 读失败按空标题处理：读不到就当「还是默认值」，让它有机会被生成。
        val current = runCatching { titleOf(convId) }.getOrNull().orEmpty()
        val autoTitle = userText.trim().take(TitleLogic.MAX_CHARS)
        // isNotBlank 才比较：空标题 / null 一律视为可覆盖。
        if (current.isNotBlank() && current != DEFAULT_TITLE && current != autoTitle) return

        if (isLocalProvider()) {
            // 本地档只截首句：不花一次前向，也不会拿到「助手自我介绍」当标题。
            val quick = TitleLogic.clean(userText) ?: return
            if (quick == current) return
            scope.launch(io) {
                runCatching {
                    rename(convId, quick)
                    onRenamed()
                }
                log("标题（本地截取，未调用模型）：$quick")
            }
            return
        }

        scope.launch(io) {
            runCatching {
                val reply = taskClient().chat(
                    listOf(
                        SystemMessage(SYSTEM_PROMPT),
                        UserMessage(userText.take(1000))
                    ),
                    emptyList()
                )
                // 清洗不出来（空回复、纯标点）就保持原标题——宁可不改，也不改坏。
                val title = TitleLogic.clean(reply.content) ?: return@launch
                rename(convId, title)
                onRenamed()
                log("AI 标题生成：$title")
            }.onFailure {
                // 取消不是失败：App 退出时不记「生成失败」的噪声日志。
                if (it is kotlinx.coroutines.CancellationException) throw it
                log("AI 标题生成失败（保持原标题）：${it.message}")
            }
        }
    }

    companion object {
        /** 新建会话的默认名；等于它才允许被覆盖。 */
        const val DEFAULT_TITLE = "新对话"

        /**
         * 只输出标题本身。历史教训：模型爱写「标题：xxx」或直接解释一段，
         * [TitleLogic.clean] 会在收到后兜一层，但提示词里先说明能少一半脏输出。
         */
        const val SYSTEM_PROMPT =
            "你是会话标题生成器。根据用户的第一句话生成 6~12 个字的中文标题，" +
                "概括意图即可；只输出标题本身，不要引号、不要标点、不要解释。"
    }
}
