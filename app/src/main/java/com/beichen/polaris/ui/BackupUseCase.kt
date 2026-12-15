package com.beichen.polaris.ui

import android.app.Application
import android.net.Uri
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.BackupArchive
import com.beichen.polaris.core.BackupManifest
import com.beichen.polaris.core.BackupRedaction
import com.beichen.polaris.core.ConfigBackup
import com.beichen.polaris.core.ConfigStore
import com.beichen.polaris.core.ConversationRecord
import com.beichen.polaris.core.ConversationStore
import com.beichen.polaris.core.DraftStore
import com.beichen.polaris.memory.MemoryItem
import com.beichen.polaris.memory.MemoryStore
import com.beichen.polaris.core.PromptItem
import com.beichen.polaris.core.PromptStore
import com.beichen.polaris.core.llm.KeyPoolStore
import com.beichen.polaris.backup.AutoBackupSource
import com.beichen.polaris.core.agent.DoneNote
import com.beichen.polaris.core.effects.DependencyRule
import com.beichen.polaris.effects.DependencyStore
import com.beichen.polaris.core.backup.AutoBackup
import com.beichen.polaris.core.pit.Pit
import com.beichen.polaris.core.pit.PitPortability
import com.beichen.polaris.core.settings.PreferencePortability
import com.beichen.polaris.pit.DoneLibraryStore
import com.beichen.polaris.pit.PitStore
import com.beichen.polaris.core.net.BoundedBody
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 备份/恢复的 UI 状态机（设置页「备份与恢复」消费）。
 *
 * [Done]/[Failed] 是一次性事件语义：UI 展示后调 [BackupUseCase.consume] 复位，
 * 避免旋转屏幕/重入页面时旧 toast 复读。
 */
sealed interface BackupUiState {
    data object Idle : BackupUiState

    /** @param exporting true=导出中 false=恢复中。 */
    data class Working(val exporting: Boolean) : BackupUiState
    data class Done(val message: String) : BackupUiState
    data class Failed(val reason: String) : BackupUiState
}

/**
 * 全局备份 / 恢复（ZIP：manifest + conversations + memories + prompts + config + key pool）。
 *
 * ## 为什么独立成类
 *
 * 它只做一件事：在「六个 store 的快照」与「用户选的 SAF 文件」之间搬字节，然后把
 * 结果报成四态。原先这三百行长在 ViewModel 里，和生成、会话、技能市场挤在一起，
 * 而它读写的每一个 store 都已经是独立对象——没有一处需要 ViewModel 的私有状态，
 * 只有一个「恢复完通知 UI 重载」的回调。
 *
 * ## 两条不可退让的约束
 *
 * ① **导出不含 GitHub PAT**（W-47）：备份件常被存到网盘/微信，明文 token 外流等于送出
 *   仓库读写权；owner/repo/workflow 不带凭据也能省掉重填。
 * ② **恢复是破坏性的**：调用方必须先二次确认；本类内部还有 [BackupArchive.read] 的
 *   信封校验，坏包在触碰任何生产数据之前就被拒。
 * ③ **导出不含 API Key**（审计 F6，2026-11-10）：与①同一个理由——包会被存到网盘、
 *   发微信。做法见 [BackupRedaction]：档案 Key、敏感自定义头、媒体 Key、备用 Key 池
 *   一律清空，恢复时按 id 沿用本机已填的值。代价是跨设备恢复要重填 Key，
 *   导出结果文案会明确告知这一点。
 */
