package com.beichen.polaris.ui

import com.beichen.polaris.core.llm.LlmHttp
import com.beichen.polaris.core.llm.ModelPricing
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
// R-14：窄接口都在 ui.contract 包，实现类要认全 30 个契约；逐个 import 占近 20 行（>1500 行冻结），故通配符。
import com.beichen.polaris.ui.contract.*
import java.io.ByteArrayOutputStream
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.beichen.polaris.automation.adb.AdbBackendProvider
import com.beichen.polaris.automation.shizuku.ShizukuBackendProvider
import com.beichen.polaris.automation.ApprovalBridge
import com.beichen.polaris.automation.AutomationBridge
import com.beichen.polaris.automation.AutomationPrefs
import com.beichen.polaris.automation.DeviceContext
import com.beichen.polaris.automation.DeviceContextStore
import com.beichen.polaris.core.runtime.AgentLoopFactory
import com.beichen.polaris.core.runtime.AgentRuntime
import com.beichen.polaris.core.runtime.RunSource
import com.beichen.polaris.core.runtime.RuntimeSessions
import com.beichen.polaris.pit.PitStore
import com.beichen.polaris.compensate.CompensationStore
import com.beichen.polaris.effects.DependencyStore
import com.beichen.polaris.pit.DoneLibraryStore
import com.beichen.polaris.core.pit.PitSite
import com.beichen.polaris.notdone.NotDoneStore
import com.beichen.polaris.automation.PageStamp
import com.beichen.polaris.core.agent.TurnGauge
import com.beichen.polaris.core.agent.TurnObservers
import com.beichen.polaris.core.agent.DoneLibrary
import com.beichen.polaris.core.agent.HistoryCompactor
import com.beichen.polaris.core.agent.toPriorTurn
import com.beichen.polaris.core.capability.CapabilityAuditReporter
import com.beichen.polaris.core.capability.ToolActivationStore
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.StartupMark
import com.beichen.polaris.core.agent.ConnectivityNetworkRecoveryWaiter
import com.beichen.polaris.core.ConfigStore
import com.beichen.polaris.core.CompletionNotifier
import com.beichen.polaris.core.Consent
import com.beichen.polaris.core.ConversationRecord
import com.beichen.polaris.core.DraftStore
import com.beichen.polaris.core.PromptDeleteResult
import com.beichen.polaris.core.llm.ProviderCatalog
import com.beichen.polaris.core.llm.runCancellable
import com.beichen.polaris.core.PromptItem
import com.beichen.polaris.core.PromptStore
import com.beichen.polaris.core.PromptUpsertResult
import com.beichen.polaris.core.conversationToMarkdown
import com.beichen.polaris.core.Bookmark
import com.beichen.polaris.core.BookmarkStore
import com.beichen.polaris.core.ConversationStore
import com.beichen.polaris.core.ConversationSummary
import com.beichen.polaris.core.ModelProfile
import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.ProviderManager
import com.beichen.polaris.core.llm.ErrorText
import com.beichen.polaris.core.llm.KeyPoolRuntime
import com.beichen.polaris.core.llm.KeyPoolStore
import com.beichen.polaris.core.AgentEvent
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.ToolApproval
import com.beichen.polaris.core.TokenUsage
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.toMsgRecord
import com.beichen.polaris.core.toUiItems
import com.beichen.polaris.core.llm.local.DownloadedModel
import com.beichen.polaris.core.llm.local.GgufCatalogEntry
import com.beichen.polaris.core.llm.local.GgufModelStore
import com.beichen.polaris.core.llm.local.GpuMode
import com.beichen.polaris.runtime.wrapLocalLlm
import com.beichen.polaris.runtime.lease.TerminalLeases
import com.beichen.polaris.core.llm.local.LocalLlamaClient
import com.beichen.polaris.core.llm.local.LocalLlamaEngine
import com.beichen.polaris.core.llm.local.LocalLlamaSetting
import com.beichen.polaris.skill.JsEngine
import com.beichen.polaris.skill.ModelConfig
import com.beichen.polaris.skill.RhinoJsEngine
import com.beichen.polaris.skill.SkillExecutor
import com.beichen.polaris.skill.SkillLoader
import com.beichen.polaris.core.job.JobNotifier
import com.beichen.polaris.core.job.JobRunner
import com.beichen.polaris.core.job.JobStore
import com.beichen.polaris.tools.LoadSkillLogic
import java.io.IOException
import okhttp3.Request
import com.beichen.polaris.skill.market.MarketInstallPreview
import com.beichen.polaris.skill.market.MarketSource
import com.beichen.polaris.skill.market.MarketUiItem
import com.beichen.polaris.memory.MemoryItem
import com.beichen.polaris.audio.AudioGraph
import com.beichen.polaris.core.voice.Activity
import com.beichen.polaris.core.voice.InterruptDecision
import com.beichen.polaris.core.voice.InterruptPolicy
import com.beichen.polaris.core.voice.RequestSource
import com.beichen.polaris.memory.MemoryAutoCapture
import com.beichen.polaris.memory.MemoryStore
import com.beichen.polaris.core.container.RootfsManager
import com.beichen.polaris.core.capability.Capability
import com.beichen.polaris.core.capability.CapabilityResolution
import com.beichen.polaris.automation.shizuku.ShizukuShell
import com.beichen.polaris.automation.SystemRoleProbe
import com.beichen.polaris.automation.PermissionHolderProbe
import com.beichen.polaris.core.llm.primOrNull
import kotlinx.serialization.json.contentOrNull
import com.beichen.polaris.core.agent.AskUserBroker
import com.beichen.polaris.core.agent.ApprovalTurn
import com.beichen.polaris.core.agent.AgentRunService
import com.beichen.polaris.core.agent.AgentRunState
import com.beichen.polaris.core.agent.AgentRunStateStore
import com.beichen.polaris.core.agent.StartupRecovery
import com.beichen.polaris.core.agent.AutoResumeDecision
import com.beichen.polaris.core.agent.AutoResumeInput
import com.beichen.polaris.core.agent.AutoResumePolicy
import com.beichen.polaris.core.agent.ApprovalGrant
import com.beichen.polaris.core.agent.ApprovalGrouping
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.agent.ApprovalScope
import com.beichen.polaris.core.agent.ApprovalPreview
import com.beichen.polaris.core.agent.EgressGuard
import com.beichen.polaris.core.agent.productionSeams
import com.beichen.polaris.core.agent.awaitApprovalDecision
import com.beichen.polaris.core.agent.PlanBroker
import com.beichen.polaris.core.agent.PermissionConfig
import com.beichen.polaris.core.agent.PermissionRole
import com.beichen.polaris.core.agent.RelayBroker
import com.beichen.polaris.core.agent.TitleLogic
import com.beichen.polaris.core.agent.journal.RunJournal
import com.beichen.polaris.core.agent.journal.TurnJournal
import com.beichen.polaris.core.text.MentionLogic
import com.beichen.polaris.core.text.TranslateLogic
import com.beichen.polaris.core.undo.PendingUndoBooks
import com.beichen.polaris.core.workspace.FileBackupStoreFactory
import com.beichen.polaris.core.workspace.WorkspacePaths
import com.beichen.polaris.core.workspace.WorkspaceStore
import com.beichen.polaris.core.agent.TodoStore
import com.beichen.polaris.core.mcp.McpServerStore
import com.beichen.polaris.mcp.McpToolsController
import com.beichen.polaris.workflow.Workflow
import com.beichen.polaris.workflow.WorkflowScheduler
import com.beichen.polaris.workflow.WorkflowStore
import com.beichen.polaris.core.capability.shellCapabilitySnapshot
import com.beichen.polaris.automation.screenCapabilitySnapshot
import com.beichen.polaris.core.terminal.TerminalSessionPool
import com.beichen.polaris.core.terminal.backend.TerminalBackendFactory
import com.beichen.polaris.core.terminal.backend.SshBackendProvider
import com.beichen.polaris.core.terminal.backend.SshBinaryLocator
import com.beichen.polaris.core.terminal.backend.SshProfile
import com.beichen.polaris.core.terminal.backend.SshProfileResult
import com.beichen.polaris.core.terminal.backend.normalizeSshProfile
import com.beichen.polaris.core.terminal.backend.createTerminalBackendFactory
import com.beichen.polaris.tools.ToolAssembler
import com.beichen.polaris.tools.ToolDeps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

/** `SkillUiInfo` / `SkillToolInfo` 已搬到 SkillUi.kt（纯数据，不必占这个冻结文件的行数）。 */

/**
 * UI 与业务的唯一桥梁：持有注册表、Agent 循环与配置，对外只暴露 StateFlow。
 * 业务规则（工具注册、循环策略、Skill 接入）都在这里组装，Compose 只负责渲染。
 */

/** W-28：@提及文件的单文件/总量上限（字符）。 */
private const val MENTION_PER_FILE_LIMIT = 8_000
private const val MENTION_TOTAL_LIMIT = 24_000
/** W-28：项目规则文件（AGENTS.md/README）注入上限。 */
private const val PROJECT_RULES_LIMIT = 4_000

