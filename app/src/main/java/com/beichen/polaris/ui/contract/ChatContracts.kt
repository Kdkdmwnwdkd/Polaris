package com.beichen.polaris.ui.contract

import android.net.Uri
import androidx.compose.runtime.Stable
import com.beichen.polaris.core.ConversationSummary
import com.beichen.polaris.core.ModelProfile
import com.beichen.polaris.core.TokenUsage
import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.agent.AskUserBroker
import com.beichen.polaris.core.agent.PlanBroker
import com.beichen.polaris.core.agent.RelayBroker
import com.beichen.polaris.core.PromptItem
import com.beichen.polaris.skill.ModelConfig
import com.beichen.polaris.ui.ApprovalRequest
import com.beichen.polaris.ui.ChatUndoFacade
import com.beichen.polaris.ui.FileAttachResult
import com.beichen.polaris.ui.PendingFile
import com.beichen.polaris.ui.RetryState
import com.beichen.polaris.ui.TranslationUi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 对话页契约（R-14）。
 *
 * ## 为什么对话页要拆成 7 个接口再合成一个
 *
 * 对话页用了 51 个成员，是 18 个屏幕里最多的。如果只给它一个 51 成员的接口，那
 * 什么也没解决——它依旧是「一个新接口，里面装着半个 ViewModel」。
 *
 * 拆开的依据不是「按行数平摊」，而是**状态变化的驱动源**：
 *
 * | 子接口 | 变了谁会重组 |
 * |---|---|
 * | [ChatStream] | 每一帧流式 token |
 * | [ChatTurnState] | 一轮开始/结束、审批/计划/追问挂起 |
 * | [ChatTurnActions] | 不因状态变，用户点按钮 |
 * | [ChatApprovalActions] | 同左 |
 * | [ChatComposer] | 打字、贴图、选文件 |
 * | [ChatMessageTools] | 翻译/收藏，单条消息级 |
 * | [ChatContextBar] | 顶栏的模型与会话 |
 *
 * 拆完仍是**一次传一个参数**（[ChatScreenContract] 全继承），因为 Compose 里
 * 传 7 个参数并不会让重组更准——真正决定重组的是读的是哪条 `StateFlow`。
 * 拆的意义在于：每个子接口能单独被假的实现替代，写完一条交互不用把整个 App 拉起来。
 */
@Stable
interface ChatStream {
    val messages: StateFlow<List<UiItem>>
    val isRunning: StateFlow<Boolean>
    val streamDraft: StateFlow<String?>
    val reasoningDraft: StateFlow<String?>
    val sessionUsage: StateFlow<TokenUsage>
    val translatingIndex: StateFlow<Int?>
    val translations: StateFlow<Map<Int, TranslationUi>>
}

/** 一轮的挂起态：中断提示、截断提示、重试、审批、计划、追问。 */
@Stable
interface ChatTurnState {
    val interruptedNotice: StateFlow<String?>
    val truncationNotice: StateFlow<String?>

    /** §11.21.5：本回合花费的一句小票（不值得说时为 null，不显示）。 */
    val receiptNotice: StateFlow<String?>

    /** §11.21.3：agent 写完文件后的撤销气泡（窗口与五档结果都在这里）。 */
    val chatUndo: ChatUndoFacade
    val retryState: StateFlow<RetryState?>
    val pendingApproval: StateFlow<ApprovalRequest?>
    val planPending: StateFlow<PlanBroker.Plan?>
    val askUserPending: StateFlow<AskUserBroker.Question?>

    /** §11.19.2 ②：人机接力的待交接卡片（交回/超时/取消后归 null）。 */
    val relayPending: StateFlow<RelayBroker.Card?>
    fun dismissInterruptedNotice()
    fun dismissTruncationNotice()
    fun dismissReceiptNotice()
}

/** 回合级命令：发、停、重来、换候选、从某轮删、从某轮重问。 */
@Stable
interface ChatTurnActions {
    fun send()
    fun stop()
    fun regenerate()
    fun switchVariant(turnIndex: Int, delta: Int)
    fun deleteFromTurn(turnIndex: Int)

    /** 以第 [turnIndex] 轮的用户文本为起点重新提问（会截断其后内容）。 */
    fun reaskFromTurn(turnIndex: Int, text: String)