internal class BackupUseCase(
    private val app: Application,
    private val scope: CoroutineScope,
    private val conversations: ConversationStore,
    private val memories: MemoryStore,
    private val prompts: PromptStore,
    private val config: ConfigStore,
    private val keyPool: KeyPoolStore,
    private val drafts: DraftStore,
    /** 恢复成功后的 UI 重载（会话列表 / 当前会话 / 记忆 / 档案流 / 提示词）。 */
    private val onRestored: (List<PromptItem>) -> Unit,
) {

    private val _state = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    /** 与 store 落盘同配置：ignoreUnknownKeys 容忍跨版本字段增减（老备份件缺新成员）。 */
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 自动备份（§11.21.8 ①）要的两样东西在这里装上：整包与数据指纹。
     *
     * 为什么由这里提供而不是让 Runner 自己拼：**备份内容只能有一处定义**。Runner 再拼一份，
     * 某天加个新成员只加在一处，就会出现「自动备份恢复出来少东西」——用户不会对比两个包，
     * 他只在换机那天发现少了一样。指纹也一样：判定「有没有改动」用的尺度必须与
     * 「打包用的快照」同源，否则会出现「判成改了、打出来却一样」的空转。
     *
     * ViewModel 重建会覆盖这两个 lambda，旧实例随之可回收（lambda 是唯一的强引用）。
     */
    init {
        AutoBackupSource.compose = { composeBytes().bytes }
        AutoBackupSource.stamp = {
            val convs = conversations.snapshot()
            AutoBackup.stamp(
                conversations = convs.size,
                newestUpdateSum = convs.sumOf { it.updatedAt },
                memories = memories.snapshot().size,
                prompts = prompts.list().size,
                pits = PitStore.of(app.filesDir).snapshot().size,
                criteria = DoneLibraryStore.of(app.filesDir).snapshot().size,
                dependencies = DependencyStore.of(app.filesDir).rules().size,
            )
        }
    }

    fun consume() {
        _state.value = BackupUiState.Idle
    }

    /**
     * 导出到用户选定的 SAF 位置。
     *
     * 组装逻辑在 [BackupArchive]（纯函数）；本类只负责取快照与写流。IO 全在
     * Dispatchers.IO，快照读取是内存操作（synchronized 内 map），不阻塞主线程。
     */
    fun exportTo(uri: Uri) {
        _state.value = BackupUiState.Working(exporting = true)
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val composed = composeBytes()
                val out = app.contentResolver.openOutputStream(uri)
                    ?: error("无法写入所选位置（可能已被移除）")
                out.use { it.write(composed.bytes) }
                composed.receipt
            }
            _state.value = result.fold(
                onSuccess = { BackupUiState.Done(it) },
                onFailure = { BackupUiState.Failed(it.message ?: "导出失败") }
            )
        }
    }

    /** 组装结果：字节 + 一句回执。自动备份只用字节，手动导出还要回执。 */
    internal data class Composed(val bytes: ByteArray, val receipt: String)

    /**
     * 组装一份完整备份。
     *
     * **手动导出与自动备份必须走同一处**。两处各写一遍，某天加了新成员（比如判据库）
     * 只加在一处，就会出现「自动备份恢复出来的少了东西」——而用户不会同时对比两个包，
     * 他只会在换机那天发现少了一样，却不知道是哪个环节丢的。所以备份内容只有这一个定义。
     */
    internal fun composeBytes(): Composed {
        val convs = conversations.snapshot()
        val mems = memories.snapshot()
        // §11.21.8：坑图跟着走，但只带能跨设备成立的条目——坐标锚点
        // 换块屏幕就指到别处，带过去比不带更坏（见 PitPortability 类注释）
        val carried = PitPortability.portable(
            PitStore.of(app.filesDir).snapshot(),
            System.currentTimeMillis()
        )
        // hotfix28：提示词库快照（导出/恢复对称；内置项随 mergeWithBuiltins 补种）
        val promptItems = prompts.list()
        val gh = config.loadGithubConfig()
        val backup = ConfigBackup(
            // 审计 F6：密钥不进备份包，与 W-47 的 PAT 同一个理由（见类注释①②）
            profilesJson = BackupRedaction.redactProfiles(json.encodeToString(config.loadProfiles())),
            activeProfileId = config.loadActiveId(),
            favoriteModels = config.loadFavoriteModels(),
            mediaKeys = BackupRedaction.redactMediaKeys(config.loadAllMediaKeys()),
            githubOwner = gh?.owner,
            githubRepo = gh?.repo,
            // W-47：**不把 PAT 写进备份包**，理由见类注释①
            githubPat = null,
            githubWorkflow = gh?.workflow
        )
        // §11.21.8 ①：偏好跟着走。只带与设备无关的取向——背景图是 SAF 授权、
        // SSH 是「这台机器怎么连」，换台机器都不成立（见 PreferencePortability 类注释）。
        // 档位读**原始字符串**，空串（从没设过）必须落成 null：写空串进包，
        // 恢复侧 normalize("") 会退成 STANDARD，等于替用户「明确选了一次智能审核」。
        // §11.21.8 ①：判据库跟着走。它存的是一句句「做完的样子」，没有坐标、
        // 没有路径，跨设备天然成立；入库前已经抹掉订单号一类的变量（见 DoneLibrary）。
        val doneNotes = DoneLibraryStore.of(app.filesDir).snapshot()
        // §11.21.4 ④：用户自己写的语义依赖规则跟着走（没有坐标、没有路径，跨设备成立；
        // 恢复侧是合并，不是覆盖——理由见 DependencyRules.merge）。
        val depRules = DependencyStore.of(app.filesDir).rules()
        val prefs = PreferencePortability.Carried(
            planMode = config.isPlanModeEnabled(),
            completionNotify = config.isCompletionNotifyEnabled(),
            autoResume = config.isAutoResumeEnabled(),
            approvalTier = config.approvalTier().ifBlank { null }
        )
        val manifest = BackupManifest(
            version = BackupArchive.VERSION,
            createdAt = System.currentTimeMillis(),
            conversationCount = convs.size,
            memoryCount = mems.size,
            hasConfig = true,
            // hotfix28：提示词库挂挡（真机反馈漏备份项）
            promptCount = promptItems.size,
            hasPrompts = true,
            // §11.21.8：坑图（导出侧已剔除坐标类，条数是剔除后的）
            pitCount = carried.items.size,
            hasPits = true,
            // §11.21.8 ①：偏好（成员里可能一项都没记，那也是合法的「从没设过」）
            hasPreferences = true,
            // §11.21.8 ①：判据库（恢复侧是合并，不是覆盖）
            criteriaCount = doneNotes.size,
            hasCriteria = true,
            // §11.21.4 ④：动作后果的自定义规则（恢复侧是合并）
            dependencyCount = depRules.size,
            hasDependencies = true
        )
        val bytes = BackupArchive.create(
            manifest,
            json.encodeToString(convs),
            json.encodeToString(mems),
            json.encodeToString(backup),
            json.encodeToString(promptItems),
            // W-26：备用 Key 池一并备份（槽位与名字保留，Key 脱敏）
            BackupRedaction.redactKeyPool(keyPool.exportAll()),
            // §11.21.8：坑图（已剔除坐标类；恢复侧是合并，不是覆盖）
            json.encodeToString(carried.items),
            // §11.21.8 ①：偏好（逐项恢复，包里没记的项不动）
            json.encodeToString(prefs),
            // §11.21.8 ①：判据库（合并：同任务类次数相加，判据跟新的一边）
            json.encodeToString(doneNotes),
            // §11.21.4 ④：动作后果的自定义规则（恢复侧合并：本机动作词优先）
            json.encodeToString(depRules)
        )
        val receipt = "已导出 ${convs.size} 个会话、${mems.size} 条记忆、${promptItems.size} 条提示词" +
            // 一条坑都没有时不提这一项：新装用户看到「0 条踩坑记录」只会以为出了错。
            (if (carried.items.isNotEmpty() || carried.dropped > 0) {
                "、${carried.items.size} 条踩坑记录" +
                    // 被剔除的条数要说出来：用户看到「23 条」而页面上有 30 条，
                    // 不解释就成了「导出漏了」。理由（坐标只在本机成立）放在文档里。
                    (if (carried.dropped > 0) "（${carried.dropped} 条只在本机成立，没带走）" else "")
            } else "") +
            // §11.21.8 ①：把**不带的东西**也说出来。用户换机恢复后找不到背景图、
            // SSH 连不上，第一反应是「备份坏了」；一句「属于这台设备」把「坏了」
            // 变成「本来就不带」。反面教材是 W-47 之前那句与实现相反的文案。
            // §11.21.8 ①：一条判据都没有时不提这一项（与坑图同一条：0 条看着像出错）。
            (if (doneNotes.isNotEmpty()) "、${doneNotes.size} 类任务的判据" else "") +
            // §11.21.4 ④：一条自定义规则都没有时不提（与坑图 / 判据库同一条：0 条像出错）。
            (if (depRules.isNotEmpty()) "、${depRules.size} 条自定义动作后果" else "") +
            "（API Key 不随备份导出，恢复后需重新填写；${PreferencePortability.EXCLUDED_NOTE}）"
        return Composed(bytes, receipt)
    }


    /**
     * 从备份文件恢复（**破坏性**：覆盖全部会话/记忆/模型配置）。
     *
     * 顺序：坏包拒绝 → store 重灌（内存+落盘）→ UI 状态重载 → Done。任一步抛异常 →
     * Failed，此时数据可能已部分重灌，但 store 自身是原子的（replaceAll 内 synchronized），
     * 不会留下半截 JSON。
     */
    fun restoreFrom(uri: Uri) {
        _state.value = BackupUiState.Working(exporting = false)
        scope.launch(Dispatchers.IO) {
            // 审计 F30：修前是 `openInputStream(uri)?.use { it.readBytes() }`——整份进堆，
            // 之后才交给 BackupArchive 解析。BackupArchive 内部的 64MB 上限做得很好，
            // 但它守的是「解压后」，而这里在它之前就已经把文件整个读完了。
            // 恢复备份时用户从文件管理器选错一个几百 MB 的视频，进程当场被打挂。
            // 改法：读的过程就限长，超限直接拒绝，压根不给 OOM 机会。
            val bytes = runCatching {
                app.contentResolver.openInputStream(uri)?.use {
                    BoundedBody.readBytes(it, BoundedBody.MAX_BULK_BYTES)
                }
            }.getOrNull() ?: run {
                _state.value = BackupUiState.Failed(
                    "无法读取所选文件，或文件超过 ${BoundedBody.MAX_BULK_BYTES / 1024 / 1024} MB（不是备份文件？）"
                )
                return@launch
            }
            when (val read = BackupArchive.read(bytes)) {
                is BackupArchive.ReadResult.Invalid ->
                    _state.value = BackupUiState.Failed(read.reason)

                is BackupArchive.ReadResult.Ok -> {
                    val result = runCatching {
                        val convs = json.decodeFromString<List<ConversationRecord>>(read.conversationsJson)
                        val mems = json.decodeFromString<List<MemoryItem>>(read.memoriesJson)
                        conversations.replaceAll(convs)
                        memories.restoreAll(mems)
                        // 功能五（P1-8）：草稿不随备份走——旧会话 id 与新数据对不上，
                        // 留着会让陌生草稿复活在恢复后的会话里，直接清
                        drafts.clear()
                        read.configJson?.let { cfgText ->
                            runCatching { json.decodeFromString<ConfigBackup>(cfgText) }
                                .getOrNull()?.let { config.restoreFrom(it) }
                        }
                        // W-26：老备份件没有 Key 池成员 → 保持现状。
                        // F6：新备份里 Key 是空的，按槽位 id 沿用本机已填的，避免恢复一次全丢。
                        read.keyPoolJson?.let { poolText ->
                            val merged = BackupRedaction.mergeKeyPool(poolText, keyPool.exportAll())
                            val n = keyPool.importAll(merged)
                            if (n > 0) AgentLogger.i("Backup", "已恢复 $n 个档案的备用 Key 池")
                        }
                        // hotfix28：老备份件没有提示词成员 → 跳过，不动现有提示词
                        read.promptsJson?.let { promptText ->
                            runCatching { json.decodeFromString<List<PromptItem>>(promptText) }
                                .getOrNull()?.let { prompts.restoreAll(it) }
                        }
                        // §11.21.8：坑图**合并**不是覆盖——两台机器各自攒的经验，
                        // 覆盖会把本机这份抹掉（与会话/记忆的语义不同，理由见 PitPortability）。
                        read.pitsJson?.let { pitText ->
                            runCatching { json.decodeFromString<List<Pit>>(pitText) }
                                .getOrNull()?.let { incoming ->
                                    val m = PitStore.of(app.filesDir).mergeAll(incoming)
                                    AgentLogger.i(
                                        "Backup",
                                        "坑图合并：新增 ${m.added} / 次数相加 ${m.combined} / " +
                                            "保留本机 ${m.keptLocal} / 超限淘汰 ${m.dropped}"
                                    )
                                }
                        }
                        // §11.21.8 ①：判据库**合并**。与坑图同一条语义——两台机器各自学会的
                        // 「这类事做完长什么样」是经验，覆盖会把本机这份抹掉。
                        read.criteriaJson?.let { noteText ->
                            runCatching { json.decodeFromString<List<DoneNote>>(noteText) }
                                .getOrNull()?.let { incoming ->
                                    val n = DoneLibraryStore.of(app.filesDir).mergeAll(incoming).size
                                    AgentLogger.i("Backup", "判据库合并：现在 ${n} 类任务")
                                }
                        }
                        // §11.21.8 ①：偏好逐项落。包里没记的项保持本机（null 不是 false）；
                        // 审批档位只往严的方向——把「完全放权」从别的机器带过来，等于在新机上
                        // 少问很多次，而用户此刻的注意力在「把数据搬回来」。放宽不报错、不弹窗，
                        // 只是以后少问一句，所以这条必须拦在代码里，而不是写在文档里。
                        var prefNote: String? = null
                        read.preferencesJson?.let { prefText ->
                            runCatching {
                                json.decodeFromString<PreferencePortability.Carried>(prefText)
                            }.getOrNull()?.let { incoming ->
                                val r = PreferencePortability.resume(
                                    incoming,
                                    PreferencePortability.Local(
                                        planMode = config.isPlanModeEnabled(),
                                        completionNotify = config.isCompletionNotifyEnabled(),
                                        autoResume = config.isAutoResumeEnabled(),
                                        approvalTier = config.approvalTier()
                                    )
                                )
                                r.planMode?.let { config.setPlanModeEnabled(it) }
                                r.completionNotify?.let { config.setCompletionNotifyEnabled(it) }
                                r.autoResume?.let { config.setAutoResumeEnabled(it) }
                                r.approvalTier?.let { config.setApprovalTier(it) }
                                prefNote = r.note()
                            }
                        }
                        // §11.21.4 ④：自定义动作后果**合并**（本机已有的动作词保留，包里多出来的补进来）。
                        read.dependenciesJson?.let { depText ->
                            runCatching { json.decodeFromString<List<DependencyRule>>(depText) }
                                .getOrNull()?.let { incoming ->
                                    val added = DependencyStore.of(app.filesDir).mergeAll(incoming)
                                    AgentLogger.i(
                                        "Backup",
                                        "动作后果规则合并：新增 $added / 库里现在 ${DependencyStore.of(app.filesDir).rules().size} 条"
                                    )
                                }
                        }
                        // UI 重载（StateFlow.value 可跨线程设；loadConversation 内部同步）
                        onRestored(prompts.list())
                        "已恢复 ${convs.size} 个会话、${mems.size} 条记忆" +
                            (if (read.manifest.hasPrompts) "、${read.manifest.promptCount} 条提示词" else "") +
                            // 「已合并」三个字不能省：用户以为是覆盖，看到本机原有的坑还在
                            // 会当成「恢复没生效」。
                            (if (read.manifest.hasPits && read.manifest.pitCount > 0)
                                "、${read.manifest.pitCount} 条踩坑记录（已合并）" else "") +
                            // 「已合并」同样不能省：用户以为覆盖，看到本机原有的记录还在会当成没生效。
                            (if (read.manifest.hasCriteria && read.manifest.criteriaCount > 0)
                                "、${read.manifest.criteriaCount} 类任务的判据（已合并）" else "") +
                            // §11.21.4 ④：「已合并」同样不能省（本机原有规则还在，用户看到数不对会以为没生效）。
                            (if (read.manifest.hasDependencies && read.manifest.dependencyCount > 0)
                                "、${read.manifest.dependencyCount} 条动作后果（已合并）" else "") +
                            // §11.21.8 ①：「没做什么、为什么」也要说——少这一句，用户在新机上
                            // 看到档位没变，会以为恢复失败。
                            (if (prefNote != null) "、$prefNote" else "")
                    }
                    _state.value = result.fold(
                        onSuccess = { BackupUiState.Done(it) },
                        onFailure = { BackupUiState.Failed(it.message ?: "恢复失败") }
                    )
                }
            }
        }
    }
}