class ChatViewModel(private val app: Application) : AndroidViewModel(app),
    BookmarksContract, LogsContract, MemoryBankContract, PromptLibraryContract,
    WorkflowContract, SkillLibraryContract, SkillMarketContract,
    ChatAppearanceContract, PermissionStatusContract, ConversationListContract, ConsoleContract,
    ChatScreenContract, ModelProfilesContract, LocalModelContract, ModelConfigContract,
    AppSettingsContract, ToolGroupContract, BackupContract, SettingsScreenContract {

    private val startup = StartupMark() // 启动分段计时：把「初始化慢」变成可归因的数字

    private val workspace = File(app.filesDir, "agent_workspace")

    /** B 批：Agent 写文件的自动备份仓——每次 write_file / edit_file 前留旧内容，编辑器一键回滚；
     * 与 [com.beichen.polaris.core.workspace.CheckpointStore]（整目录手动快照）互补（它是人工拍点，这个自动留底）。 */
    private val fileBackupStore = FileBackupStoreFactory.default(app)

    /** §11.21.3：对话页撤销气泡；③ 起窗口带磁盘存根，进程被杀/切会话后仍能按，会话归属由存根判。 */
    override val chatUndo = ChatUndoFacade({ fileBackupStore.restoreDetailed(it).ok }, book = PendingUndoBooks.file(File(app.filesDir, "undo/pending.tab"), { fileBackupStore.has(it) }) { _activeConversationId.value })

    /** B 批：Agent 长任务的运行态存储（用于进程被杀后的恢复提示）。 */
    private val agentRunStateStore = AgentRunStateStore(File(app.filesDir, "agent_run_state.json"))

    /**
     * 冷启动对账的结论，交给类体**末尾**的 init 去做自动续跑。为什么要绕这一道：对账写在上面那个 init 里、跑在 IO 线程，
     * 而自动续跑要用 `_activeConversationId`（本类第 1150 行才初始化）和 [modelReady]；直接跑的话低端机上 IO 协程会抢在属性
     * 初始化之前执行——2026-11-09 模拟器上就是这么 NPE 的。用一个 Deferred 把「结果」和「执行」拆开，时序问题就没了。
     *
     * 类型是 [StartupRecovery] 而不是单个运行态：自动续跑必须同时知道「日志里有没有结局未知的写操作」，否则它会在一份
     * 「可能已经写过」的历史上再发一句「继续」。两件事在同一条 IO 链上先后完成，Deferred 一 complete 就代表**两份证据都到齐**。
     * 必定 complete（含异常路径），否则末尾的 await 会永远挂着，功能静默失效。
     */
    private val runStateReady = CompletableDeferred<StartupSnapshot?>()

    /**
     * 两份证据的合流点：自动续跑要同时知道「任务做到哪」与「日志里有没有结局未知的写」。
     * 合成一个对象而不是传两个参数，是为了让「只拿到一半」在类型上不可能——这正是第七批要修的那个洞（续跑先于日志扫描）。
     */
    private data class StartupSnapshot(val state: AgentRunState?, val journal: StartupRecovery)

    /**
     * R1：回合日志。目录 `filesDir/run-journal`，只保留最近 20 个回合。
     *
     * 与 [agentRunStateStore] 的分工：那个记「整个任务跑到第几步」，给用户看进度；
     * 这个记「本回合每个工具调用越没越过执行边界」，给恢复逻辑判「能不能重放」。
     * 前者丢失只是提示不准，后者丢失会导致写操作被执行两次——所以它单独一行一条 fsync。
     */
    private val runJournal = RunJournal(File(app.filesDir, "run-journal"))

    /** 回合日志的运行时门面（写失败降级，不拖垮回合）。 */
    private val turnJournal = TurnJournal(runJournal)

    /**
     * 上次进程被杀留下的孤儿调用说明，**只注入下一轮请求一次**。
     *
     * 不落库：它是恢复期的临时上下文，写进会话会在用户切分支/导出时变成一段
     * 出现在错误位置的助手发言。用完即清（见 [send]）。
     */
    @Volatile
    private var pendingRecoveryNote: String? = null

    /**
     * B 批：上次任务被系统中断时的提示语（启动时对账得到，非 null 则展示一次）。
     */
    private val _interruptedNotice = MutableStateFlow<String?>(null)
    override val interruptedNotice: StateFlow<String?> = _interruptedNotice.asStateFlow()

    /** 用户点「知道了」后关闭恢复提示。 */
    override fun dismissInterruptedNotice() {
        _interruptedNotice.value = null
    }

    /**
     * 打断类提示是**瞬时**的：写完自动撤回，不用用户点「知道了」。
     *
     * 与恢复提示共用 [interruptedNotice] 是安全的：恢复提示只在冷启动 reconcile 时写，
     * 那一刻不可能有在跑的回合。清之前比对内容，防止定时器误删期间写入的恢复提示。
     */
    private fun showInterruptNotice(text: String) {
        _interruptedNotice.value = text
        viewModelScope.launch {
            delay(INTERRUPT_NOTICE_MS)
            if (_interruptedNotice.value == text) _interruptedNotice.value = null
        }
    }

    /**
     * 推进运行态：记一步工具完成（C 批）。
     *
     * 单独抽出来是为了让「工具事件处理」保持纯展示逻辑，落盘细节集中在一处。
     */
    private fun advanceRunState(toolName: String) {
        runCatching { agentRunStateStore.advance(toolName) }
    }

    /**
     * 自动续跑：冷启动发现上次任务被系统中断时，替用户发一句「继续」。
     * 判定全交给 [AutoResumePolicy]（纯函数，能被 harness 逐条断言）；执行复用 [send]
     * （上下文拼接、历史、落盘、打断仲裁都不重写），代价是界面多一条用户气泡「继续」。
     * 入参是 [StartupSnapshot]：unknownWrites 必须一起送进裁决（见 [StartupRecovery]）。
     */
    private fun autoResumeIfPossible(snapshot: StartupSnapshot) {
        val state = snapshot.state
        val recovery = snapshot.journal
        val verdict = AutoResumePolicy.decide(
            AutoResumeInput(
                state = state,
                nowMs = System.currentTimeMillis(),
                activeSessionId = _activeConversationId.value,
                sessionExists = state != null &&
                    runCatching { conversationStore.load(state.sessionId) != null }.getOrDefault(false),
                enabled = settingsFacade.autoResume.value,
                hasModel = modelReady.value,
                isRunning = isRunning.value,
                // 输入框非空 = 用户正在打字。自动续跑要往输入框写「继续」，那会把敲了一半的字清掉——宁可这一轮不跑。
                inputBlank = composer.text.isBlank(),
                // 结局未知的写操作数。不传这个字段，判定表就看不见「可能已经写过」，自动续跑会把同一件事做第二遍。
                unknownWrites = recovery.unknownWrites,
            )
        )
        if (verdict.message.isNotBlank() && verdict.overrideNotice) {
            _interruptedNotice.value = verdict.message
        }
        if (verdict.decision != AutoResumeDecision.RESUME) {
            AgentLogger.i("Chat", "自动续跑未执行：${verdict.reason}")
            return
        }
        agentRunStateStore.markAutoResumeAttempt()
        AgentLogger.i("Chat", "自动续跑：会话 ${state?.sessionId?.take(8)} 第 ${state?.stepIndex} 步")
        composer.set(AUTO_RESUME_TEXT)
        send()
    }

    /**
     * 用户这句话是否在要求「继续上次被中断的任务」（C 批）。
     *
     * 只认**很短**的续跑指令（继续 / 接着 / 接着做 / 继续做 / resume / continue），
     * 避免把「继续帮我写个函数」这种普通请求误判成续跑——那会把无关的
     * 上次任务摘要塞进新一轮上下文，反而干扰模型。
     */
    private fun isResumeIntent(text: String): Boolean {
        val t = text.trim().removeSuffix("。").removeSuffix(".").removeSuffix("！").removeSuffix("!").trim()
        if (t.isEmpty() || t.length > 12) return false
        return t in setOf(
            "继续", "接着", "接着做", "继续做", "继续吧", "接着吧",
            "继续刚才的", "继续刚才那个", "resume", "continue"
        )
    }

    /** 自动化总开关持久化。 */
    private val automationPrefs = AutomationPrefs(app)

    /**
     * 自动化状态流：供设置页实时反映开关与服务连接情况。
     * 3.1 第三批拆出，实现见 [SettingsFacade]（getter 惰性求值，构造期无人读它）。
     */
    override val automationEnabled: StateFlow<Boolean> get() = settingsFacade.automationEnabled

    private val _serviceConnected = MutableStateFlow(AutomationBridge.service != null)
    override val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

    /**
     * 权限 / 调试通道域（3.1 第四批拆出，实现见 [PermissionFacade]）。
     * 写点全在 facade，这里只做转发；能力就绪度由下面的转发层显式重算
     * （构造期双向引用会让 K1 类型推断判死，所以依赖只能单向）。
     */
    private val permissionFacade = PermissionFacade(app, viewModelScope)

    /** 通知访问权限是否已授予（供感知层卡片展示）。 */
    override val notificationGranted: StateFlow<Boolean> get() = permissionFacade.notificationGranted

    /** 使用情况访问权限是否已授予（供感知层卡片展示）。 */
    override val usageGranted: StateFlow<Boolean> get() = permissionFacade.usageGranted

    /**
     * 是否已在电池优化白名单（P0 权限引导，2026-10-21）。
     *
     * 只影响「长任务会不会被系统掐断」，不影响任何工具能不能用——所以它不在
     * `pendingGrantCount` 的计数里，只有引导页单独展示。
     */
    override val batteryUnrestricted: StateFlow<Boolean> get() = permissionFacade.batteryUnrestricted

    /** 调试通道（Shizuku）状态（W-13 B）。 */
    val shizukuStatus: StateFlow<ShizukuShell.Status> get() = permissionFacade.shizukuStatus

    /** 界面四态（未安装 / 已装未启动 / 未授权 / 就绪）——文案与按钮动作都由它决定。 */
    override val shizukuUiState: StateFlow<ShizukuShell.UiState> get() = permissionFacade.shizukuUiState

    /** 重新探测调试通道状态（进入权限页 / 授权回调后调用）。 */
    override fun refreshShizukuStatus() {
        // 探测在 IO 上跑（binder IPC 不占主线程）；能力链必须在探测**完成之后**重算——同步调读到的是上一轮的 shizukuReady。
        permissionFacade.refreshShizukuStatus { capabilityReadiness.refresh() }
    }

    /**
     * 调试通道入口动作（权限页「去开启/去授权」）：
     *  - 未运行 → 拉起 Shizuku（未安装则打开应用商店页）；
     *  - 未授权 → 发起授权请求（弹窗由 Shizuku 提供，结果回调后刷新）；
     *  - 就绪 → 仅刷新状态。
     */
    override fun handleShizukuAction(context: Context) {
        // 探测在 IO 上跑，完成后 facade 回调重算能力链；不能在这行之后同步 refresh——那一刻 uid/权限都还是旧值。
        permissionFacade.handleShizukuAction(context) { capabilityReadiness.refresh() }
    }

    /** 当前设备上下文快照（L4 主动感知）：供自动化页展示 Agent 实时感知到的手机状态。 */
    override val deviceContext: StateFlow<DeviceContext> get() = permissionFacade.deviceContext

    /* ------------------- L7/L5 技能库（第六批拆出 SkillController） ------------------- */

    /**
     * 技能库整块搬进 [SkillController]：装载（assets + filesDir）、导入/卸载/脚本授权、
     * 技能中心要的 [skillInfos] 与 [importStatus]，都在那边。这里只留 override 转发。
     *
     * 注 [fetchPackage] 而不是把市场传进来：URL 取包必须走市场那条（协议白名单 +
     * 8MB 上限 + 超时），而市场装完插件又要回调技能刷新——两边直接互持就成环。
     * 两个回调把环断开，且「谁依赖谁」在签名上一眼可见。
     *
     * lambda 在**调用时**才求值，那时 `market` 早已初始化（它声明在本字段之后），没有初始化顺序问题；这一点与 11-09 那次 NPE（facade 早于字段就绪）的区别是这里没有协程在构造期间抢跑。
     */
    private val skillsCtl = SkillController(
        app = app,
        scope = viewModelScope,
        fetchPackage = { url -> market.fetchPackage(url) },
        startup = startup,
    )

    /** 技能中心卡片（含 L5 安全策略摘要）。 */
    override val skillInfos: StateFlow<List<SkillUiInfo>> get() = skillsCtl.skillInfos

    /** 导入/卸载的一次性提示；reload 不清它。 */
    override val importStatus: StateFlow<String?> get() = skillsCtl.importStatus

    /* ------------------------- W-48 插件市场（3.1 拆出 MarketFacade） ------------------------- */

    /**
     * 市场域整块搬进 [MarketFacade]：字段（五条 StateFlow + 补刷标记）与方法
     * （刷新/增删源/装/卸）都在那边，这里只留 override 转发——契约一行没动，
     * 页面拿到的仍是同一个接口。
     *
     * 与 VM 的全部接触面就三个注入点：已装列表（技能库的仓库实例，同一个对象）、
     * 装/卸后刷新技能快照（skillsCtl.reload）、协程作用域。
     */
    private val market: MarketFacade = MarketFacade(app, skillsCtl.importRepo, viewModelScope, skillsCtl::reload, startup)

    /** 已配置的市场源（含顺序即用户添加顺序）。 */
    override val marketSources: StateFlow<List<MarketSource>> get() = market.marketSources

    /** 合并去重后的插件列表（含本机安装态）。 */
    override val marketItems: StateFlow<List<MarketUiItem>> get() = market.marketItems

    /** 正在刷新索引（按钮置灰 + 顶部进度提示的唯一判据）。 */
    override val marketLoading: StateFlow<Boolean> get() = market.marketLoading

    /** 正在安装/卸载的插件 id（同一时刻只允许一个，避免并发写同一目录）。 */
    override val marketBusyId: StateFlow<String?> get() = market.marketBusyId

    /** 面向用户的一行状态（成功/失败/源为空），UI 原样展示。 */
    override val marketStatus: StateFlow<String?> get() = market.marketStatus

    /** 已下载、待确认的安装（非空即弹确认框，见 facade 里「为什么下载完不直接落盘」）。 */
    override val marketPending: StateFlow<MarketInstallPreview?> get() = market.marketPending

    /** 刷新全部市场源（同一时刻只允许一次；多源串行拉取，见 facade）。 */
    override fun refreshMarket() = market.refreshMarket()

    /** 添加市场源（true = 已添加并开始刷新；false = 非法/重复）。 */
    override fun addMarketSource(raw: String): Boolean = market.addMarketSource(raw)

    /** 删除市场源（同时把它的条目从当前列表里移除，不等下次刷新）。 */
    override fun removeMarketSource(url: String) = market.removeMarketSource(url)

    /** 安装/更新一个插件（复用 SkillImportRepository，含 id 一致性校验）。 */
    override fun installMarketPlugin(id: String) = market.installMarketPlugin(id)

    /** 确认安装（只有此时才解压落盘）。 */
    override fun confirmMarketInstall() = market.confirmMarketInstall()

    /** 取消待确认的安装。 */
    override fun cancelMarketInstall() = market.cancelMarketInstall()

    /** 卸载一个已装插件（只删本地目录，市场列表保留该条目）。 */
    override fun uninstallMarketPlugin(id: String) = market.uninstallMarketPlugin(id)

    /** L8 运行日志落盘目录：filesDir/logs/agent-<yyyyMMdd>.log（core 内部异步写盘）。 */
    private val logDir = File(app.filesDir, "logs")

    /** L9 记忆库：跨会话长期记忆，持久化到 filesDir/memory/memory.json。 */
    private val memoryStore = MemoryStore(File(app.filesDir, "memory"))

    /** §11.17.5 第三格：草稿箱接上磁盘（filesDir/skill-drafts.json）——重启后待收下 / 试用 / 常用 / 停用都在；重复构造幂等。 */
    private val skillDraftLoaded = com.beichen.polaris.core.agent.SkillDraftBox.attach(com.beichen.polaris.core.agent.SkillDraftStore(File(app.filesDir, "skill-drafts.json")), System.currentTimeMillis())

    /** 系统 TTS（W-16）。进程级单例，见 [AudioGraph]——桌宠要共用同一个引擎。 */
    private val speaker = AudioGraph.speaker(app)

    /**
     * 声音仲裁器：麦克风与扬声器只能有一个持有者，这个位置根治了「播报中点麦克风
     * 会录到自己声音」。2026-11-13 改为进程级共享：它的不变量是进程级的，而当时
     * 只在 ViewModel 内唯一——桌宠一上线就是两个仲裁器，互相看不见。
     */
    private val voiceArbiter = AudioGraph.arbiter(app)

    /** 当前语音输入持有的麦克风租约（null = 没在录）。 */

    // —— 本地 llama.cpp 推理（九步第 3 步）————————————————————————

    /**
     * 本地模型这一摊子的所有者：参数、模型文件、下载进度、GPU 结论全在 [ModelSettings]。
     * 这里只转发流与动作，UI 的调用点与类型一个没变（名字都保留）。
     */
    private val modelSettings = ModelSettings(
        context = app,
        scope = viewModelScope,
        switchToLocalProvider = ::useLocalProvider,
        onStatus = { skillsCtl.setStatus(it) },
    )

    /** 连接测试与日志要读这两个，故保留同名只读视图，避免把存储细节再抄一遍。 */
    internal val localSetting: LocalLlamaSetting get() = modelSettings.setting
    internal val modelStore: GgufModelStore get() = modelSettings.files

    override val localModels: StateFlow<List<DownloadedModel>> = modelSettings.models
    override val localActive: StateFlow<String> = modelSettings.active
    override val localLoaded: StateFlow<Boolean> = modelSettings.loaded
    override val localDownloading: StateFlow<Pair<String, Float?>?> = modelSettings.downloading
    override val localNCtx: StateFlow<Int> = modelSettings.nCtx
    override val localThreads: StateFlow<Int> = modelSettings.threads
    override val localMaxTokens: StateFlow<Int> = modelSettings.maxTokens
    override val localAgentMode: StateFlow<Boolean> = modelSettings.agentMode
    override val localGpuMode: StateFlow<GpuMode> = modelSettings.gpuMode
    override val localSafeMode: StateFlow<Boolean> = modelSettings.safeMode
    override val localResourceTierLock: StateFlow<String> = modelSettings.resourceTierLock
    override val localGpuCrashNote: StateFlow<String> = modelSettings.gpuCrashNote
    override val localGpuSummary: StateFlow<String> = modelSettings.gpuSummary

    /** 页签 onResume / 下载完成后调用。 */
    override fun refreshLocalModels() = modelSettings.refresh()

    override fun setActiveLocalModel(fileName: String) = modelSettings.setActive(fileName)

    override fun deleteLocalModel(fileName: String) = modelSettings.delete(fileName)

    override fun unloadLocalModel() = modelSettings.unload()

    override fun downloadLocalModel(entry: GgufCatalogEntry) = modelSettings.download(entry)

    override fun importLocalModel(uri: Uri) = modelSettings.import(uri)

    override fun setLocalNCtx(v: Int) = modelSettings.setCtx(v)

    override fun setLocalThreads(v: Int) = modelSettings.setThreads(v)

    override fun setLocalMaxTokens(v: Int) = modelSettings.setMaxTokens(v)

    override fun setLocalAgentMode(on: Boolean) = modelSettings.setAgentMode(on)

    override fun setLocalSafeMode(on: Boolean) = modelSettings.setSafeMode(on)

    override fun setLocalGpuMode(mode: GpuMode) = modelSettings.setGpuMode(mode)

    override fun setLocalResourceTierLock(name: String) = modelSettings.setResourceTierLock(name)

    /**
     * W-70：选中本地模型即把当前档案切到本地供应商。
     *
     * 真机反馈（2026-10-28 录屏 + 日志）：用户在配置页把供应商标成群「本地模型（内置）」、
     * 测试连接显示「连接正常」，但那是编辑区的临时值——没点「保存」就没写进 config，
     * 发消息时照旧打到 api.agnes-ai.cn，本地引擎一次都没启动。
     *
     * 只改 providerId，**不清 baseUrl/apiKey**：清空会让用户切回云端时得重填 Key，
     * 留着无害（本地客户端不读），且让「本地 ⇄ 云端」切换可逆。
     */
    private fun useLocalProvider() {
        val current = modelCtl.config.value
        if (current.providerId == ProviderCatalog.STYLE_LOCAL_LLAMA) return
        updateConfig(current.copy(providerId = ProviderCatalog.STYLE_LOCAL_LLAMA))
        AgentLogger.i(
            "Chat",
            "选中本地模型 ${modelSettings.active.value} → 当前档案切到本地推理"
        )
    }

    // —— L8 运行日志 / L9 记忆库 —— 3.1 第二批拆出（实现见 LogsFacade / MemoryFacade）——

    /** 日志卡片域：零依赖，只读写 AgentLogger 的内存缓冲。 */
    private val logsFacade = LogsFacade()

    /** L8 最近日志（格式化后的文本，最新的在前），供自动化页「运行日志」卡片展示。 */
    override val logs: StateFlow<List<String>> get() = logsFacade.logs

    /**
     * 记忆卡片域（3.1 第二批拆出）：store 本体仍由本类持有——四个 Memory*Tool、
     * 会话恢复导入、prompt 注入共用同一实例，facade 接收引用。
     */
    private val memoryFacade = MemoryFacade(memoryStore)

    /** L9 记忆列表快照，随写入/检索/遗忘/清空刷新。 */
    override val memories: StateFlow<List<MemoryItem>> get() = memoryFacade.memories

    /**
     * 配置持久化（SharedPreferences 包装）：模型配置、开关、审批档位、SSH 档案都在这里，
     * 进程重启能还原，避免「明明填过却退回默认值」的不一致。
     *
     * 位置有讲究：**必须早于 [terminalBackendFactory]**。W-RT5 之后后端工厂的 SSH 探测
     * 要读「档案填了没有」（`sshSavedProfile()`），而能力链在任何一次 `refresh()` 里都会
     * 触发探测——包括构造期就可能被回调触发的那些。声明晚了，那次探测会读到未初始化的
     * `configStore` 并抛 NPE，而现场只是一次能力刷新，看起来与 SSH 毫无关系。
     */
    private val configStore = ConfigStore(app)

    /**
     * 终端后端工厂（T07）：proot 优先、不可用回落本机 user。
     * 单独持有引用，供能力链（DoD⑤）复用其带缓存的可用性判断，避免重复实现降级顺序与探测。
     */
    private val terminalBackendFactory: TerminalBackendFactory =
        createTerminalBackendFactory(
            context = app,
            distroProvider = { RootfsManager.listAvailable(app).firstOrNull() },
            // W-53/W-56/W-RT5：会话链 proot → shizuku → adb → user；SSH 不进降级链，只供 obtainByKey(KEY_SSH) 显式路由。
            // ssh 命令的定位：Android 不预装，实际来源是容器 rootfs 的 /usr/bin（装了 openssh）。
            extraProviders = listOf(
                ShizukuBackendProvider(),
                AdbBackendProvider(),
                SshBackendProvider(
                    sshPathProvider = {
                        val rootfsBin = RootfsManager.listAvailable(app).firstOrNull()
                            ?.let { File(RootfsManager.rootfsDir(app, it.id), "usr/bin").absolutePath }
                        SshBinaryLocator.locate(SshBinaryLocator.defaultCandidates(rootfsBin))
                    },
                    profileProvider = { sshSavedProfile() }
                )
            )
        )

    /**
     * 终端会话池（T08）：shell 工具的运行时底座。后端工厂 proot 优先、不可用回落本机 user；
     * 上层（shell 工具）只认 4-hex 会话句柄，不存在「是容器还是本机」的分支。
     */
    private val terminalPool = TerminalSessionPool(terminalBackendFactory)

    /**
     * R3：终端/容器租约（按后端分池）。
     *
     * 租约的作用是防止**空闲回收关掉正在用的会话**：命令执行期间借出，
     * 执行完归还；之后若长时间没人用，回收器才会关掉该后端上的会话。
     */
    private val terminalLeases = TerminalLeases(terminalPool)

    /**
     * 能力就绪度快照（DoD⑤）：逐条能力给出「选中的执行路径 + 降级轨迹 + 最终引导」。
     * 3.1 第四批拆出，裁决逻辑见 [CapabilityReadiness]；两份 Android 侧快照由这里注入，
     * 因为「proot/rootfs 在不在、Shizuku 通不通」属于各自的域，不归裁决器管。
     *
     * 类型显式标注：lambda 反向引用 [permissionFacade]，交给推断会撞上 K1 的递归问题。
     */
    private val capabilityReadiness: CapabilityReadiness = CapabilityReadiness(
        snapshotFor = { capability: Capability ->
            when (capability) {
                Capability.RUN_SHELL -> terminalBackendFactory.shellCapabilitySnapshot(
                    shizukuAvailable = permissionFacade.shizukuReady
                )
                Capability.CONTROL_SCREEN -> screenCapabilitySnapshot()
            }
        }
    )
    override val capabilityPlans: StateFlow<List<CapabilityResolution>> get() = capabilityReadiness.plans

    /** 重算全部能力的就绪度（进入权限页 / 权限或自动化状态变化时调用）。 */
    fun refreshCapabilityPlans() = capabilityReadiness.refresh()

    /** MCP 服务器清单（W-14）：对话启动后按 enabled 列表批量连接并注册工具。 */
    private val mcpServerStore = McpServerStore(app)

    /** 任务清单存储（W-14）：按会话隔离。 */
    private val todoStore = TodoStore(File(app.filesDir, "todos.json"))

    /** 定时任务存储（W-17）。store 本体仍由本类持有：四个 Workflow*Tool 注册共用。 */
    private val workflowStore = WorkflowStore(File(app.filesDir, "workflow"))

    /**
     * 会话存储（W-18：会话检索工具要用）。
     *
     * 声明顺序必须早于 [registry]：Kotlin 属性按声明顺序初始化，
     * 若工具在 registry 里构造时 store 还没赋值，会拿到 null 并 NPE。
     */
    private val conversationStore = ConversationStore(File(app.filesDir, "conversations.json"))

    /**
     * W-30：消息收藏。独立文件（删会话不丢收藏），列表在内存缓存，
     * 由 [_bookmarks] 驱动收藏页与菜单勾选态。
     */
    private val bookmarkStore = BookmarkStore(File(app.filesDir, "bookmarks.json"))

    /**
     * W-33：后台命令。独立进程 + 日志落盘 + 完成通知，
     * 与会话池完全隔离（不抢 PTY、不排队）。
     */
    private val jobStore = JobStore(File(app.filesDir, "jobs"))
    private val jobRunner = JobRunner(jobStore) { job ->
        runCatching { JobNotifier.notify(app, job) }
    }
    private val _bookmarks = MutableStateFlow(bookmarkStore.list())
    override val bookmarks: StateFlow<List<Bookmark>> = _bookmarks.asStateFlow()

    /** W-30：翻译结果缓存（按消息下标），会话切换时清空。 */
    private val _translations = MutableStateFlow<Map<Int, TranslationUi>>(emptyMap())
    override val translations: StateFlow<Map<Int, TranslationUi>> = _translations.asStateFlow()

    /** W-30：正在翻译的消息下标（null = 空闲）。同一时刻只翻一条，避免并发打满 Key。 */
    private val _translatingIndex = MutableStateFlow<Int?>(null)
    override val translatingIndex: StateFlow<Int?> = _translatingIndex.asStateFlow()

    /**
     * 工具表。**装配清单不在这里**——52 个工具与它们的依赖面全在 [ToolAssembler]，
     * 这里只提供依赖并持有结果（3.1 第六批，v4 §3.3）。
     *
     * 为什么依赖要一个个具名传：这张表的每一项都指向宿主**已有的那个对象**
     * （记忆库、会话库、终端池、审批回调）。装配器要是自己 new 一份，主界面与桌宠
     * 就会各有一份记忆库，两边写入互相看不见——没有报错，只有「它怎么忘了我刚说的」。
     *
     * 函数型的几项（`activeConversationId` / `onWorkflowsChanged` / `planModeEnabled` /
     * `llmProvider` / `approval`）必须是 lambda：它们在运行期会变，快照下来就是错的。
     */
    private val registry = ToolAssembler.assemble(
        ToolDeps(
            app = app,
            startup = startup,
            workspace = workspace,
            fileBackupStore = fileBackupStore,
            memoryStore = memoryStore,
            voiceArbiter = voiceArbiter,
            conversationStore = conversationStore,
            workflowStore = workflowStore,
            onWorkflowsChanged = { refreshWorkflows() },
            terminalPool = terminalPool,
            terminalLeases = terminalLeases,
            onPrivilegedChannelLost = { permissionFacade.reprobeShizukuStatus() },
            planModeEnabled = { settingsFacade.planMode.value },
            todoStore = todoStore,
            activeConversationId = { _activeConversationId.value },
            llmProvider = { buildMainClient() },
            approval = { approvalHandler },
            jobStore = jobStore,
            jobRunner = jobRunner,
            onWriteBackup = chatUndo::record,
        )
    )

    /**
     * R-07：MCP 工具同步与「首条消息等待」闸门。必须声明在 [registry] 之后：
     * 属性按声明序初始化。同步语义、异步时机、超时放行都在 [McpToolsController] 里。
     */
    private val mcpTools = McpToolsController(
        scope = viewModelScope,
        registry = registry,
        loadServers = { mcpServerStore.load() },
        log = { AgentLogger.i("MCP", it) }
    )

    /** JS 执行引擎（Rhino，纯 Java 无需 NDK）；初始化失败则降级为仅 prompt 形态。 */
    private val jsEngine: JsEngine? = runCatching { RhinoJsEngine() }.getOrNull()

    /** Skill 执行器：把工具注册表、工作目录、脚本引擎、资源读取接到一起。 */
    private val skillExecutor = SkillExecutor(
        registry = registry,
        workspace = workspace,
        jsEngine = jsEngine,
        readBody = { sk -> if (sk.id in skillsCtl.importedIds()) SkillLoader.readImportedBody(app, sk) else SkillLoader.readSkillBody(app, sk) },
        readEntry = { sk -> if (sk.id in skillsCtl.importedIds()) SkillLoader.readImportedEntry(app, sk) else SkillLoader.readEntry(app, sk) }
    )

    init {
        // L8：日志目录就绪后才能记录后续任何一行；R3 起已挪到 Application.onCreate，此处幂等兜底。
        runCatching { AgentLogger.init(logDir) }
        // 【1.595】启动对账下沉到 IO：三件事都是磁盘扫描，结果只用于一条中断提示；同步跑会让冷启动首帧等 JSON。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { jobStore.reconcile(System.currentTimeMillis()) }
            // 两份证据（运行态 + 回合日志）在 recoveryFor 里串行取，全部到手才 complete。
            val state = runCatching { agentRunStateStore.reconcile() }.getOrNull()
            // 扫描 + 合成在 core（输出可被纯 JVM 断言）。异常也不能跳过 complete——跳过等于 await 永久挂起、自动续跑静默失效。
            val recovery = runCatching { turnJournal.recoveryFor() }
                .getOrDefault(StartupRecovery.EMPTY)
            pendingRecoveryNote = recovery.note
            // 提示优先级：写操作结局未知时以日志那句为准（带工具名与「不会自动重做」）；否则用运行态那句（「中断在第 N 步」）。
            _interruptedNotice.value = when {
                recovery.resumeBlocked -> recovery.note
                !state?.note.isNullOrBlank() -> state?.note
                else -> recovery.note
            }
            runStateReady.complete(StartupSnapshot(state, recovery))
        }
        // 技能工具是第二阶段装配：SkillExecutor 构造时要一张**已建好**的工具表
        // （技能脚本通过它调工具），所以不可能和 52 个内建工具一起注册。
        ToolAssembler.attachSkillTools(
            registry,
            skills = { skillsCtl.snapshot() },
            executor = skillExecutor,
            download = { url -> downloadSkillZip(url) },
            install = { bytes -> skillsCtl.install(bytes) },
            uninstall = { id -> skillsCtl.removeInstalled(id) },
            importedIds = { skillsCtl.importedIds() },
            onChanged = { skillsCtl.reload() },
        )
        // 同步总开关到桥；并把服务连接变化回写到 UI 状态流
        AutomationBridge.enabled = automationPrefs.enabled
        AutomationBridge.onConnectionChanged = { connected ->
            _serviceConnected.value = connected
            refreshCapabilityPlans() // 无障碍连接变化 → 能力就绪度随之刷新
        }
        // W-17：注册周期巡检（读磁盘，跟着对账一起下沉）。
        // 列表载入**不能**放这里：本 init 块在类体前部，早于 workflowFacade 的声明，
        // 慢设备上 IO 协程先于属性初始化抢到 CPU 就会读到未初始化的 facade（2026-11-09 模拟器复现 NPE）。
        // 它挪到类体末尾的 init 块里，那里所有字段已就绪。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { WorkflowScheduler.ensureScheduled(app) }
        }
        // P3-1：能力清单自检（只在有偏差时 warn）。必须排在 MCP 注册之前——MCP 工具名是运行时来的，参与审计只会制造噪声。
        CapabilityAuditReporter.report(registry.list())
        // W-14/R-07：异步同步 MCP 工具（失败只记日志，不影响启动；停用的会在这里被撤销）
        refreshMcpTools()
        refreshGrants() // 已异步（内部 launch(IO)）
        // L8/L9：首屏即有内容可看。200 条日志的 format() 实测占 600ms+（SimpleDateFormat 加锁），挪到 IO
        viewModelScope.launch(Dispatchers.IO) { refreshLogs(); refreshMemories() }
        startup.finish("refresh", "ViewModel 初始化分段")
    }

    /**
     * 资源生命周期收口（QA 定级的 Major：资源泄漏修复）。
     *
     * [TerminalSessionPool] 持有一条条**真实子进程**（本机 `/system/bin/sh`、proot 会话），
     * 子进程**不随 GC 回收**，只有显式关闭才释放；Activity `finish()` 时若不收口，
     * 反复进出会累积泄漏 shell/proot 进程。
     *
     * 用非挂起的 [TerminalSessionPool.releaseAllAsync] 而非 `closeAll()`：[onCleared] 是**同步**
     * 钩子（主线程），`runBlocking` 会把主线程卡住。它**同步**清空会话表（旧句柄立即失效）+
     * **异步**关闭后端进程，既非阻塞又达成防泄漏。内部已对空池 / close 抛错做 `runCatching`，
     * 此处再包一层，保证生命周期回调绝不抛异常（回调抛错会拖垮进程收尾）。
     */
    override fun onCleared() {
        runCatching { terminalPool.releaseAllAsync() }
        // 音频层**不在这里释放**：它是进程级的（[AudioGraph]），要留给后台回合与桌宠；这一页只交还麦克风租约与播报。
        runCatching { voiceArbiter.stopSpeech() }
        // W-25：唤醒挂起中的提问/计划，避免 deferred 悬着（协程随 ViewModel 取消）
        runCatching { AskUserBroker.cancel() }
        runCatching { PlanBroker.cancel(); RelayBroker.cancel() } // §11.19.2 ②：接力卡一并唤醒
        // 审批浮层是进程级的，比本 ViewModel 活得久：不解绑的话，浮层点下去会调到一个
        // 已销毁的 ViewModel；同时它也把整个 ViewModel 钉在内存里。
        runCatching { ApprovalBridge.bind(null) }
        super.onCleared()
    }

    /** 设置页：切换自动化总开关（同时持久化并同步到桥）。 */
    override fun setAutomationEnabled(v: Boolean) = settingsFacade.setAutomationEnabled(v)

    /** 设置页：跳转系统无障碍设置页，引导用户开启本应用的服务。 */
    override fun openAccessibilitySettings(ctx: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    /**
     * 权限引导页：申请电池优化白名单（P0，2026-10-21）。实现见 [PermissionFacade]。
     */
    override fun openBatteryOptimizationSettings(ctx: Context) =
        permissionFacade.openBatteryOptimizationSettings(ctx)

    /** 刷新权限授予状态。**异步**：[PermissionFacade.refreshGrants] 在 IO 上探测 5 处状态。 */
    override fun refreshGrants(): Job = permissionFacade.refreshGrants {
        // DoD⑤：权限/环境变化后重算能力就绪度（能力链一次走完），逐级落降级轨迹日志由裁决器做
        capabilityReadiness.refresh()
    }

    // —— 功能三：聊天记录（用户真机录屏反馈：「人家都有聊天记录对话记录，你这都没有」）——
    // 会话持久化：conversations.json 放 filesDir，原子写 + .bak（形态学 MemoryStore）

    // —— 功能五（P1-8）：每会话独立草稿（drafts.json；切会话存旧取新，发送即清）——
    private val draftStore = DraftStore(File(app.filesDir, "drafts.json"))

    /** 当前会话 id；_messages 的语义即「当前会话的消息」。 */
    private val _activeConversationId = MutableStateFlow(conversationStore.ensureNotEmpty())
    override val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    /** 会话摘要列表（updatedAt 倒序；抽屉「最近对话」与对话页顶栏标题消费）。 */
    private val _conversations = MutableStateFlow(conversationStore.list())
    override val conversations: StateFlow<List<ConversationSummary>> = _conversations.asStateFlow()

    /** Hotfix2：过程事件回调来自工具并行执行线程，与主线程的 send() 竞争同一列表——加锁防丢更新。 */
    private val msgLock = Any()

    /** 一轮生成的运行态都在 [GenerationRunController]；这里只暴露流 + 收尾钩子（清横幅→落盘→重建→刷日志）。
     *  必须排在 [projection] 之前：它的 init 会读 `ownerId()`，本属性晚于它构造就只能读到 null，启动即崩「Cannot create an instance of ChatViewModel」。
     *  lambda 延迟求值、by lazy 同样按声明序赋值，救不了；类型显式标注是因为三个 lambda 反向引用本类成员，交给推断会撞上 K1 的 recursive problem。 */
    private val runtime = AgentRuntime.shared()  // 与 loop 同一实例；取消时靠它作废旧代次

    private val generation: GenerationRunController = GenerationRunController(
        scope = viewModelScope,
        onCancelGeneration = { runtime.cancel(RuntimeSessions.UI_MAIN) },
        activeId = { _activeConversationId.value }, onDelta = { com.beichen.polaris.core.agent.IdleWatch.touch() },
        onStarted = {
            _truncationNotice.value = null
            receipt.begin().also { chatUndo.beginTurn() }.also { turnGauge.reset() }
        },
        onSettling = { owner -> projection.settleInterrupted(owner) },
        onFinished = { rebuildMessages ->
            // Phase 2 DoD③：兜底清「正在恢复」——重试收尾事件之外的最后一道保险
            _retryState.value = null
            // W-102：粘性激活的落盘点。send 的成功/失败/取消与 regenerate 全都汇聚到这里，漏一处就是「这次开的组没记住」。
            toolGroupFacade.persist()
            if (rebuildMessages) reloadActiveMessages()
            refreshLogs()
        },
    )

    /**
     * 当前会话的消息；启动时从会话存储载入（功能三：重启 App 后对话还在）。
     * Phase 2 DoD②：由 [ConversationRecord.toUiItems] 逐轮渲染（带变体游标元数据），
     * 使变体切换后助手气泡能正确反映当前选中变体。
     * 显示态与落库合在 [ConversationProjection] 一处，本类只持流引用。
     * 声明序保证 [conversationStore] / [_activeConversationId] / [msgLock] 已就绪。
     */
    private val projection = ConversationProjection(
        store = conversationStore,
        activeId = { _activeConversationId.value },
        ownerId = { generation.owner },
        ownerActive = { isOwnerActive() },
        onStoreChanged = { refreshConversations() },
        lock = msgLock,
        onHistoryTruncated = { dropped -> noticeHistoryTruncated(dropped) },
        // W-RT7：延迟求值——投影是长生命周期单例，模型却可能在会话中途切换。
        currentModelId = { modelCtl.currentModel() },
    )
    override val messages: StateFlow<List<UiItem>> = projection.items

    /** W-RT7：当前会话的费用下钻，逻辑见 [ReceiptFacade.costDrillDown]。 */
    override fun costDrillDown(): List<ModelPricing.ModelCost> = receipt.costDrillDown(messages.value)

    // —— 3.1 第三批：设置开关 / 聊天外观 —— 实现见 SettingsFacade / AppearanceFacade ——
    // configStore 已上移到字段区前部（W-RT5：后端工厂的 SSH 探测依赖它，声明顺序有约束）。

    // 四个设置开关 + 外观四项：必须晚于 configStore/automationPrefs（facade 构造时读）。
    /** 聊天背景图（SAF URI + 浓度）。背景撤销要验「那张图还读得到吗」，探测只能在这里做。 */
    private val appearanceFacade = AppearanceFacade(configStore) { u -> runCatching { app.contentResolver.openInputStream(Uri.parse(u))?.use { it.read() } != null }.getOrDefault(false) }
    private val settingsFacade = SettingsFacade(configStore, automationPrefs, appearanceLookPort(app), appearanceFacade, { refreshCapabilityPlans() }, { isRunning.value })

    /** 回答完成提醒开关（用户显式 opt-in，跨启动保持）。 */
    override val completionNotifyEnabled: StateFlow<Boolean> get() = settingsFacade.completionNotifyEnabled

    /** 设置页开关：写回 ConfigStore（即时生效 + 跨启动保持）。 */
    override fun setCompletionNotifyEnabled(enabled: Boolean) = settingsFacade.setCompletionNotifyEnabled(enabled)

    /** 自动续跑开关（进程被杀后冷启动替用户接着做）。 */
    override val autoResume: StateFlow<Boolean> get() = settingsFacade.autoResume

    /** 设置页开关：自动续跑。 */
    override fun setAutoResume(enabled: Boolean) = settingsFacade.setAutoResume(enabled)

    /** 对话页背景图（SAF content:// 字符串；null = 无背景）。 */
    override val chatBackgroundUri: StateFlow<String?> get() = appearanceFacade.chatBackgroundUri

    override val chatBackgroundAlpha: StateFlow<Float> get() = appearanceFacade.chatBackgroundAlpha

    /** 设置/清除背景图（uri = SAF content:// 字符串；null = 清除）。走设置撤销的唯一写通道。 */
    override fun setChatBackground(uri: String?) = settingsFacade.setChatBackground(uri)

    /** 调背景图浓度（clamp 在 ConfigStore 内，这里只透传）。 */
    override fun setChatBackgroundAlpha(alpha: Float) = appearanceFacade.setChatBackgroundAlpha(alpha)

    // 外观三项（§11.21.3 ⑥）：写入口收敛到这里，撤销才记得到（直接调单例=气泡永远不出现）。
    override fun setThemeMode(mode: ThemeMode) = settingsFacade.setThemeMode(mode)
    override fun setAccent(hex: String?) = settingsFacade.setAccent(hex)
    override fun setDynamicColor(on: Boolean) = settingsFacade.setDynamicColor(on)

    // —— 功能二：多模型配置（真机反馈「别人能搞好几个，你就只能搞一个」）；档案表/造客户端在
    // ModelConfigController，这里只转发。依赖走 lambda：providerManager 与 keyPool 声明在本段之后。
    private val modelCtl = ModelConfigController(
        loadProfiles = { configStore.loadProfiles() },
        loadActiveId = { configStore.loadActiveId() },
        saveProfiles = { list: List<ModelProfile>, id: String -> configStore.saveProfiles(list, id) },
        provider = { id, cfg -> providerManager.create(id, cfg) },
        beforeBuild = { refreshKeyPool() },
        taskProfileId = { settingsFacade.taskProfileId.value },
        log = { AgentLogger.i("Chat", it) }
    )
    override val config: StateFlow<ModelConfig> get() = modelCtl.config

    /**
     * 「当前配置足以开始对话」——**唯一真源**。
     *
     * W-70：原先三处各写一遍 `baseUrl && apiKey && model` 都非空（对话页指示条、
     * 首启权限引导、聚焦提示），而本地模式这三项本来就该是空的：用户切到本地后
     * 顶栏立刻显示「模型未配置」，点一下还把人送回配置页——这就是「切了像没用」。
     *
     * 云端看三要素，本地看有没有选模型文件。以后再加判断点请复用这里，不要再内联。
     * 初值同步算一次（不走默认 false），否则首帧会闪一下「模型未配置」。
     */
    override val modelReady: StateFlow<Boolean> =
        combine(modelCtl.config, localActive) { cfg, local -> readyOf(cfg, local) }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                readyOf(modelCtl.config.value, localActive.value)
            )

    private fun readyOf(cfg: ModelConfig, localModel: String): Boolean =
        if (cfg.providerId == ProviderCatalog.STYLE_LOCAL_LLAMA) {
            localModel.isNotBlank()
        } else {
            cfg.baseUrl.isNotBlank() && cfg.apiKey.isNotBlank() && cfg.model.isNotBlank()
        }

    /** 全部模型配置档案（配置页切换条消费）。 */
    override val profiles: StateFlow<List<ModelProfile>> get() = modelCtl.profiles

    /** 当前生效档案 id（配置页高亮 + 编辑器语义锚点）。 */
    override val activeProfileId: StateFlow<String> get() = modelCtl.activeProfileId

    /** 「测试连接」结果流（3.1 第五批拆出，状态在 [ConnectionProbe]）。 */
    override val testResult: StateFlow<TestResult?> get() = connectionProbe.result

    /**
     * A 批：输入变化时清空上一次测试结果。
     * 否则「测通旧配置 → 改 Base URL → 卡片仍绿色 → 保存并回对话」会把没测过的配置落盘。
     */
    override fun clearTestResult() = connectionProbe.clear()

    /** 是否正在测试连接：UI 用它给按钮显示加载态，避免重复点击。状态在 [ConnectionProbe]。 */
    override val testing: StateFlow<Boolean> get() = connectionProbe.testing

    /** 输入区（文本 / 待发图片 / 待发文件）的唯一 owner；为什么这样收，见 [ComposerState]。 */
    private val composer = ComposerState()

    /**
     * 待发附件的按会话暂存（内存，进程结束即失——附件本来就没落盘）。
     *
     * 必须声明在 [composer] 旁边、[editor] 之前：editor 的构造会捕获交接回调，
     * Kotlin 按声明顺序初始化，字段排到 editor 后面就在构造期拿到未初始化对象
     * （与架构守卫 G4 守的「editor 晚于它捕获的字段」同一条规则）。
     *
     * 上限 3 条会话 / 16 张图：8 张 base64 就可能十几 MB，叠几个会话会把后台的 App 顶掉，
     * 而用户完全不知道是「几张没发的图」干的。淘汰规则与理由见 [ComposerAttachmentParking]。
     */
    private val attachmentParking = ComposerAttachmentParking()

    override val input: StateFlow<String> = composer.input
    override fun setInput(text: String) = composer.set(text)
    override fun editInput(transform: (String) -> String) = composer.edit(transform)

    override val isRunning: StateFlow<Boolean> = generation.running
    override val isTaskRunning: StateFlow<Boolean> get() = isRunning
    override val generatingConvId: StateFlow<String?> = generation.generating
    override val streamDraft: StateFlow<String?> = generation.draft
    override val reasoningDraft: StateFlow<String?> = generation.reasoning

    /** owner 是否就是当前显示会话——在途 UI 更新（草稿/工具卡/气泡）的投影开关。 */
    private fun isOwnerActive(): Boolean = generation.isOwnerActive()

    /** 切会话/收尾后把草稿缓冲投影到显示态：active==owner 恢复，否则清（缓冲不丢）。 */
    private fun syncDraftDisplay() = generation.syncDisplay()

    /* ------------------------------ W-17 定时任务 ------------------------------ */

    /** 定时任务域（3.1 第二批拆出，实现见 [WorkflowFacade]）；字段晚于 [input]/[isRunning]。 */
    private val workflowFacade = WorkflowFacade(
        workflowStore,
        isRunning = { isRunning.value },
        runPrompt = { prompt -> composer.set(prompt); send() },
        onScheduleChanged = { WorkflowScheduler.rescheduleOnce(app) },
    )

    override val workflows: StateFlow<List<Workflow>> get() = workflowFacade.workflows

    override fun refreshWorkflows() = workflowFacade.refreshWorkflows()

    override fun setWorkflowEnabled(id: String, enabled: Boolean) = workflowFacade.setWorkflowEnabled(id, enabled)

    override fun deleteWorkflow(id: String) = workflowFacade.deleteWorkflow(id)

    /** 立即运行定时任务：走前台对话（理由见 facade）。 */
    override fun runWorkflowNow(id: String) = workflowFacade.runWorkflowNow(id)

    /** 处理「点通知进入 App」携带的任务 id（MainActivity 调用）。 */
    fun consumeWorkflowIntent(id: String?) = workflowFacade.consumeWorkflowIntent(id)

    /** 待回答的用户提问（W-14）：非空时聊天页显示选择卡片。 */
    override val askUserPending: StateFlow<AskUserBroker.Question?> = AskUserBroker.pending

    // —— W-25：任务模式（PLAN / AUTO）与待批计划（开关状态见 [SettingsFacade]，计划在 PlanBroker）——
    override val planMode: StateFlow<Boolean> get() = settingsFacade.planMode

    /** UI 观察：有可批准的计划时显示计划卡片。 */
    override val planPending: StateFlow<PlanBroker.Plan?> = PlanBroker.pending

    override val relayPending: StateFlow<RelayBroker.Card?> = RelayBroker.pending

    override fun setPlanMode(enabled: Boolean) = settingsFacade.setPlanMode(enabled)

    override val approvalTier: StateFlow<String> get() = settingsFacade.approvalTier

    override fun setApprovalTier(mode: String) = settingsFacade.setApprovalTier(mode)

    override val permission: StateFlow<PermissionConfig> get() = settingsFacade.permission
    override fun setPermissionRole(role: String) = settingsFacade.setPermissionRole(role)
    override fun setRunnerNoPay(on: Boolean) = settingsFacade.setRunnerNoPay(on)

    /* ------------------- W-RT5：SSH 连接档案（v1 单档案，仅密钥登录） ------------------- */

    /**
     * UI 回调：保存 SSH 连接档案。
     *
     * @return 校验不通过时返回给用户看的理由（UI 直接展示，**不落盘**）；成功返回 null。
     *
     * 两件事不能省：
     *  ① 校验交给 core 的纯函数（`normalizeSshProfile`）——它是唯一判据，UI 与后端装配共用；
     *  ② 保存后必须 [TerminalBackendFactory.clearCache]：探测结果依赖「有没有档案」，
     *     不清缓存的话，刚填好的配置要等下次进程启动才生效，用户会以为保存失败了。
     */
    override fun saveSshProfile(host: String, port: String, user: String, keyPath: String): String? {
        val profile = when (val r = normalizeSshProfile(host, port, user, keyPath)) {
            is SshProfileResult.Invalid -> return r.reason
            is SshProfileResult.Ok -> r.profile
        }
        configStore.setSshProfile(profile.host, profile.port.toString(), profile.user, profile.keyPath)
        terminalBackendFactory.clearCache()
        AgentLogger.i("Chat", "SSH 连接档案已保存：${profile.user}@${profile.host}:${profile.port}")
        return null
    }

    /** 当前 SSH 档案（设置页回显用；未配置或校验不过返回 null）。 */
    override fun sshSavedProfile(): SshProfile? =
        (normalizeSshProfile(
            configStore.sshHost(), configStore.sshPort(), configStore.sshUser(), configStore.sshKeyPath()
        ) as? SshProfileResult.Ok)?.profile

    /** UI 回调：批准计划。 */
    override fun approvePlan(planId: String) {
        PlanBroker.approve(planId)
        AgentLogger.i("Chat", "用户批准了计划 $planId")
    }

    /** UI 回调：拒绝/要求修改计划。 */
    override fun rejectPlan(planId: String, reason: String) {
        PlanBroker.reject(planId, reason)
        // 审计 F12：理由与回答都是用户手打的，可能含账号、地址；只记长度。
        AgentLogger.i("Chat", "用户拒绝了计划 $planId（理由 ${reason.length} 字）")
    }

    override fun handBackRelay(cardId: String) { RelayBroker.handBack(cardId) }

    // —— W-26：任务模型（标题生成等轻量任务用便宜模型，省钱降延迟）——
    // §11.21.3 ②：设置改动的撤销窗口（页面读 offer / notice 两个流）
    override val settingUndo get() = settingsFacade.settingUndo

    override val taskProfileId: StateFlow<String> get() = settingsFacade.taskProfileId

    /** 设置任务模型档案；传空串 = 跟随主配置。 */
    override fun setTaskProfile(id: String) = settingsFacade.setTaskProfile(id)

    /** UI 回调：用户点了某个选项 / 提交了自由输入。 */
    override fun answerAskUser(questionId: String, choice: String) {
        AskUserBroker.answer(questionId, choice)
        AgentLogger.i("Chat", "用户回答了提问（${choice.length} 字）")
    }

    /**
     * 自动记忆抽取（W-16）：只在用户消息命中显式信号时写入，宁漏不滥。
     *
     * 为什么不在模型回复里抽：模型输出可能包含幻觉或推测，写进长期记忆会自我强化；
     * 用户亲口说的（「记住…」「我习惯…」）才是可信事实。
     */
    private fun autoCaptureMemory(userText: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val candidates = MemoryAutoCapture.extract(userText)
            if (candidates.isEmpty()) return@launch
            val existing = memoryStore.activeContents()
            var added = 0
            candidates.forEach { c ->
                if (MemoryAutoCapture.isDuplicate(c.content, existing)) return@forEach
                runCatching {
                    memoryStore.add(content = c.content, kind = c.kind, tags = emptyList(), salience = c.salience)
                    added++
                    // 记忆内容是从用户话里提炼的个人信息，最不该落盘。
                    AgentLogger.i("Memory", "自动记住（${c.kind}，重要度 ${c.salience}，${c.content.length} 字）")
                }
            }
            if (added > 0) refreshMemories()
        }
    }

    /**
     * R-07：把 MCP 配置的现状同步进工具表。调用时机：启动一次 + MCP 页增删改后回调一次。
     * 异步、失败不抛、重复调用幂等——细节见 [McpToolsController.refresh]。
     */
    fun refreshMcpTools() {
        mcpTools.refresh()
    }

    /**
     * T05：停止当前运行（流式中点「停止」）。
     * 取消运行句柄 → AgentLoop 每轮边界 ensureActive 退出 + 树尾闭合补结果。
     * 未在运行时调用为 no-op。
     */
    override fun stop() {
        if (!generation.cancel()) return
        AgentLogger.i("Chat", "用户请求停止运行")
        // W-14：挂起中的 ask_user 一并唤醒（否则协程被取消后 deferred 悬着，卡片不消失）
        AskUserBroker.cancel()
        // W-25：待批计划同样唤醒（视为拒绝），否则计划卡片会一直挂在输入栏上方
        PlanBroker.cancel(); RelayBroker.cancel() // §11.19.2 ②：接力卡同理
        // Phase 2 DoD③/T05：取消立即清「正在恢复」——不等协程收到取消再清，UI 即刻复原
        _retryState.value = null
        // 停止回合时把播报一起停掉（回答都取消了，朗读没有归属；不停就是「点停止还在念」）。
        voiceArbiter.stopSpeech()
    }

    // —— 语音仲裁（MicClaim）——

    // 2026-11-16：beginVoiceCapture / endVoiceCapture 随系统识别删除；录音改由 LocalSpeechInput 向仲裁申请与释放租约。

    // —— Phase 2 DoD②：消息分支（重新生成 / 左右切换 / 从中间轮重新发问）——

    /**
     * 重新生成**最后一轮**的助手回答：走 T01 流式路径（[com.beichen.polaris.core.LLMClient.streamChat]，
     * 经 [AgentLoop] 的 onTextDelta 打字机上屏到 [streamDraft]），完成后**追加**一个新变体并选中
     * （旧变体保留、可左右切回）——覆盖 DoD②「重新生成 3 次可左右切换」。
     *
     * 运行中忽略（UI 禁用只是双保险）。持久化经 [ConversationStore.appendVariant]，杀进程后仍在。
     */
    override fun regenerate() {
        if (isRunning.value) return
        val rec = conversationStore.load(_activeConversationId.value) ?: return
        val turns = rec.turns
        val turnIndex = turns.lastIndex
        if (turnIndex < 0) return
        val userText = turns[turnIndex].user.content
        if (userText.isBlank()) return
        com.beichen.polaris.core.agent.SkillDraftCollector.noteGoal(userText, PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName)) // §11.17.5：重来也算一次目标

        // hotfix30：同 send——捕获在途归属会话，切走再切回不写串（appendVariant 按 owner）
        val owner = _activeConversationId.value
        AgentLogger.i("Chat", "重新生成：第 ${turnIndex + 1} 轮")
        // placeholderDraft=true 是因为这里没有新的用户气泡，需要一个空草稿行告诉用户
        // 「正在重做」；rebuildMessages=false——成功/失败分支各自 reload 过，
        // 取消分支草稿已清、列表未变，不必再重建一遍
        generation.start(owner, placeholderDraft = true, rebuildMessages = false) {
            // W-46：重新生成也要带历史，但要**排除最后一轮**——那正是要重做的一轮，
            // 把它自己的旧答案当历史会诱导模型复读原答案
            val outcome = runCatching {
                loop.send(userText, emptyList(), buildPriorMessages(owner, excludeLastTurn = true))
            }
            // 流式草稿使命结束：最终回答以整条变体落库，先清草稿避免与整条同时显示
            generation.clearDrafts()
            outcome.onSuccess { history ->
                // 过程事件已实时渲染；用户中途切走时期间的 Tool 事件只落盘不上屏（isOwnerActive() 为 false），这里按 id 补投影
                history.forEach { msg ->
                    if (msg is ToolMessage) {
                        val shown = messages.value.any { it is UiItem.Tool && it.call.id == msg.id }
                        if (!shown) append(msg)
                    }
                }
                // §11.21.5：重来同样花钱——小票不能只在 send 出（tail 里上一版的卡由 facade 按 id 滤掉）
                receipt.finish(history, messages.value.takeLastWhile { it !is UiItem.User }, modelCtl.currentModel())
                val final = history.filterIsInstance<AssistantMessage>().lastOrNull()?.content.orEmpty()
                // 功能五（P1-5）：新变体带本回合全部 LLM 往返的合计用量
                val variant = UiItem.Assistant(
                    text = if (final.isBlank()) "（模型未返回内容）" else final,
                    usage = TokenUsage.sum(
                        history.filterIsInstance<AssistantMessage>().map { it.usage }
                    ),
                    // W-RT7：重生成可能换了模型，归属按完成时的当前模型记
                    modelId = modelCtl.currentModel(), synthetic = final.isBlank()
                )
                // hotfix30：变体落盘按 owner（切走期间 regenerate 的后台结果仍写回原会话）
                conversationStore.appendVariant(
                    owner, turnIndex, variant.toMsgRecord()
                )
                reloadActiveMessages()
                refreshConversations()
            }
            outcome.onFailure {
                // §11.21.5：重来被打断也要记账（停止 / 失败各说各的前缀），读数取自 checkpoint 快照。
                receipt.interrupted(messages.value.takeLastWhile { it !is UiItem.User }, modelCtl.currentModel(), it is CancellationException)
                if (it is CancellationException) {
                    // 用户主动停止：不算失败，也不追加空变体（草稿已清）
                    AgentLogger.i("Chat", "重新生成已停止")
                } else {
                    AgentLogger.e("Chat", "重新生成失败", it)
                    val err = UiItem.Assistant(friendlyMessage(it), timeMs = System.currentTimeMillis(), synthetic = true)
                    // hotfix30：失败变体同样按 owner 落盘
                    conversationStore.appendVariant(
                        owner, turnIndex, err.toMsgRecord()
                    )
                    reloadActiveMessages()
                    refreshConversations()
                }
            }
        }
    }

    /**
     * 左右切换第 [turnIndex] 轮的选中变体（[delta] = -1 左 / +1 右）。
     * 委托 [ConversationStore.selectVariant]（边界 clamp：首个左移/末个右移原地不动）；
     * 切换后重建 [_messages]，保证 UI 与「下一次请求的历史」都用选中变体。运行中忽略。
     */
    override fun switchVariant(turnIndex: Int, delta: Int) {
        if (isRunning.value) return
        conversationStore.selectVariant(_activeConversationId.value, turnIndex, delta)
        reloadActiveMessages()
        refreshConversations()
    }

    /**
     * 从第 [turnIndex] 轮重新发问（UI：用户气泡长按 → 编辑对话框）。
     * 先截断该轮**之后**的所有轮次（[ConversationStore.truncateAfter]，保留该轮），再把新问题
     * 填入输入框走 [send]（与正常发问同一路径，新开一轮）——轮次下标天然连续。运行中忽略。
     */
    override fun reaskFromTurn(turnIndex: Int, text: String) {
        if (isRunning.value) return
        val t = text.trim()
        if (t.isBlank()) return
        conversationStore.truncateAfter(_activeConversationId.value, turnIndex)
        reloadActiveMessages()
        refreshConversations()
        composer.set(t)
        send()
    }

    /**
     * 功能五（P1-1）：从指定轮起删除（含该轮）——「清理从这里开始的内容」。
     *
     * 为什么不提供「只删这一条」：助手消息可能携带 tool_calls，删单条会让
     * 后续 tool 结果成为孤儿（协议层直接 400）。截断语义既安全，又正好命中
     * 用户真实需求（试错几轮后把尾巴一次性清掉重来）。
     *
     * [turnIndex] = 0 表示清空全部轮次（保留会话壳，标题不动）。
     */
    override fun deleteFromTurn(turnIndex: Int) {
        if (isRunning.value) return
        conversationStore.truncateAfter(_activeConversationId.value, turnIndex - 1)
        reloadActiveMessages()
        refreshConversations()
        AgentLogger.i("Chat", "已从第 ${turnIndex + 1} 轮起删除")
    }

    // —— L10 危险操作审批：Agent 想操控手机必须先过人 ——

    /** 当前待确认的危险工具调用（非 null 时弹审批 Dialog）。 */
    private val _pendingApproval = MutableStateFlow<ApprovalRequest?>(null)
    override val pendingApproval: StateFlow<ApprovalRequest?> = _pendingApproval.asStateFlow()

    /** 「本次会话始终允许」的授权键，按对话隔离（审计 F3），实现与理由见 [ApprovalWhitelistStore]。 */
    private val sessionAllowed: MutableSet<String> get() = ApprovalWhitelistStore.of(_activeConversationId.value)

    private val approvalTurn = ApprovalTurn(onAdvice = ::showInterruptNotice)

    /** 审批互斥锁：并发工具调用时串行排队，保证同一时刻只有一个审批弹窗。 */
    private val approvalMutex = Mutex()

    /** 征求一次危险操作授权（挂起直到决策）；「始终允许」过的同类操作直接放行。 */
    private suspend fun requestApproval(toolName: String, args: JsonObject): Boolean? = approvalMutex.withLock {
        // W-36/R-08：按「同类操作」放行而非工具名；shell 再看命令内容——不可逆命令永不记忆。
        var group = ApprovalGrouping.groupOf(toolName)
        // 第 1、2 档的「危险必问」：判据与文案都在 ApprovalDangerStep 里（同源）。
        // 命中即升到界面高危档——它永不可记忆，所以「不再询问界面点击」盖不住它。
        val mode = settingsFacade.approvalTier.value
        // §11.19.4 权限角色：看客只读、跑腿不碰支付——硬边界先于档位，不弹卡直接拒。
        // 跑腿开了「不碰支付」时 force 判高危词（否则 AUTO 档不判词，边界形同虚设）。
        val perm = settingsFacade.permission.value
        val noPay = perm.role == PermissionRole.RUNNER && perm.runnerNoPay
        val dangerWord = ApprovalDangerStep.detect(mode, toolName, args, force = noPay)
        if (dangerWord != null) group = ApprovalGrouping.GROUP_UI_DESTRUCTIVE
        PermissionRole.block(perm.role, group, noPay)?.let { b ->
            AgentLogger.w("Approval", "$toolName 被角色「${PermissionRole.title(perm.role)}」挡下：${b.message}")
            return@withLock false
        }
        // P1-②：本回合读过私有内容后，外发不再是「同类操作」——三档一律回到「每次问」且不可记忆，
        // 连 AUTO 的会话白名单也不放行（沿革与组集合见 ApprovalScope）。
        val egressNow = ApprovalScope.isEgressTurn(toolName, egressGuard.taintedNow)
        // 高危/egress 同源；再按当前 App 绑定界面授权——「在购物 App 点过允许」不该让银行 App 免问（§11.17.3）。
        // §11.21.4 ②：前台包名算一次，授权绑定与后果预演共用（同一时刻同一来源）。
        val fgPkg = PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName)
        val grant = ApprovalScope.effectiveGrant(toolName, args, egressGuard.taintedNow, dangerousUi = dangerWord != null)
            .let { g -> ApprovalScope.scopeToApp(g, fgPkg, DeviceContextStore.foregroundLabelFresh()) }
        // W-RT3：档位判定统一走 ApprovalTier；传归组键而非 grant.key（shell 的 key 带前缀，比永远不等）。
        // §11.21.3 ④：上次撤销没成功、且这次改的就是那个文件——哪怕本档静默放行，也退回「事前问」一次。
        val undoNote = chatUndo.askNote(toolName, args["path"]?.primOrNull()?.contentOrNull)
        if (!egressNow && undoNote == null &&
            ApprovalTier.shouldSkipDialog(mode, group, grant.memorizable, ApprovalScope.allows(grant, sessionAllowed))
        ) {
            return@withLock true
        }
        // W-8 P1-C：截图按回合缓存批准（真机日志里「看一眼点一下」被对话框反复打断）；
        // 逐步确认档下不用这个缓存：用户点名要「每次都问」，回合缓存会让第二次静默放行。
        if (!egressNow &&
            mode != ApprovalTier.STRICT &&
            grant.key == ApprovalGrouping.GROUP_UI_SCREENSHOT && approvalTurn.screenshotApproved
        ) return@withLock true
        // 高危动作连这条也不走：本轮上一次审批超时，不代表「这次转账也可以不问」。
        if (dangerWord == null && approvalTurn.shouldSkipDialog()) {
            AgentLogger.w("Approval", "$toolName 跳过：本轮已有一次超时无人回应")
            return@withLock null
        }
        val deferred = CompletableDeferred<Boolean>()
        // §11.21.4 ④：用户自己写的语义依赖规则算一次，审批卡预览用（只补充内置规则）。
        val customEffects = DependencyStore.effectsOf(app.filesDir)
        val preview = ApprovalDangerStep.preview(dangerWord, toolName, args, fgPkg, customEffects)
        // §11.21.4 ①：卸载前查系统角色（默认输入法/桌面/无障碍）——这三样卸完用户可能救不回来。
        val roles = if (toolName == "app_uninstall") {
            args["package"]?.primOrNull()?.contentOrNull?.let { SystemRoleProbe.warningFor(app, it) }.orEmpty()
        } else ""
        // §11.21.4 ⑤：撤销权限前补一句「本机还有 N 个 App 拥有同一权限」（只对界面点击查）。
        val holders = if (toolName == "ui_tap" || toolName == "ui_click" || toolName == "ui_act") PermissionHolderProbe.noteFor(app, args) else ""
        // 卡片与跨应用浮层必须同一份正文：只改一处会让用户看到两张不一样的卡（P0-2 的教训）。
        // §11.19.6 / §11.19.2 ③：同位置上次「没做」过或用户标过不该这么点——补一行；只提醒，不改判定。
        val lastTime = ApprovalHints.lineFor(app.filesDir, toolName, args, fgPkg)
        val body = listOf(roles, holders, undoNote.orEmpty(), lastTime, preview).filter { it.isNotEmpty() }.joinToString("\n")
        _pendingApproval.value = ApprovalRequest(
            toolName = toolName,
            // P0-2：预览与判定同源。take(500) 会砍掉命令尾部——用户看到「构建一下」、实际执行「构建 + rm -rf」。
            argsPreview = body,
            deferred = deferred,
            grant = grant
        )
        // 卡片已经把它摆到用户眼前：这条待办收口。不清会让「完全放权」变成每步都问。
        if (undoNote != null) chatUndo.acknowledgeFailed()
        // 跨应用浮层：无障碍在线时画在所有应用之上；只发布、不判定（判定和记忆都已在上游定完）。
        ApprovalBridge.publish(toolName, body, grant.memoLabel, grant.memorizable)
        // R-03：超时归 ViewModel（切页卸载弹窗后照样生效）；finally 保证无论怎么关，pending 都会清空。
        val outcome: Boolean? = try { awaitApprovalDecision(deferred) } finally {
            ApprovalBridge.withdraw()
            _pendingApproval.value = null
        }
        // 日志说真话：超时写「无人回应」，不写「拒绝」（真机用户原话：「我没点拒绝」）
        val note = approvalTurn.record(toolName, outcome, grant.key == ApprovalGrouping.GROUP_UI_SCREENSHOT, body, _activeConversationId.value.orEmpty())
        AgentLogger.w("Approval", "$toolName $note")
        outcome
    }

    /** 用户选择「允许一次」：仅放行当前这一次调用。 */
    override fun approveOnce() {
        _pendingApproval.value?.deferred?.complete(true)
    }

    /** 用户选择「本次会话始终允许」：记入会话白名单后放行；不可逆命令（R-08）只放行本次。 */
    override fun approveAlways() {
        val pending = _pendingApproval.value ?: return
        if (pending.grant.memorizable) sessionAllowed += pending.grant.key
        pending.deferred.complete(true)
    }

    /** 用户选择「拒绝」：AgentLoop 会把「用户拒绝了该危险操作」作为工具结果回填。 */
    override fun denyApproval() {
        _pendingApproval.value?.deferred?.complete(false)
    }

    // llmProvider 每次都按最新配置构造，支持运行时切换模型/Key/供应商
    // L10：ui_tap / ui_input / ui_swipe / ui_key / ui_click / ui_screenshot 等危险工具执行前先问用户
    private val approvalHandler: ToolApproval = { tool, args -> requestApproval(tool.name, args) }

    /**
     * 供应商工厂：openai / claude / gemini 由 ProviderManager 内置注册；
     * local-llama 在此补注册——工厂签名只有 LLMConfig，而本地客户端还需要
     * setting（模型文件/参数）与 modelStore（文件定位），这些是 ViewModel 的常驻成员，
     * 在注册处闭包捕获即可，不必改 ProviderManager 的接口。
     */
    private val providerManager = ProviderManager().apply {
        registerProvider("local-llama") { cfg ->
            // 运行层（Runtime）：包一层生命周期壳——使用心跳 + 在途计数 + 空闲自动卸载。
            // 推理本体零改动；空闲释放后下一轮 ensureModelLoaded 自动重载。
            wrapLocalLlm(LocalLlamaClient(LocalLlamaEngine, localSetting, modelStore, cfg))
        }
    }

    /**
     * 备用 Key 池（W-21）：按当前生效档案分组持久化；运行时冷却状态在内存。
     * 每次取 client 前刷新一次，用户增删备用 Key 后无需重启即生效。
     */
    private val keyPoolStore = KeyPoolStore(app)
    private val keyPoolRuntime = KeyPoolRuntime()

    /**
     * 「测试连接」域：状态与探测都在 facade，这里只转发。
     *
     * 本地模型名走 lambda 而不是构造时取值——用户切了模型再点「测试」，卡片上必须
     * 显示刚选的那个文件，而不是 ViewModel 创建时的那个。
     */
    private val connectionProbe = ConnectionProbe(viewModelScope, providerManager) {
        localSetting.activeModel
    }

    private val keyPool = KeyPoolFacade(configStore, keyPoolStore, keyPoolRuntime, providerManager)

    /** 备用 Key（设置页增删）；实现见 [KeyPoolFacade]。 */
    override val backupKeys: StateFlow<List<BackupKeyUi>> get() = keyPool.backupKeys

    /** Key 池状态一行摘要（几把可用 / 几把冷却 / 最早多久恢复）。 */
    override val keyPoolSummary: StateFlow<String> get() = keyPool.keyPoolSummary

    /** 转发：buildMainClient 每次取 client 前调用（增删/换档案即时生效）。 */
    private fun refreshKeyPool() = keyPool.refreshKeyPool()

    /** 重新读取备用 Key 并刷新 UI 状态（设置页增删后调用）。 */
    override fun reloadBackupKeys() = keyPool.reloadBackupKeys()

    /** 新增一把备用 Key（空白/已存在则忽略）。 */
    override fun addBackupKey(rawKey: String, label: String) = keyPool.addBackupKey(rawKey, label)

    override fun removeBackupKey(id: String) = keyPool.removeBackupKey(id)

    /** 主模型客户端：每次现建（Key 池 / 自定义头体 / 档案切换即时生效）。实现见 ModelConfigController。 */
    private fun buildMainClient(): LLMClient = modelCtl.mainClient()

    /**
     * W-102：粘性激活的工具组（LRU 序：最久未用在前）。
     *
     * 进程内唯一实例，由 loop 的元工具 `__use_tools` 就地修改；每次回合收尾
     * 经 [ToolGroupsFacade] 落盘，杀进程后还能带回来。
     *
     * 为什么不放 loop 内部：loop 是「一次请求的执行器」，而「这次任务开过哪些组」
     * 要跨多次 send 保留——同一会话里第二次「帮我截图」不该再开一遍 ui 组。
     *
     * 作用域是**一次任务**，不是永久：新建会话时清空（见 [newConversation]）。
     * 上个任务开的 ui/shell 继续挂在每轮请求里，正是「不需要它的时候它还在付钱」。
     *
     * ⚠️ **必须声明在 [loop] 之前**。Kotlin 按声明顺序初始化属性，而 `RealAgentLoop` 的
     * `activeGroups` 是可空参数（null = 不粘性）。一旦把这段挪到 loop 后面，loop 构造时
     * 拿到的是 null，粘性**静默失效**——不报错、不崩溃，只是每次都退回「每回合新建」，
     * 而日志里看不出任何异常。改这段位置前先跑 `LocalModelVerification` 用例 8。
     */
    private val activeToolGroups: MutableSet<String> = ToolActivationStore.load(app)

    /** 组开关的增删/落盘/重算全在 facade；这里只留集合实例（loop 要的是同一个对象）。 */
    private val toolGroupFacade = ToolGroupsFacade(app, activeToolGroups, registry)

    /** 设置页的组清单（已启用在前，同状态内按工具数降序）。实现见 facade。 */
    override val toolGroupsUi: StateFlow<List<ToolGroupRow>> get() = toolGroupFacade.ui

    override fun refreshToolGroups() = toolGroupFacade.refresh()

    override fun dropToolGroup(group: String) = toolGroupFacade.drop(group)

    override fun enableToolGroup(group: String) = toolGroupFacade.enable(group)

    private fun resetToolGroups() = toolGroupFacade.reset()

    /** 出站守卫（P0-1/P0-3）：本回合读过私有内容后，`web_search` 先问用户。判据见 [EgressGuard]。 */
    private val egressGuard = EgressGuard(
        consent = { name, args -> requestEgressConsent(name, args) },
    )

    /** 出站确认：不复用 [requestApproval]——免审工具没有档位语义，且这件事不可记忆（发一次≠一直发）。 */
    private suspend fun requestEgressConsent(toolName: String, args: JsonObject): Boolean =
        approvalMutex.withLock {
            // 本回合已有一次「没人回应」：外发也不再问。真机上第二次弹的正是发送类卡片。
            if (approvalTurn.shouldSkipDialog()) return@withLock false
            val d = CompletableDeferred<Boolean>()
            val grant = ApprovalGrant("egress:$toolName", "对外发送（本回合读过私有内容）", memorizable = false)
            _pendingApproval.value = ApprovalRequest(toolName, ApprovalPreview.of(args.toString()), d, grant)
            val outcome: Boolean? = try { awaitApprovalDecision(d) } finally { _pendingApproval.value = null }
            AgentLogger.w("Approval", "egress $toolName ${approvalTurn.record(toolName, outcome, false, ApprovalPreview.of(args.toString()), _activeConversationId.value.orEmpty())}")
            outcome == true
        }

    /** §11.21.5：失败/停止回合的小票读数，接住 loop 的 checkpoint 快照（见 TurnGauge）。 */
    private val turnGauge = TurnGauge()

    private val loop = AgentLoopFactory.create(
        llmProvider = { buildMainClient() },
        registry = registry,
        session = RuntimeSessions.UI_MAIN, source = RunSource.MAIN, runtime = runtime,
        consent = Consent.ask { tool, args -> approvalHandler(tool, args) },
        // 接缝③：第一个真实守卫（此前 `productionSeams` 全仓零调用）。必须走它而不是
        // `AgentSeams(...)`：日志口子只在那里接回 AgentLogger，直接构造会让拒绝记录静默丢失。
        seams = productionSeams(toolGuards = listOf(egressGuard)),
        checkpoint = { turnGauge.observe(it) },
        // R1：回合日志是崩溃恢复的唯一依据；进程在「工具已执行、结果未落盘」时被杀，重进会重放写操作。
        journal = turnJournal, pits = PitStore.of(app.filesDir), notDone = NotDoneStore.of(app.filesDir), road = com.beichen.polaris.road.RoadStore.of(app.filesDir),
        // §11.21.2/§11.21.8：位置键用「新鲜」前台包名、页面与结构指纹，自家界面不算坑。
        foregroundPackage = { PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName) },
        foregroundPage = { DeviceContextStore.foregroundClassFresh() },
        foregroundStamp = { PageStamp.fresh(PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName)) },
        // §11.21.4 ④：执行日志的后果预演带上用户自定义语义依赖规则（与审批卡同源）。
        extraEffects = { DependencyStore.effectsOf(app.filesDir) },
        // L9：每轮运行都把当前记忆摘要注入系统提示；§11.17.5 第二格：收下的做法（试用中/常用）也走这道口（同为 TURN 段）
        memoryProvider = { listOf(memoryStore.summaryForPrompt(12, 1200), com.beichen.polaris.core.agent.SkillPrompt.block(com.beichen.polaris.core.agent.SkillDraftBox.snapshot(), PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName), com.beichen.polaris.core.agent.SkillDraftCollector.briefGoal()).let { it + AppKnowledgeStore.afterSkills(app, it, DeviceContextStore.foregroundPackageFresh()) }).filter { it.isNotBlank() }.joinToString("\n\n") },
        // Hotfix2：工具调用过程实时上屏（执行中卡 → 终态卡），
        // 修掉「AI 干完什么都在黑盒里、跑完才甩结果」的体验缺陷
        onEvent = ::handleAgentEvent,
        // R5+P5-1：回合事件 → 文本行（给人看，定位未配对 end 的 tool.start）+ NDJSON 流水（给脚本算）
        observer = com.beichen.polaris.core.agent.IdleWatch.wrap(TurnObservers.production(), viewModelScope, { pendingApproval.value != null || askUserPending.value != null || planPending.value != null || relayPending.value != null }, { stop() }),
        // Phase 2 DoD②：T01 流式文本增量 → 打字机草稿气泡（重新生成的新变体流式填入）
        onTextDelta = ::handleTextDelta,
        // 功能五（P1-9）：推理过程增量 → handleReasoningDelta（与正文分流，UI 折叠块）
        onReasoningDelta = ::handleReasoningDelta,
        // 真机第三轮 Bug A2：退避期间监听网络恢复——关掉飞行模式后「秒续」而不是干等满额
        networkRecovery = ConnectivityNetworkRecoveryWaiter(app),
        // R10：重试档位跟着当前供应商走。lambda 而不是构造时取值——
        // 用户在模型页切换供应商不必重启 App，下一次调用就该用新档位。
        retryProfileProvider = { ProviderCatalog.retryOf(modelCtl.config.value.providerId) },
        // W-102：粘性激活——同一会话第二次问「帮我截图」不必再开一遍 ui 组
        activeGroups = activeToolGroups
    )

    /**
     * T01 流式文本增量 → 草稿缓冲（在 [GenerationRunController] 内，[streamDraft] 是其投影）。
     * TextDelta 不进历史，仅用于「正在生成」的实时气泡；[send] / [regenerate]
     * 结束时清空并落库最终整条。缓冲自带锁（与 [msgLock] 解耦，锁序 msgLock→草稿锁）。
     * owner!=active（用户切到别的会话）时缓冲继续攒，切回时 [syncDraftDisplay] 恢复。
     */
    private fun handleTextDelta(delta: String) {
        // hotfix30：先攒进内存缓冲（权威态），仅 owner==active 才投影到显示态
        generation.appendText(delta)
    }

    /**
     * 功能五（P1-9）：推理过程增量 → [reasoningDraft]（思考折叠块的实时内容）。
     * 与 [handleTextDelta] 同一把锁串行化：两条流来自同一 LLM 收集协程、
     * 同一 UI 气泡消费，锁共享保证「思考」与「正文」的相对时序不乱。
     */
    private fun handleReasoningDelta(delta: String) {
        // hotfix30：同 handleTextDelta——缓冲权威 + 条件投影
        generation.appendReasoning(delta)
    }

    /**
     * 功能五（P1-5）：当前会话累计 token 用量（对所有助手气泡的 usage 求和）。
     * 切会话时随 [_messages] 重载自动切换；UI 在对话页顶部常驻显示。
     */
    override val sessionUsage: StateFlow<TokenUsage> = messages
        .map { items ->
            TokenUsage.sum(items.filterIsInstance<UiItem.Assistant>().mapNotNull { it.usage })
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, TokenUsage.EMPTY)

    /**
     * 供应商瞬时失败的「自动恢复」进行态（Phase 2 DoD③）：非 null 时 UI 显示
     * 「正在恢复（n/N）· 原因」横幅。由 [handleAgentEvent] 的 RetryStarted/RetryFinished
     * 驱动置位/清除；[send] / [regenerate] / [stop] 收尾处再兜底清空，杜绝残留。
     */
    private val _retryState = MutableStateFlow<RetryState?>(null)
    override val retryState: StateFlow<RetryState?> = _retryState.asStateFlow()

    /** 本轮回答因输出上限被截断（非 null 时 UI 显示提示条）。不落盘；每次开始生成时清空。 */
    private val _truncationNotice = MutableStateFlow<String?>(null)
    override val truncationNotice: StateFlow<String?> = _truncationNotice.asStateFlow()

    /** 「知道了」→ 收起截断提示（下一条消息发出前不再打扰）。 */
    override fun dismissTruncationNotice() { _truncationNotice.value = null }

    /** §11.21.5 小票与会话总账；§11.21.8 ① 判据入库；§11.20.5 本回合出了边界的动作。 */
    private val receipt = ReceiptFacade(ownerActive = { isOwnerActive() }, rememberDone = { p, l ->
        DoneLibraryStore.of(app.filesDir).remember(DoneLibrary.tasks(p), l)
    }, boundaryNotes = { since -> CompensationStore.of(app.filesDir).snapshot().filter { it.at >= since } }, gauge = { turnGauge.reading() })
    override val receiptNotice: StateFlow<String?> get() = receipt.notice
    override fun dismissReceiptNotice() = receipt.dismiss()

    /**
     * 本地历史超过 [ConversationStore.MAX_TURNS] 被挤出工作集时给一次可见提示。
     *
     * 复用截断 banner（用户体验上是同一件事：屏幕上的对话变短了），但文案必须与「回答达到
     * 输出上限」区分开——一个是我们的工作集装不下、早期的移走了，一个是模型没写完。
     *
     * W-RT9 起措辞从「已删除」改成「已转入归档」：数据不再真丢，说「删除」是错的，
     * 会让用户白心疼一遍。但仍要提示——工作集确实变短了，不吭声才更可疑。
     *
     * 已有提示时不覆盖：同一会话连续追加会连着触发，覆盖只会让文案闪。
     */
    private fun noticeHistoryTruncated(dropped: Int) {
        // 日志留在这里而不是 ConversationStore：那个类被 harness 以「纯 JVM 自编译」
        // 的方式测（逐个列源文件），引日志设施会破坏「零依赖可跑」的前提。
        AgentLogger.w(
            "ChatViewModel",
            "会话历史超过 ${ConversationStore.MAX_TURNS} 轮，最早的 $dropped 轮已转入归档"
        )
        if (_truncationNotice.value == null) {
            _truncationNotice.value =
                "⚠️ 本会话已超过 ${ConversationStore.MAX_TURNS} 轮，最早的 $dropped 轮已转入归档" +
                    "（导出 Markdown 时仍会完整包含）"
        }
    }

    /** 过程事件 → UI 实时更新（Hotfix2）。工具并行执行时多线程回调，读写列表加锁防丢更新。
     * hotfix30：_messages 是 active 会话的显示态——owner!=active（用户切到别的会话）
     * 时只落盘（appendToStore 按 owner）不上屏，切回时 loadConversation 从 store 重建。 */
    private fun handleAgentEvent(ev: AgentEvent) = synchronized(msgLock) {
        when (ev) {
            is AgentEvent.ToolStarted -> {
                val item = UiItem.Tool(
                    call = ev.call,
                    result = "",
                    isError = false,
                    running = true
                )
                // hotfix30：显示态只在 owner==active 时更新（切走期间只落盘）
                // 功能三：执行中态先落一条占位（终态到达后按 call.id 覆盖，见 ConversationStore.appendMessage）
                emitTo(item)
            }

            is AgentEvent.ToolFinished -> {
                val done = UiItem.Tool(
                    call = ToolCall(ev.message.id, ev.message.name, ev.message.arguments),
                    result = ev.message.content,
                    isError = ev.message.isError,
                    images = ev.message.images,
                    running = false
                )
                // R-06：显示态命中才替换；落库无条件（旧写法把两件事绑在一个 if 上，
                // 切走后终态既不替换也不落库，占位永久留在文件里）
                projection.finishTool(ev.message.id, done)
                appendToStore(done)
                advanceRunState(ev.message.name) // C2：推进「第几步 + 做过哪些工具」
                // finishTool 返回 false（用户切走了）= 只落库不上屏；切回时从 store 重建
            }

            // Phase 2 DoD③：准备重试 → 置位「正在恢复」横幅（U 显示 n/N + 原因）
            is AgentEvent.RetryStarted -> {
                _retryState.value = RetryState(ev.attempt, ev.max, ev.reason)
                // W-49：重试是**整次重新请求**，上一轮已推上屏的增量会从头再来一遍；
                // 429 退避要等 10/30/60 秒，重复比丢内容更刺眼，所以先清缓冲。
                // 锁序：msgLock → 草稿锁（反向不存在，handleTextDelta 不取 msgLock）。
                generation.clearDrafts()
            }

            // Phase 2 DoD③：重试收尾（成功 / 最终失败 / 取消）→ 清除横幅
            is AgentEvent.RetryFinished -> {
                _retryState.value = null
            }

            // 中间步思考：无正文不成变体，实时落库才能与工具交替成链
            is AgentEvent.AssistantStep -> emitTo(UiItem.Assistant("", reasoning = ev.message.reasoning))

            // 输出撞到长度上限：界面上「说到一半」与「说完了」长得一模一样，得明说一句
            is AgentEvent.OutputTruncated ->
                _truncationNotice.value = "⚠️ 回答达到输出上限，内容可能不完整——回复「继续」可接着写"
        }
    }

    /** 更新当前生效档案的 config（清洗 + 落盘 + 内存流，实现在 [ModelConfigController.update]）。 */
    override fun updateConfig(cfg: ModelConfig) = modelCtl.update(cfg)

    /** 新建档案（空白起步、立即切换过去）；命名语义与返回值见 [ModelConfigController.add]。 */
    override fun addProfile(name: String?): String = modelCtl.add(name)

    /** 切换生效档案；运行中切换对下一轮请求生效。 */
    override fun switchProfile(id: String) = modelCtl.switch(id)

    /** 重命名档案（空名忽略）。 */
    override fun renameProfile(id: String, name: String) = modelCtl.rename(id, name)

    /** 删除档案；只剩一个时拒绝，删当前会切到剩下第一个。 */
    override fun deleteProfile(id: String) = modelCtl.delete(id)

    /** 「测试连接」（3.1 第五批拆出，实现见 [ConnectionProbe]）。 */
    override fun testConnection(baseUrl: String, apiKey: String, model: String, providerId: String) =
        connectionProbe.test(baseUrl, apiKey, model, providerId)

    // —— 模型列表拉取（模型配置页「选择模型」弹窗）—— 3.1 拆出 ModelListFacade ——

    /**
     * 列表拉取域整块搬进 [ModelListFacade]：它只依赖 configStore（收藏落盘）与一个
     * 协程作用域，与生成链零交集。这里保留 override 转发，契约一行没动。
     */
    private val modelListFacade = ModelListFacade(configStore, viewModelScope)

    /** 「选择模型」弹窗的模型 id 列表；emptyList = 未拉取或拉到空。 */
    override val modelList: StateFlow<List<String>> get() = modelListFacade.modelList

    /** 收藏的模型名（收藏区恒在列表最前，跨端点共用）。 */
    override val favoriteModels: StateFlow<List<String>> get() = modelListFacade.favoriteModels

    /** 是否正在拉取模型列表：UI 显示 loading，并作并发守卫。 */
    override val modelListLoading: StateFlow<Boolean> get() = modelListFacade.modelListLoading

    /** 拉取失败文案（已脱敏后截断）；null = 无错误。 */
    override val modelListError: StateFlow<String?> get() = modelListFacade.modelListError

    /** 收藏 / 取消收藏（即时落盘，重启不丢）。 */
    override fun toggleFavoriteModel(name: String) = modelListFacade.toggleFavoriteModel(name)

    /** 拉取模型列表（并发守卫 + Dispatchers.IO + 失败脱敏，见 facade）。 */
    override fun fetchModelList(baseUrl: String, apiKey: String, providerId: String) =
        modelListFacade.fetchModelList(baseUrl, apiKey, providerId)

    /** 清空模型列表三状态（弹窗关闭时调用：cancel 在途任务 + 三态归零）。 */
    override fun clearModelList() = modelListFacade.clearModelList()

    // —— L8 运行日志（日记）：出错可定位 ——

    // —— L8/L9 转发：实现见 LogsFacade / MemoryFacade（3.1 第二批拆出）——

    /** 拉取最近 200 条日志文本（最新的在前）刷新 UI。 */
    override fun refreshLogs() = logsFacade.refreshLogs()

    /** 清空日志（内存缓冲 + 当日文件），随后刷新列表。 */
    override fun clearLogs() = logsFacade.clearLogs()

    /** 导出日志全文，供用户复制到剪贴板排查问题。 */
    override fun exportLogs(): String = logsFacade.exportLogs()

    /** 当前日志文件绝对路径（卡片底部展示，方便 adb pull）。 */
    override fun logFilePath(): String = logsFacade.logFilePath()

    /** 刷新记忆列表（最近 50 条，按更新时间倒序）。 */
    override fun refreshMemories() = memoryFacade.refreshMemories()

    /** 手动新增一条记忆（UI 直接录入，默认 note / 重要度 5）。 */
    override fun addMemory(content: String, kind: String, tags: List<String>) =
        memoryFacade.addMemory(content, kind, tags)

    /** 关键词检索记忆；结果直接替换列表，便于查看命中情况。 */
    override fun searchMemory(query: String) = memoryFacade.searchMemory(query)

    /** 遗忘指定记忆并重刷新列表。 */
    override fun forgetMemory(id: String) = memoryFacade.forgetMemory(id)

    override fun setMemoryPinned(id: String, pinned: Boolean): Boolean = memoryFacade.setMemoryPinned(id, pinned)
    override fun setMemoriesPinned(ids: Collection<String>, pinned: Boolean): MemoryStore.BulkPinResult = memoryFacade.setMemoriesPinned(ids, pinned)

    /** §11.21.6：钉住条目的冲突提示（只读）。 */
    override fun memoryConflicts(id: String): List<MemoryItem> = memoryFacade.memoryConflicts(id)

    /** 编辑一条记忆；失败返回 false（对话框保持打开），见 facade。 */
    override fun updateMemory(id: String, content: String, salience: Int, tags: List<String>): Boolean =
        memoryFacade.updateMemory(id, content, salience, tags)

    /** 清空全部记忆（UI 需二次确认）并重刷新列表。 */
    override fun clearMemory() = memoryFacade.clearMemory()

    /** 复用 importStatus 展示一次性提示（如“已复制到剪贴板”）。 */
    fun setImportStatus(msg: String) = skillsCtl.setStatus(msg)

    /** 功能四（P0-2）：待发图片（只读投影；状态与写入口在 [ComposerState]）。 */
    override val pendingImages: StateFlow<List<String>> get() = composer.pendingImages

    /**
     * 功能四（P0-2）：把相册选中的图片读成 data URL 挂到待发列表。
     *
     * 压缩到长边 ≤ [MAX_EDGE]、JPEG 质量 80——1080×2214 原始截图 base64 约好几 MB，
     * 直接塞进请求会超上下文且慢。失败（权限撤销/文件被删）返回 false，由调用方提示。
     */
    override suspend fun attachImageFromUri(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            // 审计 F27：待发图片此前无数量上限。每张 base64 约 200~400KB，
            // 连选 30 张就是 10MB 常驻 StateFlow，且整个拼进请求体——供应商多半直接拒。
            if (composer.imageCount >= AttachmentIo.MAX_PENDING_IMAGES) return@runCatching false
            // 审计 F26：修前是 decodeStream 直接解原图。一张 108MP 的照片是
            // 12000×9000×4B ≈ 432MB 的位图，decode 当场 OOM——scaleDown 根本没机会执行
            // （它注释里写的「两阶段解码在调用方已完成」其实并不存在）。
            val bitmap = AttachmentIo.decodeSampled(app.contentResolver, uri, MAX_EDGE) ?: return@runCatching false
            val scaled = AttachmentIo.scaleDown(bitmap, MAX_EDGE)
            val bytes = try {
                ByteArrayOutputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                    out.toByteArray()
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
                bitmap.recycle()
            }
            val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
            composer.addImages(listOf("data:image/jpeg;base64,$encoded"))
            true
        }.getOrDefault(false)
    }

    /** 功能四（P0-2）：附件图片长边上限——兼顾视觉模型识别效果与请求体积。 */
    private companion object {
        const val MAX_EDGE = 1024

        /**
         * 「发送打断上一轮」时等旧回合收尾的上限。
         *
         * 4 秒是权衡：太短会把正常收尾（落盘 + 重建消息列表）判成卡死，用户点两次发送
         * 才成功；太长则「按了发送没反应」超过人的耐心阈值。超时后不开始新一轮，
         * 只提示重试——两轮重叠的代价（运行态被旧轮抹掉）远大于让用户多点一次。
         */
        const val INTERRUPT_WAIT_MS = 4_000L

        /**
         * 打断提示停留时长：要盖过 [INTERRUPT_WAIT_MS]，用户才看得见「刚才为什么断了」。
         */
        const val INTERRUPT_NOTICE_MS = 5_000L

        /**
         * 自动续跑时代用户发出的那句话。
         *
         * 必须落在 `isResumeIntent` 的白名单里，否则续跑上下文不会拼进请求，
         * 「自动续跑」就退化成「把用户的话重复发一遍」。
         * 用最短的「继续」而不是「继续上次的任务」：前者在所有白名单文本里最不像
         * 用户可能误读的一句话，而且长度不会撞上 12 字上限。
         */
        const val AUTO_RESUME_TEXT = "继续"

        /**
         * W-46：喂给模型的历史最多回看多少轮（P0-1 起 = 保留**原文**的轮数）。
         *
         * 超出的部分不再丢弃：`HistoryCompactor` 会把它们折成一段摘要排在最前，
         * 所以这个数字只是「细节保留到哪」，不是「记忆保留到哪」。
         * 真正的体积上限仍由 `ContextBudget` 按 token 预算兜。
         */
        const val PRIOR_TURNS_MAX = 20

        /** W-8 P1-C：截图工具名——本回合批准过一次后后续截图免弹窗（见 [requestApproval]）。 */
        const val SCREENSHOT_TOOL = "ui_screenshot"
    }

    /** 功能四（P0-2）：移除待发图片。 */
    override fun removePendingImage(url: String) = composer.removeImage(url)

    /** 功能五（P1-4）：待发文件（只读投影）。分派见 [attachFileFromUri] 的 ①②③，其余格式明确拒绝。 */
    override val pendingFiles: StateFlow<List<PendingFile>> get() = composer.pendingFiles

    /**
     * 功能五（P1-4）：读取文件并按其类型挂到待发清单；返回精确结果供 UI 反馈。
     *
     * 「该怎么处理」在 [AttachmentPlan]（额度共用、无扩展名、大小写都在那边有判据）；
     * 这里只按 route 做 I/O，并把结果翻译成 UI 要的 [FileAttachResult]。
     */
    override suspend fun attachFileFromUri(uri: Uri): FileAttachResult = withContext(Dispatchers.IO) {
        runCatching {
            val name = AttachmentPlan.displayName(queryDisplayName(uri))
            when (val route = AttachmentPlan.route(name, composer.imageCount)) {
                is AttachmentRoute.Reject -> FileAttachResult.Failed(route.reason)

                is AttachmentRoute.Pdf -> {
                    val images = AttachmentIo.renderPdf(
                        app.contentResolver, uri, route.pages, MAX_EDGE
                    )
                    if (images.isEmpty()) {
                        FileAttachResult.Failed("PDF 打开失败或没有可渲染页面")
                    } else {
                        composer.addImages(images)
                        FileAttachResult.Images(name, images.size)
                    }
                }

                AttachmentRoute.Docx -> {
                    val text = AttachmentIo.readDocx(app.contentResolver, uri)
                    if (text.isBlank()) {
                        FileAttachResult.Failed("DOCX 里没有提取到文字（可能是纯图片文档）")
                    } else {
                        composer.addFile(PendingFile(name, text.take(AttachmentPlan.MAX_FILE_CHARS)))
                        FileAttachResult.Text(name, text.length)
                    }
                }

                AttachmentRoute.Text -> {
                    val text = AttachmentIo.readText(app.contentResolver, uri)
                        ?.take(AttachmentPlan.MAX_FILE_CHARS)
                    if (text.isNullOrBlank()) {
                        FileAttachResult.Failed("文件为空或无法读取")
                    } else {
                        composer.addFile(PendingFile(name, text))
                        FileAttachResult.Text(name, text.length)
                    }
                }
            }
        }.getOrElse { FileAttachResult.Failed("读取失败：${it.message ?: "未知错误"}") }
    }

    /** 功能五（P1-4）：移除待发文件。 */
    override fun removePendingFile(name: String) = composer.removeFile(name)

    /** ContentResolver 查显示名（拿不到就回落 null，由调用方兜底命名）。 */
    private fun queryDisplayName(uri: Uri): String? = runCatching {
        app.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()

    /**
     * W-46：把已发生的轮次摊平成「本回合之前的历史」，交给 AgentLoop 一起发。
     *
     * 为什么必须补这一块：loop 每回合只造「系统提示 + 当前输入」两条消息，会话历史虽然
     * 完整落盘，却从未进入请求——模型在多点追问里没有任何指代对象（「它」「继续」
     * 「第二个方案」一律失忆）。这里按轮次取 `user.content` + **当前选中变体**的
     * assistant 正文，按时间正序交给 loop，体积由 `ContextBudget` 按 token 预算裁剪。
     *
     * 只取正文、**不带工具 trace**：把历史 `tool` 消息塞回去必须与对应
     * `assistant.tool_calls` 严格配对，跨回合重建极易让严格供应商直接 400；而工具过程
     * 属于上一回合的执行细节，对「刚才说的那件事」的指代没有帮助。
     * **但工具名要带上**（只带名字、不带结果）：摘要里一句「涉及工具：ui_batch、take_screenshot」
     * 就能挡住「把已经做过的事再做一遍」这类重复，成本只有十几个字符。
     *
     * P0-1 起窗口外的轮次不再消失，交给 [HistoryCompactor] 折成一段摘要；
     * 本函数只做「存储结构 → 压缩视图」的映射，不含任何取舍逻辑（那里要能单测）。
     *
     * @param convId 目标会话（null / 不存在 → 空历史，等价旧行为）
     * @param excludeLastTurn 重新生成时用：最后一轮正要重做，不能把它自己的旧答案当历史
     */
    private fun buildPriorMessages(
        convId: String?,
        excludeLastTurn: Boolean = false
    ): List<ChatMessage> {
        val rec = convId?.let { runCatching { conversationStore.load(it) }.getOrNull() }
            ?: return emptyList()
        val turns = if (excludeLastTurn) rec.turns.dropLast(1) else rec.turns
        return HistoryCompactor.buildPriorMessages(turns.map { it.toPriorTurn() }, PRIOR_TURNS_MAX)
    }

    override fun send() {
        if (!composer.canSend()) return // 纯附件也能发：判据与发送键同源（ComposerState.canSend）
        val text = composer.text.trim().ifBlank { "［已发送附件］" } // 占位：空气泡没高度，落盘后看不出
        com.beichen.polaris.core.agent.SkillDraftCollector.noteGoal(text, PitSite.withoutOwner(DeviceContextStore.foregroundPackageFresh(), app.packageName)) // §11.17.5：递目标原话与前台包名（起草技能用，不改行为）
        if (isRunning.value) {
            // 打断仲裁（core/voice/InterruptPolicy）。
            //
            // 改造前这里是 `if (text.isBlank() || isRunning.value) return` —— 用户在等回答时
            // 想改口，唯一的办法是先点「停止」再点「发送」，而且他不知道要先点停止
            // （发送键是灰的）。语音场景更糟：模型念着，用户说话，麦克风按钮根本不显示。
            //
            // 现在：发送即打断。用户明确按了发送，这是他能给出的最高意图表达，
            // 把旧回答跑完只是浪费他的时间与 token。
            val decision = InterruptPolicy.decide(
                Activity(turnRunning = true, speaking = speaker.speaking.value),
                RequestSource.Text,
            )
            when (decision) {
                is InterruptDecision.AcceptAfter -> {
                    viewModelScope.launch {
                        AgentLogger.i("Chat", "发送触发打断：stop=${decision.stop}")
                        // 必须先真的等旧一轮收尾（见 cancelAndWait 的注释），
                        // 否则旧轮的 finish 会抹掉新一轮的运行态。
                        val ok = generation.cancelAndWait(INTERRUPT_WAIT_MS)
                        if (!ok) {
                            // 超时说明旧回合连取消都不响应。此时开始新一轮会造成两轮重叠，
                            // 宁可让用户再点一次——这是可控的失败。
                            showInterruptNotice("上一轮还在收尾，请稍后再发一次")
                            return@launch
                        }
                        voiceArbiter.stopSpeech()
                        if (decision.notice.isNotBlank()) showInterruptNotice(decision.notice)
                        // 递归：此刻 isRunning 已为 false（join 保证 finish 已执行），走正常路径。
                        // 重新读 input.value 是有意的——用户在这几秒里改了字，发改后的。
                        send()
                    }
                    return
                }

                is InterruptDecision.Reject -> {
                    showInterruptNotice(decision.message)
                    return
                }

                InterruptDecision.Accept -> Unit // isRunning=true 时不可能，继续走下面
            }
        }
        // W-8 P1-C / 2026-11-22：新回合重置审批记账（截图缓存 + 超时标志），跨回合不继承
        approvalTurn.reset()
        // 功能四（P0-2）/ 功能五（P1-4）：摘走待发附件（"取走 + 清空"在 takeAttachments 内一次完成）
        val (images, files) = composer.takeAttachments()
        composer.clear()
        // 功能五（P1-8）：发送成功即草稿使命结束——清掉该会话草稿，
        // 否则切走再回来输入框会复活刚发过的原文（用户视角：见鬼了）
        draftStore.remove(_activeConversationId.value)
        // hotfix30：捕获在途归属会话——此后所有在途写（appendToStore/handleAgentEvent/
        // 流式草稿）按它落盘，用户切走再切回不写串；finally 清
        val owner = _activeConversationId.value
        // W-46：先把历史摊平（此时当前这句还没落库，天然不含本轮）——loop 每回合只造
        // 「系统提示 + 当前输入」，不带历史就会出现「它 / 继续 / 第二个方案」全失忆
        // （放在 begin 之前：摊平是纯读 store，不需要运行态已置位）
        // R1：上次被中止的孤儿调用说明，只注入下一轮请求一次。
        // 为什么要注入而不是只弹提示：历史里那条 assistant 说了「我来写这个文件」就断了，
        // 模型下一轮看到这段会自然地说「那我重新执行」——而那次写可能已经生效了。
        // 不落库是因为它属于恢复期的临时上下文，写进会话会在分支/导出里变成一段错位的发言。
        val recoveryNote = pendingRecoveryNote?.also { pendingRecoveryNote = null }
        val priorMessages = if (recoveryNote.isNullOrBlank()) {
            buildPriorMessages(owner)
        } else {
            buildPriorMessages(owner) + AssistantMessage(recoveryNote)
        }
        // W-54：开场仪式（置 owner / 生成中标识 / 清缓冲 / 开运行态）由控制器在 start 里做。
        // placeholderDraft=false——用户消息气泡本身就是「在生成」的占位，不必再造空草稿行。
        // 审计 F12：只记长度不记内容——这行进磁盘日志，导出诊断包会整段带走。
        AgentLogger.i("Chat", "用户发送 ${text.length} 字" +
            (if (images.isNotEmpty()) "（含 ${images.size} 张图片）" else "") +
            (if (files.isNotEmpty()) "（含 ${files.size} 个文件）" else ""))

        // L4 主动感知：把当前设备上下文自动拼进用户输入，让模型“知道”手机在干什么
        val ctxPrompt = DeviceContextStore.snapshot().toPrompt()
        // 功能五（P1-4）：文件正文以带文件名的附件块拼在「当前请求」之前——
        // 模型先看到材料、再看问题，符合人的阅读顺序；文件名保留，
        // 模型回答时能引用「在 xx.txt 里...」
        val fileBlock = files.joinToString("\n\n") { "[附件：${it.name}]\n${it.text}" }
        // W-28：@提及的文件内容（按预算截断），让模型直接看到被点名的文件
        val mentionBlock = resolveMentionBlock(text)
        // W-28：会话绑定的项目目录下的 AGENTS.md / README.md（项目规则）
        val projectRules = projectRulesBlock()
        val prefix = listOfNotNull(
            projectRules.takeIf { it.isNotBlank() },
            ctxPrompt.takeIf { it.isNotBlank() },
            mentionBlock.takeIf { it.isNotBlank() },
            fileBlock.takeIf { it.isNotBlank() }
        ).joinToString("\n\n")

        // C 批：续跑。用户说「继续」且上次任务处于 interrupted 时，把进度摘要
        // 拼进本轮上下文，让模型知道「上次做到哪、已经做过什么」，从断点接着做
        // 而不是从头再来或直接说完成。
        //
        // 必须在下面 save() 覆盖运行态**之前**取——save 会把状态改写成本轮的新任务。
        val resumeContext = if (isResumeIntent(text)) {
            agentRunStateStore.buildResumeContext()
        } else {
            null
        }
        val fullInput = buildString {
            if (prefix.isNotBlank()) {
                append(prefix)
                append("\n\n")
            }
            if (resumeContext != null) {
                append(resumeContext)
                append("\n\n")
            }
            if (prefix.isBlank() && resumeContext == null) {
                append(text)
            } else {
                append("用户当前请求：")
                append(text)
            }
        }

        // W-16：从用户这句话里抽取「明确值得长期记住」的内容（异步、失败不影响本轮）
        autoCaptureMemory(text)

        // T05：运行句柄由控制器持有（stop() 取消它）；收尾由 start 的 finally 兜底，
        // 取消路径也会走到——否则 UI 永远停在「运行中」、发送键禁用。
        // rebuildMessages=true：Phase 2 DoD② 要求收尾用轮次变体结构重建消息列表，
        // 补上助手气泡的变体游标元数据（首条回答变体数=1，切换器不显示；重新生成后 >1）
        generation.start(owner, placeholderDraft = false, rebuildMessages = true) {
            try {
                // B 批：长任务保活 + 运行态落盘。
                // 前台服务把进程提到前台，避免切后台被系统回收；
                // 运行态让进程真被杀时，下次启动知道「上次到哪一步」。
                AgentRunService.start(app, text.take(40))
                // C 批：续跑时保留上次的 prompt 与已完成步数——
                // 否则运行态会被「继续」两个字覆盖，再中断一次就彻底丢了上下文。
                val priorState = if (resumeContext != null) agentRunStateStore.load() else null
                agentRunStateStore.save(
                    AgentRunState(
                        sessionId = owner,
                        prompt = priorState?.prompt?.takeIf { it.isNotBlank() } ?: text,
                        stepIndex = priorState?.stepIndex ?: 0,
                        status = AgentRunState.STATUS_RUNNING,
                        startedAt = priorState?.startedAt?.takeIf { it > 0 } ?: System.currentTimeMillis(),
                        updatedAt = System.currentTimeMillis(),
                        doneTools = priorState?.doneTools ?: emptyList(),
                        // 熔断计数必须随状态一起搬过去：这行 save 会整体覆盖磁盘上的状态，
                        // 不带这个字段就等于每轮自动续跑都把计数清零，熔断永远不生效，
                        // 一个「一跑就被杀」的任务会无限自动重试。
                        autoResumeAttempts = priorState?.autoResumeAttempts ?: 0,
                        // 退避锚点必须一起搬：不带它则每次 send 都把「刚续过」的时间清零，退避形同虚设。
                        lastAutoResumeAt = priorState?.lastAutoResumeAt ?: 0L
                    )
                )
                // W-19：MCP 工具启动后异步注册；首条消息最多等 8 秒，避免模型看不到 MCP 工具。
                mcpTools.awaitReady()
                // Hotfix2：用户消息立即上屏；工具调用过程由 handleAgentEvent 实时渲染（执行中卡 → 终态卡）；最终历史只补文本回答，工具卡按 call.id 去重
                val userItem = userBubbleItem(text, images, files.map { it.name }, System.currentTimeMillis())
                appendUiItem(userItem)
                appendToStore(userItem) // 功能三：聊天记录同步落盘
                // W-26：首轮对话后异步生成标题。
                // W-93：**必须放到本轮结束之后**——原来在这里发起，本地模型下会和主回答
                // 抢同一个引擎：15:33:06 那轮两个 prefill 交错（60 token 3873ms + 85 token
                // 5374ms），首字被拖到 9709ms。标题是锦上添花，不值得让用户多等 9 秒。
                // 调用点见本轮结束后（finalAnswer 落库之后）。
                // 先拿到 Result，再在同一个挂起体里做后续 IO：Result.onSuccess 的 lambda 不是 suspend
                val outcome = runCatching { loop.send(fullInput, images, priorMessages) }
                // 流式草稿使命结束：最终回答以整条消息落库（防草稿与整条同时显示）。
                // hotfix30：清内存缓冲；显示态经 syncDraftDisplay 投影（owner!=active 时本就是 null）
                //
                // 【真机第三轮修复】清空前先把已流式生成的内容**捞出来**。
                // 用户点停止时，模型其实已经吐了十几片文本，但原实现直接把它连同缓冲一起丢掉，
                // 界面上只剩一句「已停止」——十几秒的产出白等。捞出来落成一条消息，
                // 用户至少能接着读/复制已经生成的部分。
                val partialDraft = generation.takeDraft()
                outcome.onSuccess { history ->
                    // 功能五（P1-5）：一个回合可能多次 LLM 往返（每次工具调用后都要再问一次模型），
                    // 每条 AssistantMessage 各带自己那次的 usage——合计后挂到最终回答气泡上，
                    // 中间轮（只有 toolCalls）不出气泡，其用量不至于丢
                    val turnUsage = TokenUsage.sum(
                        history.filterIsInstance<AssistantMessage>().map { it.usage }
                    )
                    val lastAnswer = history.filterIsInstance<AssistantMessage>()
                        .lastOrNull { it.content.isNotBlank() }
                    history.forEach { msg ->
                        when (msg) {
                            // 发送时已实时上屏，跳过防重复
                            is UserMessage -> Unit
                            // 过程事件已渲染过同 id 的工具卡；未渲染的才兜底补上
                            is ToolMessage -> {
                                val shown = messages.value.any { it is UiItem.Tool && it.call.id == msg.id }
                                if (!shown) append(msg)
                            }
                            // 空内容不出气泡；非 lastAnswer 的有正文步是**过程**，进 trace 保序
                            is AssistantMessage -> if (msg.content.isNotBlank()) {
                                append(msg, if (msg === lastAnswer) turnUsage else null, msg !== lastAnswer)
                            }
                            else -> Unit
                        }
                    }
                    // 【真机第四轮修复】空回复不能沉默失败。
                    //
                    // 模型返回 200 但 content 为空时（供应商偶发、内容被安全策略清空、回复被截断），
                    // 上面的 `if (msg.content.isNotBlank())` 会把这条 AssistantMessage 整个跳过——
                    // 那个空判断本意是挡住「中间轮只有 toolCalls 没有文本」的空气泡，
                    // 但对**最终轮也空**的情况同样生效，于是整个回合一个气泡都不产生。
                    //
                    // 表现（真机实测）：用户消息带着时间戳落下去了，下面一片空白，
                    // 发送键早已恢复正常。用户分不清是消息没发出去、模型抽风、还是仍在等待，
                    // 只会反复重发。这比报错更糟——报错至少说明了发生了什么。
                    //
                    // lastAnswer 已经是「本轮最后一条有文本的 Assistant」，它为 null 就说明
                    // 本轮没有任何文字输出（无论有没有工具调用），必须补一条明确提示。
                    if (lastAnswer == null) {
                        val hadTool = history.any { it is ToolMessage }
                        val emptyItem = UiItem.Assistant(
                            emptyReplyHint(hadTool),
                            timeMs = System.currentTimeMillis(), synthetic = true
                        )
                        emitTo(emptyItem)
                        AgentLogger.w(
                            "Chat",
                            "本轮无任何文字回答（工具调用=${if (hadTool) "有" else "无"}），已补提示气泡"
                        )
                    }
                    // §11.21.5：这一回合花了什么（不值得说时 facade 内部返回 null，界面不出现）。
                    receipt.finish(history, messages.value.takeLastWhile { it !is UiItem.User }, modelCtl.currentModel())
                    // 中间正文按序落库，但上屏只能追加到末尾——与工具卡错一拍；整表重建回到真实位置
                    if (history.any { it is AssistantMessage && it.content.isNotBlank() && it !== lastAnswer }) reloadActiveMessages()
                    // 功能五（P1-10）：只挂 send 路径（regenerate 是主动操作，用户盯着看）；后台才发
                    if (settingsFacade.completionNotifyEnabled.value) {
                        CompletionNotifier.notifyAnswerComplete(
                            app,
                            lastAnswer?.content.orEmpty()
                        )
                    }
                }
                outcome.onFailure {
                    // T05：取消是用户主动停止，不是错误——树尾闭合后历史已完整，给停止提示
                    if (it is CancellationException) {
                        AgentLogger.i("Chat", "运行已停止（历史已闭合，可继续提问）")
                        // 【真机第三轮修复】先落「已生成的部分」，再给停止提示。
                        // 文案也必须与事实一致：原来写「已完成的历史保留」，但实际连
                        // 已流式生成的正文本都被丢了——用户看到"保留"却找不到内容，比丢内容更糟。
                        val partial = partialDraft?.trim()
                        val notice = StopNotice.notice(messages.value.takeLastWhile { it !is UiItem.User }) { n -> registry.get(n)?.let { com.beichen.polaris.core.agent.ToolBudget.readOnlyOf(it) } }
                        val stopText = (if (!partial.isNullOrBlank()) { emitTo(UiItem.Assistant(partial, timeMs = System.currentTimeMillis())); "⏹ 已停止。以上是停止前已生成的部分，可基于它继续提问。" } else { "⏹ 已停止。本次没有生成任何内容。" }) + (if (com.beichen.polaris.core.agent.IdleWatch.consumeAutoEnded()) "\n" + com.beichen.polaris.core.agent.IdleEnd.notice() else "") + "\n" + notice.text
                        val stopItem = UiItem.Assistant(stopText, timeMs = System.currentTimeMillis(), synthetic = true, action = if (notice.canRetreat) com.beichen.polaris.core.UiAction.OPEN_FILE_BACKUP else "")
                        // hotfix30：停止气泡只上屏当前显示的正是 owner 会话时（切走期间只落盘）
                        emitTo(stopItem)
                        receipt.interrupted(messages.value.takeLastWhile { it !is UiItem.User }, modelCtl.currentModel(), true)
                        return@onFailure
                    }
                    AgentLogger.e("Chat", "运行失败", it)
                    receipt.interrupted(messages.value.takeLastWhile { it !is UiItem.User }, modelCtl.currentModel(), false)
                    // R-09：已生成的部分不能丢——重试被放弃时，它可能就是用户等的全部内容。
                    // 修前只有「用户点停止」这条路会抢救草稿，网络失败这条路直接连残稿一起丢。
                    partialDraft?.trim()?.takeIf { p -> p.isNotBlank() }?.let { p ->
                        val kept = UiItem.Assistant(p, timeMs = System.currentTimeMillis())
                        emitTo(kept)
                    }
                    // 气泡面向用户：技术异常在此映射成可读文案（完整堆栈已在日志里落盘）
                    val errItem = UiItem.Assistant(friendlyMessage(it), timeMs = System.currentTimeMillis(), synthetic = true)
                    emitTo(errItem) // 功能三：失败气泡也进聊天记录
                }
                // L9：把本轮对话沉淀成低权重 event 记忆，下次会话也能回忆起来（取消时 finalAnswer 为空，自然跳过）
                val finalAnswer = outcome.getOrNull()
                    ?.filterIsInstance<AssistantMessage>()
                    ?.lastOrNull()?.content
                    .orEmpty()
                if (finalAnswer.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            memoryStore.add(
                                "用户请求：${text.take(80)}｜结果：${finalAnswer.take(120)}",
                                "event",
                                emptyList(),
                                3
                            )
                        }
                    }
                    refreshMemories()
                }
                // W-93：主回答已落库、引擎空闲，只补算十几 token。R-02：传 owner（发起会话）；读当前会话会在用户切走后把标题写错对象。
                maybeGenerateTitle(owner, text)
            } finally {
                // 本层 finally 只做「本轮专属」的收尾（前台服务、运行态落盘）；
                // 运行态复位与消息重建由控制器的 finally 统一做（取消路径同样覆盖）
                // B 批：任务结束（无论成功/失败/取消）都停掉前台服务并把运行态标记为 done。
                // 若是取消（用户主动停），同样算「正常结束」——下次不该提示「被系统中断」。
                AgentRunService.stop(app)
                runCatching {
                    agentRunStateStore.save(
                        agentRunStateStore.load()?.copy(
                            status = AgentRunState.STATUS_DONE,
                            updatedAt = System.currentTimeMillis(),
                            note = ""
                        ) ?: return@runCatching
                    )
                }
            }
        }
    }

    /**
     * 把底层异常翻译成用户能看懂的中文提示。
     *
     * 规则（分支顺序、401 里给什么、怎么脱敏）全在 [ErrorText]，那里有 12 条 JVM 判据；
     * 这里只负责把「当前配置」读出来喂进去。
     */
    private fun friendlyMessage(e: Throwable): String =
        ErrorText.of(e, modelCtl.config.value.baseUrl, modelCtl.config.value.apiKey)

    /**
     * W-47：消息列表的唯一追加入口（见 [ConversationProjection.appendItem]）。
     * 读改写都在 [msgLock] 内完成——工具事件来自最多 5 路并行协程，无锁拼接会丢卡。
     */
    private fun appendUiItem(item: UiItem) = projection.appendItem(item)

    /** 整体替换（切会话/重建）。同样入锁，避免与在途工具回调交错后丢事件。 */
    private fun replaceUiItems(items: List<UiItem>) = projection.replace(items)

    private fun append(msg: ChatMessage, usage: TokenUsage? = null, asTrace: Boolean = false) =
        projection.appendMessage(msg, usage, asTrace)

    /** 同步一条消息到会话存储（按 owner 落库，见 [ConversationProjection.appendToStore]）。 */
    private fun appendToStore(item: UiItem) = projection.appendToStore(item)

    private fun emitTo(item: UiItem) { // owner 活跃才上屏；落盘无条件（hotfix30）
        if (isOwnerActive()) appendUiItem(item)
        appendToStore(item)
    }

    /** 刷新会话摘要列表（每次增删改后调用；抽屉最近对话区与顶栏标题消费）。 */
    private fun refreshConversations() {
        _conversations.value = conversationStore.list()
    }

    /**
     * 功能五（P1-4a）：导出指定会话为 Markdown 文本（抽屉长按菜单「导出 Markdown」）。
     * 会话不存在或为空返回空串——调用方（UI）据此不弹分享面板。
     * 纯读不改状态：导出是只读动作，不碰 updatedAt、不触发落盘。
     *
     * W-RT9：导出带上归档轮——「导出」在用户心里就是「把这对话完整拿走」，
     * 只给工作集那 200 轮等于悄悄少了一段。归档读取失败按空表处理（导出照样成立）。
     */
    override fun conversationMarkdown(convId: String): String {
        val rec = conversationStore.load(convId) ?: return ""
        if (rec.messages.isEmpty()) return ""
        return conversationToMarkdown(rec, conversationStore.archivedTurns(convId))
    }

    /* -------------------- 功能五（P1-7）：提示词库（快捷指令） -------------------- */

    /**
     * 提示词库存储（prompts.json 放 filesDir，原子写 + .bak，形态学 MemoryStore）。
     * 与 ConversationStore/MemoryStore 同一套持久化纪律，首次启动种内置 6 条。
     */
    private val promptStore = PromptStore(File(app.filesDir, "prompts.json"))

    private val _prompts = MutableStateFlow(promptStore.list())
    override val prompts: StateFlow<List<PromptItem>> = _prompts.asStateFlow()

    /** 新建/更新自定义提示词（内置会被拒收，UI 展示 [PromptUpsertResult.Rejected.reason]）。 */
    override fun savePrompt(draft: PromptItem): PromptUpsertResult {
        val result = promptStore.save(draft)
        if (result is PromptUpsertResult.Ok) _prompts.value = result.items
        return result
    }

    /** 删除提示词（内置受保护）。 */
    override fun deletePrompt(id: String): PromptDeleteResult {
        val result = promptStore.delete(id)
        if (result is PromptDeleteResult.Ok) _prompts.value = result.items
        return result
    }

    /** 「另存为自定义」：返回新 id（UI 随即切入该条编辑态）；源不存在返 null。 */
    override fun duplicatePromptAsCustom(id: String): String? {
        val newId = promptStore.duplicateAsCustom(id) ?: return null
        _prompts.value = promptStore.list()
        return newId
    }

    /**
     * 把提示词内容填进输入框（快捷指令的「一键唤起」终态）。
     *
     * 追加而非覆盖：输入框已有内容时换行续写——用户经常是「写了一半思路，
     * 选个提示词补个尾巴」；覆盖会静默毁掉他已打的字。空框则直接填入。
     */
    override fun insertPromptIntoInput(content: String) {
        composer.edit { current -> if (current.isBlank()) content else "$current\n$content" }
    }

    /* -------------------- 功能五（P1-4b）：全局备份 / 恢复 -------------------- */

    /**
     * 备份/恢复的四态机与两条不可退让的约束（不写 PAT、坏包先拒）都在 [BackupUseCase]，
     * 这里只转发与提供「恢复完重载 UI」的出口。
     */
    private val backup = BackupUseCase(
        app = app,
        scope = viewModelScope,
        conversations = conversationStore,
        memories = memoryStore,
        prompts = promptStore,
        config = configStore,
        keyPool = keyPoolStore,
        drafts = draftStore,
        onRestored = ::onBackupRestored,
    )

    override val backupState: StateFlow<BackupUiState> = backup.state

    /** 复位一次性状态（UI 消费完 Done/Failed 后调用）。 */
    override fun consumeBackupState() = backup.consume()

    /** 导出全局备份到用户选定的 SAF 位置（见 [BackupUseCase.exportTo]）。 */
    override fun exportBackupTo(uri: Uri) = backup.exportTo(uri)

    /** 从备份文件恢复（破坏性，调用方须先二次确认；见 [BackupUseCase.restoreFrom]）。 */
    override fun restoreBackupFrom(uri: Uri) = backup.restoreFrom(uri)

    /**
     * 会话级状态迁移（新建 / 切换 / 删除 / 重命名 / 置顶 / 绑定目录）的单一入口。
     *
     * 为什么拆出去：这六个动作共用「草稿跟着会话走 / 下标派生状态作废 / 在途运行守卫」
     * 三条不变量，散在本类里时每处都要靠注释提醒。实现见 [ConversationEditor]，纯 JVM，
     * 有 scripts/qa/run-conversation-editor-verification.sh 真跑。
     */
    private val editor = ConversationEditor(
        store = conversationStore,
        drafts = draftStore,
        activeId = { _activeConversationId.value },
        setActiveId = { _activeConversationId.value = it },
        inputText = { composer.text },
        setInputText = { composer.set(it) },
        running = { isRunning.value },
        ownerId = { generation.owner },
        onConversationLoaded = { id -> replaceUiItems(projection.loadOf(id)) },
        onTranslationsStale = { _translations.value = emptyMap() },
        onListChanged = { refreshConversations() },
        onFreshConversation = { resetToolGroups() },
        onComposerHandoff = ::handoffComposerAttachments,
    )

    /** 恢复后的 UI 重载。顺序不可换：`editor.adopt` 会重建消息列表。 */
    private fun onBackupRestored(items: List<PromptItem>) {
        reloadPrompts(items)
        reloadConversations()
        refreshMemories()
        reloadProfiles()
        settingsFacade.reloadPreferences()
    }

    /** 恢复时提示词用**备份里的那份**，不是重读 store——store 可能还没落盘。 */
    private fun reloadPrompts(items: List<PromptItem>) {
        _prompts.value = items
    }

    /** 会话表整体替换后重建列表并 adopt：adopt 而非 switchTo，旧 id 可能已不存在。 */
    private fun reloadConversations() {
        refreshConversations()
        editor.adopt(conversationStore.ensureNotEmpty())
    }

    /** 档案表与当前档案 id 必须一起换——只换一个会出现「选中的档案不存在」。 */
    private fun reloadProfiles() = modelCtl.reload()

    /** 用当前会话的轮次变体结构重建消息列表（变体切换/重新生成/重新发问后调用）。 */
    private fun reloadActiveMessages() {
        projection.reloadActive()
        // W-30：消息下标全变，旧译文清掉（否则会显示到别的消息下面）
        editor.noteMessagesRebuilt()
    }

    /**
     * 换会话时交接待发附件，并在暂存超限时提示。
     *
     * 真机反馈「我选的照片会跟着我换话题跑到另一个话题去」，自测 A3 的期望是
     * 「新会话没有它、切回原会话它还在」。两条都要满足，所以既不能留着不管，
     * 也不能一丢了之——实现是 [handoffAttachments]（纯 JVM，harness 真跑）。
     *
     * 只有真的淘汰了东西才提示：正常切走切回不弹任何东西，用户看到图回来了就够。
     */
    private fun handoffComposerAttachments(prev: String, next: String, keepPrevious: Boolean) {
        val evicted = handoffAttachments(composer, attachmentParking, prev, next, keepPrevious)
        if (evicted > 0) showInterruptNotice("待发附件暂存已满，丢弃了 $evicted 个较早的")
    }

    /**
     * 新建对话并切过去（顶栏 / 抽屉「＋ 新对话」）。
     *
     * 运行中拒绝、粘性工具组随任务重置（W-102）都在 [ConversationEditor.create]。
     * 这里只把拒绝原因记进日志——UI 禁用按钮是双保险，真机上「点了没反应」时，
     * 日志至少要能回答是哪一个守卫拦的。
     */
    override fun newConversation() {
        editor.create()?.let { AgentLogger.i("Chat", "新建会话被拒：$it") }
    }

    /**
     * 切换到指定会话（抽屉「最近对话」点击）。
     *
     * hotfix30：运行中允许切换（真机反馈「我不能跳，不能过其他对话」）——在途任务按
     * owner 继续后台生成（只落盘不上屏），[ConversationEditor.switchTo] 只换显示态，
     * [syncDraftDisplay] 再按需恢复/清实时草稿（切到在途会话 → 恢复打字机；
     * 切到无关会话 → 清空，缓冲不丢）。
     */
    fun switchConversation(id: String) {
        if (id == _activeConversationId.value) return
        editor.switchTo(id)
        syncDraftDisplay()
    }

    /**
     * 删除会话；删的是当前会话则顺手切到剩下的最近一个。
     *
     * 两条拒绝（在途会话禁删、运行中禁删当前会话）与「删完不留孤儿草稿」的迁移
     * 都在 [ConversationEditor.delete]——那里是纯 JVM，有 harness 真跑。
     */
    override fun deleteConversation(id: String) {
        editor.delete(id)?.let { AgentLogger.i("Chat", "删除会话被拒：$it（$id）") }
    }

    /** 重命名会话。只改标题，不需要运行态守卫（理由见 [ConversationEditor.rename]）。 */
    override fun renameConversation(id: String, title: String) = editor.rename(id, title)

    /**
     * 功能五（P1-3）：置顶 / 取消置顶会话（抽屉长按菜单）。
     *
     * 与 rename 一样不需要运行态守卫：只改排序键，不切 activeConversationId、
     * 不动消息列表，在途事件仍按原 id 落盘（理由同 [ConversationEditor.setPinned]）。
     */
    override fun setConversationPinned(id: String, pinned: Boolean) = editor.setPinned(id, pinned)

    // —— L7 技能导入 / 卸载 / 授权（实现与状态都在 SkillController） ——

    override fun importFromUrl(url: String) = skillsCtl.importFromUrl(url)

    override fun importDemo() = skillsCtl.importDemo()

    fun importFromFile(bytes: ByteArray) = skillsCtl.importFromFile(bytes)

    override fun importFromUri(uri: Uri) = skillsCtl.importFromUri(uri)

    override fun uninstallSkill(id: String) = skillsCtl.uninstall(id)

    override fun setScriptAuthorization(id: String, allow: Boolean) = skillsCtl.setScriptAuthorization(id, allow)

    /** §11.21.12 第 3 条：导出提示词型技能为 SKILL.md（脚本型 / 无正文返回 null）。 */
    override fun exportSkillMarkdown(id: String): String? = skillsCtl.exportMarkdown(id)

    /** W-28：绑定/解绑当前会话的项目目录（空串 = 解绑）；迁移规则见 [ConversationEditor.bindWorkspace]。 */
    fun setConversationWorkspace(convId: String, dir: String) {
        editor.bindWorkspace(convId, dir)
        AgentLogger.i("Chat", "会话 $convId 绑定目录：${dir.ifBlank { "工作区根" }}")
    }

    /** W-28：工作区内可绑定的目录列表（相对路径，含根目录的空串）。 */
    fun workspaceDirs(): List<String> =
        runCatching {
            WorkspaceStore.listTree(app).asSequence()
                .filter { it.isDir }
                .map { it.path }
                .take(200)
                .toList()
        }.getOrDefault(emptyList())

    /**
     * W-28：项目规则块——读会话绑定目录下的 AGENTS.md / README.md。
     *
     * 为什么不放进每轮 user 消息：项目规则是**稳定上下文**，放进前缀会被
     * ContextBudget 当作普通内容压缩；以「项目规则」段喂给模型更容易被遵守。
     * 上限 4KB（规则文件通常很短，超长说明该拆分）。
     */
    private fun projectRulesBlock(): String {
        val convId = _activeConversationId.value
        val dir = runCatching { conversationStore.load(convId)?.workspaceDir }.getOrNull().orEmpty()
        if (dir.isBlank()) return ""
        val candidates = listOf("AGENTS.md", "README.md", "README.txt")
        for (name in candidates) {
            val path = if (dir.isBlank()) name else "$dir/$name"
            val content = WorkspaceStore.read(app, path) ?: continue
            val trimmed = content.take(PROJECT_RULES_LIMIT)
            val note = if (trimmed.length < content.length) "\n…（已截断）" else ""
            return "[项目规则：$path]\n$trimmed$note"
        }
        return ""
    }

    // —— W-30：消息收藏 ——

    /** 当前会话里这条内容是否已收藏（长按菜单据此显示「收藏」或「取消收藏」）。 */
    override fun isBookmarked(role: String, text: String): Boolean =
        bookmarkStore.contains(_activeConversationId.value, role, text)

    /**
     * 收藏 / 取消收藏一条消息；返回操作后是否处于「已收藏」。
     * 会话标题一并快照，收藏页在会话被删后仍能看出它来自哪里。
     */
    override fun toggleBookmark(role: String, text: String, timeMs: Long): Boolean {
        val convId = _activeConversationId.value
        val existed = bookmarkStore.contains(convId, role, text)
        if (existed) {
            bookmarkStore.removeByContent(convId, role, text)
        } else {
            val title = runCatching { conversationStore.load(convId)?.title }.getOrNull().orEmpty()
            bookmarkStore.add(convId, title.ifBlank { "未命名对话" }, role, text, timeMs)
        }
        _bookmarks.value = bookmarkStore.list()
        AgentLogger.i("Chat", if (existed) "取消收藏" else "收藏一条消息")
        return !existed
    }

    override fun removeBookmark(id: String) {
        bookmarkStore.remove(id)
        _bookmarks.value = bookmarkStore.list()
    }

    override fun clearBookmarks() {
        bookmarkStore.clear()
        _bookmarks.value = emptyList()
        AgentLogger.i("Chat", "已清空收藏")
    }

    // —— W-30：翻译 ——

    /**
     * 翻译一条消息（长按菜单调用）。
     *
     * 三条纪律：
     *  1. 同一时刻只允许一条在翻（[translatingIndex] 非空即忽略）——避免连点几次打满配额；
     *  2. 走**任务模型**（便宜），失败把原因写进状态而不是静默——用户点了就该有反馈；
     *  3. 结果按消息下标缓存在内存，不落盘（译文是临时视图，不是会话内容）。
     */
    override fun markStep(key: String) { StepMarkActions.mark(app.filesDir, key, memoryStore) }

    override fun translateMessage(index: Int, text: String, target: String) {
        if (text.isBlank()) return
        if (_translations.value.containsKey(index)) return
        if (_translatingIndex.value != null) return
        _translatingIndex.value = index
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                val client = buildTaskClient()
                val reply = client.chat(
                    listOf(
                        SystemMessage(TranslateLogic.systemPrompt(target)),
                        UserMessage(TranslateLogic.userPrompt(text))
                    ),
                    emptyList()
                )
                TranslateLogic.clean(reply.content, text)
                    ?: throw IllegalStateException("模型没有返回译文")
            }
            _translations.value = _translations.value + (
                index to outcome.fold(
                    onSuccess = { TranslationUi(text = it) },
                    onFailure = { TranslationUi(error = it.message?.take(160) ?: "翻译失败") }
                )
                )
            _translatingIndex.value = null
        }
    }

    /** 收起某条消息的翻译（UI 上的「收起」）。 */
    override fun clearTranslation(index: Int) {
        _translations.value = _translations.value - index
    }

    /** W-28：工作区文件路径列表（供 @ 提及建议；只列文本类文件）。 */
    override fun workspacePaths(): List<String> =
        runCatching {
            WorkspaceStore.listTree(app).asSequence()
                .filter { !it.isDir }
                .map { it.path }
                .filter { WorkspacePaths.isTextLikely(it) }
                .take(500)
                .toList()
        }.getOrDefault(emptyList())

    /**
     * W-28：把消息里 `@path` 提到的文件内容拼成上下文块。
     *
     * 预算：单文件 ≤ 8KB、总量 ≤ 24KB（与上下文预算同一量级），
     * 超出的截断并注明——不让一次 @ 把整轮上下文吃满。
     * 读取失败的文件跳过（不因一个文件名写错就阻断发送）。
     */
    private fun resolveMentionBlock(text: String): String {
        val mentioned = MentionLogic.extract(text)
        if (mentioned.isEmpty()) return ""
        val sb = StringBuilder()
        var total = 0
        for (path in mentioned) {
            if (total >= MENTION_TOTAL_LIMIT) break
            val content = WorkspaceStore.read(app, path) ?: continue
            val perFile = content.take(MENTION_PER_FILE_LIMIT)
            val clipped = if (perFile.length < content.length) {
                "$perFile\n…（文件较长，已截断到 ${MENTION_PER_FILE_LIMIT} 字符）"
            } else perFile
            val block = "[被提及的文件：$path]\n$clipped"
            if (total + block.length > MENTION_TOTAL_LIMIT) break
            sb.append(block).append("\n\n")
            total += block.length
        }
        return sb.toString().trim()
    }

    /** 任务模型客户端（标题/翻译等轻量任务）：优先设置里指定的档案，否则跟随主配置。 */
    private fun buildTaskClient(): LLMClient = modelCtl.taskClient()

    /**
     * 首轮对话后的 AI 标题。四条触发规则（信息量 / 不覆盖手改 / 本地不调模型 / 失败静默）
     * 与两种生成路径都在 [ConversationTitler]，那边有 JVM 判据。
     */
    private val titler = ConversationTitler(
        scope = viewModelScope,
        titleOf = { id -> conversationStore.load(id)?.title },
        rename = { id, title -> conversationStore.rename(id, title) },
        onRenamed = { refreshConversations() },
        isLocalProvider = { modelCtl.config.value.providerId == "local-llama" },
        taskClient = { buildTaskClient() },
        log = { AgentLogger.i("Chat", it) }
    )

    private fun maybeGenerateTitle(convId: String, userText: String) = titler.maybe(convId, userText)

    /**
     * W-23：下载技能包 zip（load_skill 的传输层）。
     *
     * 三重限制：只允许 https（由 LoadSkillLogic 先校验）、体积上限 2 MB（流式读取随时中止，
     * 不信任 Content-Length）、请求超时 20 秒。返回字节供安装器做 Zip Slip / 炸弹检查。
     */
    private suspend fun downloadSkillZip(url: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            // R-13：技能包下载并入共享预设（原 10/20s，short 为 10/30s，只放宽）
            val client = LlmHttp.short
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Polaris")
                .get()
                .build()
            client.runCancellable(request) { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("响应体为空")
                if (body.contentLength() > LoadSkillLogic.MAX_ZIP_BYTES) {
                    throw IOException("技能包过大（上限 2 MB）")
                }
                val out = java.io.ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > LoadSkillLogic.MAX_ZIP_BYTES) {
                            throw IOException("技能包超过 2 MB 上限，已中止")
                        }
                        out.write(buf, 0, n)
                    }
                }
                out.toByteArray()
            }
        }.onFailure { if (it is CancellationException) throw it }   // 取消不是「下载失败」
    }

    /**
     * W-17 列表载入。**必须留在类体最末**：Kotlin 按书写顺序执行属性初始化器与 init 块，
     * 而 [refreshWorkflows] 依赖晚于本块才初始化的 [workflowFacade]。放回前面那个 init 块里，
     * 慢设备上 IO 协程会先于属性初始化执行，直接 NPE（2026-11-09 模拟器复现）。
     */
    init {
        // 审批浮层的决策落点。放在类体最末的 init：三个方法都是成员函数，
        // 绑定本身不读任何字段，但和下面两段一起排在这里，避免再开一个新 init 块。
        ApprovalBridge.bind(::approveOnce, ::approveAlways, ::denyApproval)
        viewModelScope.launch(Dispatchers.IO) { runCatching { refreshWorkflows() } }
        // 自动续跑：等冷启动对账出结论再决定（时序理由见 [runStateReady]）。
        // 挂在这一段而不是前面那个 init：这里所有字段都已初始化，读 _activeConversationId /
        // modelReady / configStore 才是安全的。
        viewModelScope.launch {
            val snapshot = runStateReady.await() ?: return@launch
            autoResumeIfPossible(snapshot)
        }
    }
}