    // 2026-11-16：删掉 beginVoiceCapture / endVoiceCapture。
    // 它们服务于「聊天页弹系统识别页」那条路——录音在系统进程里，所以要在页面侧
    // 管一个麦克风租约。系统识别删掉后，录音改由 LocalSpeechInput 自己申请与释放
    // （在录音线程的 finally 里放，比页面管更靠得住），这两条接口就没有调用方了。
}

/** 审批 / 计划的四种答复 + 追问选择。 */
@Stable
interface ChatApprovalActions {
    fun approveOnce()
    fun approveAlways()
    fun approvePlan(planId: String)
    fun rejectPlan(planId: String, reason: String)

    /** §11.19.2 ②：用户做完接手的事，点「我处理好了，交回」。 */
    fun handBackRelay(cardId: String)
    fun denyApproval()
    fun answerAskUser(questionId: String, choice: String)
}

/**
 * 输入区。
 *
 * [input] 是**只读**的 [StateFlow]，写必须走 [setInput] / [editInput]。
 *
 * 为什么不再暴露 [MutableStateFlow]：原先那样做，是为了让「读到当前值再追加」
 * （语音追加、@ 文件补全）能一行写完。代价是 UI 层拿到引用就能随意赋值——
 * 这恰恰是 W-31 的原始缺陷：界面持有一份本地副本，与真实值不同步。
 *
 * 现在读改写由 [editInput] 在 owner 内部用 CAS 一次完成：调用方只提供变换函数，
 * 不需要（也无法）持有副本，原子性由实现保证。
 */
@Stable
interface ChatComposer {
    val input: StateFlow<String>
    val pendingImages: StateFlow<List<String>>
    val pendingFiles: StateFlow<List<PendingFile>>
    suspend fun attachImageFromUri(uri: Uri): Boolean
    suspend fun attachFileFromUri(uri: Uri): FileAttachResult
    fun removePendingImage(url: String)
    fun removePendingFile(name: String)

    /** 整体替换输入框文本（用户输入、草稿回填）。 */
    fun setInput(text: String)

    /**
     * 原子读改写：拿到当前文本、返回新文本。
     *
     * 语音追加、@ 文件补全、提示词插入都走这里。**不要在 transform 里做副作用**——
     * 并发下可能重跑多次。
     */
    fun editInput(transform: (String) -> String)
}

/** 单条消息上的工具：翻译、收藏。 */
@Stable
interface ChatMessageTools {
    fun translateMessage(index: Int, text: String, target: String = "中文")
    fun clearTranslation(index: Int)
    fun toggleBookmark(role: String, text: String, timeMs: Long): Boolean
    fun isBookmarked(role: String, text: String): Boolean

    /** §11.19.2 ③：过程流里标一步「这步不该这么点」——记进标注表与记忆库（只提醒不拦截）。 */
    fun markStep(key: String)
}

/** 顶栏与「这条消息属于哪个会话」：模型档案、上下文窗口、提示词入口。 */
@Stable
interface ChatContextBar {
    val activeConversationId: StateFlow<String?>
    val generatingConvId: StateFlow<String?>
    val activeProfileId: StateFlow<String>
    val modelReady: StateFlow<Boolean>
    val config: StateFlow<ModelConfig>
    val localActive: StateFlow<String>
    val profiles: StateFlow<List<ModelProfile>>
    val conversations: StateFlow<List<ConversationSummary>>
    val prompts: StateFlow<List<PromptItem>>
    /**
     * §11.21.5 ①：执行取向（快 / 稳）。真源是设置里的「先计划后执行」，对话页输入区
     * 只读这一位、切换时写回同一个开关——不另立一份，避免两处显示打架。
     */
    val planMode: StateFlow<Boolean>
    fun setPlanMode(enabled: Boolean)
    fun switchProfile(id: String)
    fun newConversation()
    fun insertPromptIntoInput(content: String)
    fun workspacePaths(): List<String>
}

/** 对话页实际拿到的全部能力，7 个子接口的合成。 */
@Stable
interface ChatScreenContract :
    ChatStream, ChatTurnState, ChatTurnActions, ChatApprovalActions,
    ChatComposer, ChatMessageTools, ChatContextBar
