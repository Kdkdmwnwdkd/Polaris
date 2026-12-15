package com.beichen.polaris.core

import com.beichen.polaris.core.io.AtomicJsonFile
import com.beichen.polaris.core.lifecycle.AppBackgroundHooks
import com.beichen.polaris.core.telemetry.StoreWriteTrace
import com.beichen.polaris.core.llm.objOrNull
import com.beichen.polaris.core.UiItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 功能三：聊天记录（用户真机录屏反馈：「人家都有聊天记录对话记录，你这都没有，做好一点行吗」）。
 *
 * 持久化形态学 MemoryStore（app/src/main/java/com/beichen/polaris/memory/MemoryStore.kt，
 * 先读它学原子写模式）：
 *  - 原子写统一走 AtomicJsonFile（tmp → fsync → .bak → rename），`synchronized(lock)` 护 items；
 *  - 落盘走单线程执行器**异步串行 + 400ms 去抖**——工具事件（开始/结束）每次都追加消息，
 *    主线程同步写盘会 jank；串行执行器 FIFO 保序、不交叉。
 *
 * R-10 分片：主文件 conversations.json 只存 id 清单（[ConversationIndex]），
 * 每个会话单独落在 `conversations.d/<id>.json`（[ConversationShard]，只存 turn 真源）。
 * 追加一条消息只重写那**一个**分片，不再序列化全库、不再整库复制 .bak、不再
 * `messages`/`turns` 双写；旧整库文件在首次加载时一次性迁移（原文件由 .bak 兜住）。
 *
 * 跨包引用说明（UiItem 下沉在 core）：UiItem ↔ MsgRecord 映射与存储同文件，
 * 避免 VM 里散落「内存格式 / 存储格式 / 历史格式」三家转换；core 不反向依赖 ui 的其他东西。
 */

/**
 * role 常量：字符串散落各处必然拼写漂移，收成文件级常量。
 * `internal`（而非 `private`）：[ConversationBranch]（同包另一文件）迁移/展开时也复用同一常量，
 * 避免两处各写一份 "user"/"assistant" 字符串漂移。
 */
internal const val ROLE_USER = "user"
internal const val ROLE_ASSISTANT = "assistant"
internal const val ROLE_TOOL = "tool"

/**
 * R-06：给「没跑完就被中断」的工具卡补的结果文案（唯一一处，UI 与落盘共用）。
 *
 * 措辞刻意不写「失败」：用户点停止时工具可能已经生效（写文件、发请求），
 * 说「失败」会让人以为没发生，说「已完成」更糟。只陈述可确认的事实——没有拿到结果。
 */
const val TOOL_INTERRUPTED_NOTE = "⏹ 该调用未完成：运行被中断，未取得真实结果（写操作可能已生效）。"

/** 新对话默认标题：首条 user 消息到达时按内容前 [TITLE_CHARS] 字自动命名。 */
private const val DEFAULT_TITLE = "新对话"

/**
 * 正文 / 思考的落盘上限。
 *
 * **2026-11-27 从 4000 抬到 40000。** 4000 是当年为了「会话文件不能无限长」随手定的，
 * 落到真实使用上是一条硬墙：一份方案、一段代码、一篇长回答，四千字刚开头就没了；
 * 更糟的是**读回来的残文还会被当作上下文发给下一轮**，模型于是接着半句话往下写，
 * 越跑越偏。用户的原话是「有些问题就要 4000 字，这种对用的人不太好」。
 *
 * 40000 字符（约 1.5 万汉字）能覆盖绝大多数单条回答；再长的分成多轮本来也更合理。
 * 截断仍然是必要的：`ui_tree` 转储、大文件读取这类结果可达数十 KB。
 */
private const val MAX_TEXT_CHARS = 40_000

/**
 * 单次工具结果的落盘上限，比正文收紧一半——工具结果长得快、信息密度低。
 *
 * 超限时**保留头尾**（见 [clipTool]）：开头是命令与上下文，结尾是结论和报错，
 * 真正会被一眼用上的两段都在；只切尾部等于把「测试通过没通过」删掉。
 */
private const val MAX_TOOL_CHARS = 20_000

/** 工具结果超限时，头部保留的字符数；其余额度留给尾部。 */
private const val TOOL_HEAD_CHARS = 8_000

/**
 * 落盘时被丢弃的字符数（0 = 完整）。
 *
 * 与截断成对使用：取了多少、丢了多少必须一起算出来，
 * 否则读盘端只看到「短」，分不清「本来就短」和「被截短」。
 *
 * 调用方一律写成 `truncatedChars + droppedText(...)`：从磁盘读回的 [UiItem] 已经带着
 * 上一次的丢弃量，若直接覆盖成 0，一次「读回 → 重写」就会把标记抹掉。
 */
private fun droppedText(text: String): Int = (text.length - MAX_TEXT_CHARS).coerceAtLeast(0)

private fun droppedTool(text: String): Int = (text.length - MAX_TOOL_CHARS).coerceAtLeast(0)

/**
 * 正文截断：只取头部。
 *
 * 正文的结尾是「结论」而不是「遗漏」，所以不保留尾部——保留尾部会让一段回答
 * 变成「开头 + 结尾」的缝合体，读起来是断的。要完整就提高上限（[MAX_TEXT_CHARS]），
 * 不要在一条消息里做拼接。
 */
private fun clipText(text: String, max: Int = MAX_TEXT_CHARS): String =
    if (text.length <= max) text else text.substring(0, safeEnd(text, max))

/** 工具结果截断：头 + 尾，中间用一行可见的省略标记说明丢了多少。 */
private fun clipTool(text: String): String {
    if (text.length <= MAX_TOOL_CHARS) return text
    val head = text.substring(0, safeEnd(text, TOOL_HEAD_CHARS))
    val tailStart = MAX_TOOL_CHARS - head.length
    val tail = text.substring(safeStart(text, text.length - tailStart))
    val dropped = text.length - head.length - tail.length
    // 标记里带一句「怎么拿全」：Cline 的裁剪提示会写 "Refine the command"，
    // 模型读到这句会主动缩小范围重跑，而不是拿半截结果硬往下编。
    return "$head\n…〔中间省略 $dropped 字符；需要完整内容请缩小范围重跑〕…\n$tail"
}

/**
 * 切点不能落在代理对中间（2026-11-27）。
 *
 * `take(n)` / `substring` 按 UTF-16 code unit 切，而 emoji、扩展区汉字、数学字母
 * 占两个 unit。切在中间会留下一个孤立代理，落盘后编码成 U+FFFD——用户看到的是
 * 回答末尾一个「�」。
 *
 * Cline 在 2026-09 修的是同一件事（cline#14563）：所有预算裁切都回退到 code point 边界。
 * 做法也一样——只在会切坏时退一格，绝不改变预算语义。
 */
private fun safeEnd(text: String, end: Int): Int {
    var e = end.coerceIn(0, text.length)
    if (e in 1 until text.length && Character.isHighSurrogate(text[e - 1])) e--
    return e
}

private fun safeStart(text: String, start: Int): Int {
    var s = start.coerceIn(0, text.length)
    if (s in 1 until text.length && Character.isLowSurrogate(text[s])) s++
    return s
}

/**
 * 会话摘要（抽屉「最近对话」区直接消费，不加载消息正文——列表要轻）。
 *
 * @param updatedAt 最近一次消息/重命名的时间（列表倒序键）。
 * @param messageCount 消息条数（摘要里展示，用户判断「这个会话聊到哪了」）。
 * @param promptTokens / completionTokens 功能五（P1-5）：本会话累计 token 用量
 *   （对所有轮次的助手变体求和——重新生成产生的废弃变体也真实花过钱，一并计入）。
 */
@Serializable
data class ConversationSummary(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val messageCount: Int,
    /** 功能五（P1-3）：置顶标记——置顶会话恒排在列表最前（对标 RikkaHub pinned_chats）。 */
    val pinned: Boolean = false,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    /** W-28：绑定的项目目录（空 = 工作区根）。 */
    val workspaceDir: String = ""
)

/**
 * 一条落盘消息。
 *
 * @param role user / assistant / tool 三选一（见 [ROLE_USER] 等常量）。
 * @param id user/assistant 用 UUID；tool 用 ToolCall.id（与内存 _messages 的 Hotfix2 去重键一致）。
 * @param toolName / toolArgs 仅 tool 消息有值；arguments 本就是 JSON 字符串，直接存。
 * @param isError 终态是否失败（执行中态落盘时是空结果占位，终态到达后按 id 覆盖）。
 * @param promptTokens / completionTokens 功能五（P1-5）：assistant 消息的 token 用量
 *   （0 = 无数据——服务端没给 usage 或该消息非助手消息；旧文件反序列化自动补 0）。
 */
@Serializable
data class MsgRecord(
    val id: String,
    val role: String,
    val content: String,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val isError: Boolean = false,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    /**
     * 功能五（P1-9）：assistant 消息的推理过程（思维链全文）。
     * 空 = 无思考（旧文件/非推理模型）；与 content 分字段存储，
     * 读回历史时不把自言自语当对话内容发给下一轮。
     */
    val reasoning: String = "",
    /**
     * W-30：消息时间（epoch 毫秒）。0 = 旧数据/未记录——UI 不显示时间行，而不是写个 1970。
     */
    val timeMs: Long = 0,
    /**
     * W-RT7：产生本回答的模型标识（如 deepseek-chat）；空 = 旧数据/未记录。
     * 费用下钻按它归属——没有它，「按模型算钱」就只能整锅算。
     */
    val modelId: String = "",
    /**
     * R-06：该 tool 记录**只有「执行中」的占位，终态还没来**。
     *
     * 为什么要落这个标记，而不是「结果为空就当没跑完」：工具正常返回空输出（静默命令、
     * grep 无匹配）同样是空结果，按空判断会把真终态误改成「已中断」。这个标记是
     * 「这一段写于 ToolStarted、ToolFinished 尚未到达」的唯一证据，取消 / 失败 /
     * 进程被杀三条路径都靠它区分「没跑完」与「跑完了没输出」。
     *
     * 旧文件没有该字段 → false（历史记录按终态看待，与改动前一致）。
     */
    val pending: Boolean = false,
    /**
     * 落盘截断标记（2026-11-18）：正文超过 [MAX_TEXT_CHARS] 时被丢弃的字符数，0 = 完整。
     *
     * 修前只是静默 `take(4000)`：会话内 UI 看全文，重启后读到残文，看起来像「模型话说一半」；
     * 冷启动续跑还会基于断掉的上下文继续推理。有了这个数，读盘路径能明确告诉用户
     * 「已截断，原文 N 字符」，而不是让人自己猜。
     *
     * 旧文件没有该字段 → 0（未截断，与改动前一致）。
     */
    val truncatedChars: Int = 0,
    /**
     * 界面合成标记（2026-11-23）：这条 assistant 记录是 App 自己写的提示
     * （停止提示 / 空回答兜底 / 失败说明），不是模型的输出。
     *
     * 落盘的目的是让用户回看时知道「这一轮发生了什么」；但 [com.beichen.polaris.core.agent.PriorTurnMapping]
     * 构造模型上下文时必须把它当**没有回答**——否则模型会把这些系统文案当成自己说过的话去模仿。
     * 真机事故：两条「已停止」进了历史，模型随后对任何 shell 命令都回「已停止」。
     *
     * 旧文件没有该字段 → false（历史记录按模型输出看待，与改动前一致）。
     */
    val synthetic: Boolean = false,
    /**
     * 气泡附带的动作 id（[UiAction]，§11.21.7 停止气泡的「去自动备份」）。
     * 空 = 没有动作（旧文件 / 模型回答）。
     */
    val action: String = "",
    /**
     * 用户消息附带的图片（data URL，**已缩到气泡尺寸**）。
     *
     * 为什么存缩略图而不是原图：一张相机原图 base64 后在 1~3MB，8 张就顶得上一整部小说，
     * 而这个字段的唯一用途是让用户回看时确认「我发的是这张」。气泡里只有 56dp，
     * 缩略图足够；原图在发送那一刻已经见过模型，不需要为回看再存一份。
     *
     * 旧文件没有该字段 → 空列表（历史消息按纯文本显示，与改动前一致）。
     */
    val images: List<String> = emptyList(),
    /** 用户消息附带的文件名（正文已拼进 content 前缀，这里只留名字用于回看）。 */
    val fileNames: List<String> = emptyList()
)

/**
 * 一个完整会话（含全部消息）。
 *
 * ## 双字段 = 向后兼容 + 分支能力（Phase 2 DoD②）
 * @param messages 平坦消息历史（**旧格式字段，保持不变**）：线性渲染与「未分叉会话」的权威来源。
 *   新版仍写它（值 = [turns] 的 [ConversationBranch.flatten]），故**旧版本 App 读新文件**时不认识
 *   `turns` 也能照常显示（ignoreUnknownKeys），新旧双向兼容。
 * @param turns 轮次变体结构（**新增字段，默认空**）：重新生成/左右切换的真源。旧文件缺此字段时
 *   `load()` 用 [ConversationBranch.fromMessages] 从 [messages] 迁移补齐（变体数=1、游标=0，历史不丢）。
 */
@Serializable
data class ConversationRecord(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<MsgRecord> = emptyList(),
    val turns: List<TurnRecord> = emptyList(),
    /**
     * 功能五（P1-3）：置顶标记（默认 false，旧文件反序列化自动补齐）。
     * 置顶只影响排序，不改变任何消息语义——取消置顶即回到按时间排序。
     */
    val pinned: Boolean = false,
    /**
     * W-28：本会话绑定的项目目录（工作区内的相对路径；空 = 工作区根）。
     * 绑定时会把该目录下的 AGENTS.md / README.md 作为项目规则注入系统提示。
     */
    val workspaceDir: String = ""
)

/**
 * UiItem → MsgRecord（写入侧映射）。
 *
 * tool 消息的 images（data URL）不落盘：截图动辄数百 KB，存进去文件会失控；
 * 重进会话时工具卡无图但结果文字还在——可接受的取舍（录屏反馈要的是「有记录」）。
 */
/**
 * 3.5 拆模块：从 internal 放宽为 public。
 *
 * internal 是**模块级**可见性，`:core` 独立成模块后 app 侧（ChatViewModel /
 * ConversationProjection）就看不见了。这两个映射函数是宿主写会话与渲染会话的必经之路，
 * 属于模块对外的稳定契约，放宽是结构变化带来的必要调整，不是封装被破坏。
 */
fun UiItem.toMsgRecord(): MsgRecord = when (this) {
    is UiItem.User -> MsgRecord(
        id = UUID.randomUUID().toString(),
        role = ROLE_USER,
        content = clipText(text),
        timeMs = timeMs,
        // 气泡里那几张图与文件名随消息落盘（存的是缩略图，见 MsgRecord.images）
        images = images,
        fileNames = fileNames,
        truncatedChars = truncatedChars + droppedText(text)
    )

    is UiItem.Assistant -> MsgRecord(
        id = UUID.randomUUID().toString(),
        role = ROLE_ASSISTANT,
        content = clipText(text),
        // 功能五（P1-5）：token 用量随气泡落盘（无 usage 存 0，读时按 0 还原为 null）
        promptTokens = usage?.promptTokens ?: 0L,
        completionTokens = usage?.completionTokens ?: 0L,
        // 功能五（P1-9）：推理过程随气泡落盘（截断纪律同正文）
        reasoning = clipText(reasoning.orEmpty()),
        timeMs = timeMs,
        // W-RT7：模型归属随气泡落盘（费用下钻的依据）
        modelId = modelId,
        // 正文与推理过程各自独立截断，丢弃量必须**都**计入：只看正文的话，
        // 「正文很短 + 思维链超长」的历史消息会显示「完整」，而推理过程已经被砍掉一半。
        truncatedChars = truncatedChars +
            droppedText(text) + droppedText(reasoning.orEmpty()),
        // 2026-11-23：界面合成文案随记录落盘，读回历史时按它决定「算不算模型的话」
        synthetic = synthetic,
        action = action
    )

    is UiItem.Tool -> MsgRecord(
        // tool 的 id = call.id：appendMessage 据此覆盖「执行中 → 终态」两次写入
        id = call.id,
        role = ROLE_TOOL,
        content = clipTool(result),
        toolName = call.name,
        // arguments 是 JsonObject，toString() 即标准 JSON 文本，直接存。
        // 超预算时**不能**像正文那样 take()——见 encodeToolArgs 的注释。
        toolArgs = encodeToolArgs(call.arguments),
        isError = isError,
        // R-06：只有「执行中」这一段落 pending=true；终态落盘时一并清掉
        pending = running && !interrupted,
        truncatedChars = truncatedChars + droppedTool(result)
    )
}

/** MsgRecord → UiItem（读取侧映射）。 */
internal fun MsgRecord.toUiItem(): UiItem = when (role) {
    ROLE_TOOL -> UiItem.Tool(
        call = ToolCall(
            id = id,
            name = toolName.orEmpty(),
            arguments = parseToolArgs(toolArgs)
        ),
        result = content,
        isError = isError,
        // R-06：把「落盘时还在执行」还原成执行中。要不要显示成转圈由调用方裁决
        // （[com.beichen.polaris.ui.ConversationProjection.loadOf] 只在「这条会话确实
        // 正在跑」时保留 running，否则翻成「已中断」）——这里只管忠实还原事实。
        running = pending,
        truncatedChars = truncatedChars
    )

    ROLE_USER -> UiItem.User(
        content,
        timeMs = timeMs,
        images = images,
        fileNames = fileNames,
        truncatedChars = truncatedChars
    )

    // 功能五（P1-5）：还原 token 用量；两个计数都 0 = 无数据（旧文件/供应商没给）→ null
    ROLE_ASSISTANT -> UiItem.Assistant(
        content,
        usage = if (promptTokens > 0 || completionTokens > 0) {
            TokenUsage(promptTokens, completionTokens)
        } else {
            null
        },
        // 功能五（P1-9）：还原推理过程（空白 = 无思考，UI 不渲染折叠块）
        reasoning = reasoning.takeIf { it.isNotBlank() },
        timeMs = timeMs,
        // W-RT7：还原模型归属（空 = 旧数据，下钻里归到「未知模型」）
        modelId = modelId,
        truncatedChars = truncatedChars,
        // 2026-11-23：还原「这是界面造的提示」——读回后仍要能把它挡在模型上下文之外
        synthetic = synthetic,
        action = action
    )
    // 未知 role 兜底按 assistant 渲染：宁可显示不错丢（历史数据兼容）
    else -> UiItem.Assistant(content)
}

/** List<MsgRecord> → List<UiItem>（VM 载入会话用）。 */
internal fun List<MsgRecord>.toUiItems(): List<UiItem> = map { it.toUiItem() }

/**
 * ConversationRecord → List<UiItem>（**基于 [ConversationRecord.turns] 渲染**，Phase 2 DoD②）。
 *
 * 为什么不再用 `messages.toUiItems()`：变体切换后 UI 必须体现「当前选中变体」，而
 * `messages` 只是 flatten 缓存；逐轮渲染 [TurnRecord] 才能给助手气泡带上
 * `variantIndex / variantCount / turnIndex` 元数据，供切换器 `← 2/3 →` 消费。
 *
 * 单轮顺序：`user → trace（工具卡等）→ 选中变体`，与 [ConversationBranch.flatten] 一致。
 * trace 里的消息按 [MsgRecord.toUiItem] 还原（工具卡元数据默认，不参与切换）。
 */
fun ConversationRecord.toUiItems(): List<UiItem> = buildList {
    turns.forEachIndexed { turnIndex, turn ->
        add(
            UiItem.User(
                turn.user.content,
                turnIndex,
                timeMs = turn.user.timeMs,
                // 逐轮渲染是切会话/变体切换后的**主路径**：漏了这两行，结果是
                // 「发完能看到图，切走再回来就没了」——比一开始就不显示更难查。
                images = turn.user.images,
                fileNames = turn.user.fileNames,
                truncatedChars = turn.user.truncatedChars
            )
        )
        turn.trace.forEach { add(it.toUiItem()) }
        val sel = turn.variants.getOrNull(turn.selectedIndex)
        if (sel != null) {
            add(
                UiItem.Assistant(
                    sel.content,
                    variantIndex = turn.selectedIndex,
                    variantCount = turn.variants.size,
                    turnIndex = turnIndex,
                    // 功能五（P1-5）：选中变体的 token 用量一起还原（无数据 → null）
                    usage = if (sel.promptTokens > 0 || sel.completionTokens > 0) {
                        TokenUsage(sel.promptTokens, sel.completionTokens)
                    } else {
                        null
                    },
                    // 功能五（P1-9）：选中变体的推理过程一起还原（空白 → null）
                    reasoning = sel.reasoning.takeIf { it.isNotBlank() },
                    timeMs = sel.timeMs,
                    // W-RT7：选中变体的模型归属一起还原
                    modelId = sel.modelId,
                    // 2026-11-18：变体正文被截断时，读盘端同样要能看出来
                    truncatedChars = sel.truncatedChars,
                    // 2026-11-23：界面合成文案在渲染路径上也要保住标记
                    synthetic = sel.synthetic,
                    action = sel.action
                )
            )
        }
    }
}

/**
 * toolArgs 落盘编码。
 *
 * 2026-11-27 真机，十次闪退的根因就在这里。
 *
 * 修前与正文共用一条截断：`call.arguments.toString().take(4000)`。
 * 正文是纯文本，切一半只是显示不全；参数是**结构化 JSON**，切一半就是非法 JSON。
 * 真机上的那条被切在 `<rect x="322" y="215"` 中间——一次生图/绘图工具的入参里
 * 带了几十字节的 SVG，超过 4000 就断在那儿。落盘后下次启动：
 *
 *   ConversationProjection.<init> → loadOf → toUiItems → toUiItem → parseToolArgs
 *     → Json.parseToJsonElement → JsonDecodingException: Unexpected EOF at path: $
 *   → ChatViewModel.<init> 抛 → 「Cannot create an instance of ChatViewModel」→ 闪退
 *
 * 一条消息就这么把整个应用锁在门外，而且**每次启动都复现**（坏数据一直在盘上）。
 *
 * 超预算时改存一个**合法**的占位对象：告诉读的人「省了多少、有哪些字段」，
 * 而不是留半截让解析器去猜。断言在 run-conversation-toolargs-verification.sh。
 */
private fun encodeToolArgs(args: JsonObject): String {
    val raw = args.toString()
    if (raw.length <= MAX_TOOL_CHARS) return raw
    return buildJsonObject {
        put("__note", JsonPrimitive("参数过长，已省略（原文 ${raw.length} 字符）"))
        put("__chars", JsonPrimitive(raw.length))
        put("__keys", JsonPrimitive(args.keys.joinToString(",")))
    }.toString()
}

/**
 * 解析落盘的 toolArgs；损坏/为空时退回空 object（工具卡入参块显示空白而非崩溃）。
 *
 * 三道门，缺一道就是线上逃逸：
 *  ① 空值；
 *  ② **解析本身失败**——1.911 及更早写下的截断参数就落在这里（见 [encodeToolArgs]）。
 *     原来没有这道：`Json.parseToJsonElement` 直接抛 JsonDecodingException。
 *  ③ 解析成功但不是对象（历史脏数据 / 手工编辑）——W-47 加的那次软转换。
 *
 * 注释早就写着「损坏时退回空 object」，但代码只挡了第三道。承诺和实现对不上，
 * 而这一种对不上恰好落在启动路径上——这是本轮最贵的一个教训。
 */
private fun parseToolArgs(raw: String?): JsonObject {
    if (raw.isNullOrBlank()) return JsonObject(emptyMap())
    return runCatching { Json.parseToJsonElement(raw).objOrNull() }
        .getOrNull() ?: JsonObject(emptyMap())
}

/**
 * 聊天记录存储：多会话 + 消息持久化（功能三）。
 *
 * 容量策略：单会话**轮数**封顶 [MAX_TURNS] 轮，超出把最旧一轮挤出工作集——
 * 聊天记录要「有」，但不能让一个超长会话把文件撑到影响读写性能。
 *
 * 注意这里的单位是「轮」不是「条」：一轮里可能有 1 条 user、N 条助手变体、M 条工具轨迹，
 * 所以 200 轮对应的记录数远大于 200。旧名字 `MAX_MESSAGES` 与作用对象不符，容易让人
 * 按「消息条数」估算容量（也因此误判了截断的触发频率）。
 *
 * W-RT9 起「挤出」不再等于「删除」：挤出的轮次一条不少地追加进旁路归档文件
 * （[archivedTurns]，JSONL 一问一件），内存工作集照旧封顶。也就是说
 * **性能上限不变、数据不再丢**——用户翻旧账、导出 Markdown 都能拿到全档。
 * [appendMessage] 仍把挤出的轮数返回给调用方，由界面给一次可见提示：
 * 数据虽然还在，但工作集确实变短了，用户得知道「刚才那几轮去哪了」。
 */
class ConversationStore(file: File) {

    private val file: File = file

    /**
     * R-10：分片目录（`<主文件名去扩展名>.d/`）。一个 `<id>.json` 装一个会话，
     * 主文件退化成 [ConversationIndex]（只存 id 清单，不含任何消息正文）。
     */
    private val shardDir = File(file.parentFile, file.nameWithoutExtension + SHARD_DIR_SUFFIX)

    /**
     * W-RT9：归档目录。同样按主文件名派生（`conversations-archives/`），
     * 不用写死的 "archives"：同一目录下若还有别的 store 实例（备份恢复、测试夹），
     * 写死的名字会让两边的归档互相覆盖。一个会话一个 `<id>.jsonl`，追加式，永不重写。
     */
    private val archiveDir = File(file.parentFile, file.nameWithoutExtension + "-archives")

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /**
     * W-RT9：归档专用 JSON —— **必须紧凑**（单轮压成一行）。
     *
     * 不能用上面那个 [json]：它开了 prettyPrint，一轮会摊成几十行，写进 `.jsonl`
     * 之后再按行读，每一行都是半截 JSON，逐行解析全部失败、坏行被安静跳过——
     * 写进去了却永远读不回来，比不归档更糟（用户以为历史还在，导出却是空的）。
     * 归档文件是给程序读的，没有可读性诉求，紧凑才对。
     */
    private val archiveJson = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val items = mutableListOf<ConversationRecord>()

    /** R-10：自上次落盘以来被改动的会话 id——只写这些分片，不再全库重写。 */
    private val dirtyIds = LinkedHashSet<String>()
    /** R-10：被删除的会话 id（落盘时清掉对应分片，避免孤儿文件）。 */
    private val removedIds = LinkedHashSet<String>()
    /**
     * R-10 诊断：最近一次落盘真正写出的分片 id 集合。
     * 「改 1 个会话只写 1 个分片」的硬证据——只数 [persistCount] 分不清
     * 「一次写只碰了一个分片」和「一次写又把全库重写了一遍」。
     */
    @Volatile
    var lastWrittenShardIds: Set<String> = emptySet()
        private set

    /**
     * 落盘执行器：**单线程 + 延迟调度**（去抖），daemon。
     *
     * 为什么异步：工具事件（开始/结束）每次都会追加消息，主线程同步重写整个
     * conversations.json 会 jank；单线程保证写序不乱、不会两个 persist 交叉。
     *
     * 为什么要去抖（R12 补）：流式输出时每个 token 都会追加一条 assistant 消息，
     * 旧实现是「每次变更排一次全量写」。会话到几万字时，一次全量序列化 + 写盘
     * 要几十毫秒，而 token 每秒来几十个——写盘直接把写线程压满，越聊越卡。
     * 加了 fsync 之后这个代价更明显（每次都要等磁盘确认）。
     *
     * 现在：变更只置脏标记并把「400ms 后写」的任务往后推；窗口内的 N 次变更
     * 合并成一次写。进程被杀最多丢最后 400ms 的增量（流式输出中断本来就会丢当前
     * 那段没写完的回复，不会额外损失）。
     */
    private val persistScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "conversation-store-writer").apply { isDaemon = true }
    }

    /**
     * 已执行的全量写次数（诊断用）。
     *
     * 为什么要暴露：用户报「聊久了变卡」时，先看这个数是每秒几次。没有它只能
     * 凭感觉猜「是不是写盘太频繁」，而写盘是最容易被误当成嫌疑人的一项。
     */
    @Volatile
    var persistCount: Long = 0L
        private set

    /** 有未落盘的变更。 */
    private val persistDirty = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 自上次落盘以来累积的变更次数（P5-1）。
     *
     * 去抖到底省了多少次写，只能靠它算：一次 flush 里 `coalesced=7` 说明
     * 7 次流式追加被并成 1 次 fsync。没有这个数，「写入量降下来了」到底是
     * 去抖的功劳还是根本就没有写，分不清。
     */
    private val pendingMutations = java.util.concurrent.atomic.AtomicInteger(0)

    /** 已排的延迟任务，用来在下次变更时取消旧的（这就是「去抖」本身）。 */
    private val pendingPersist = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<*>?>(null)

    init {
        runCatching { file.parentFile?.mkdirs() }
        load()
        // R-19：`flush()` 写了很久，但全仓没有调用者——「切后台补一次落盘」这条注释
        // 承诺的行为从未发生。这里把存储层挂到进程级后台广播上：切后台即刻止血，
        // 不再赌 400ms 去抖窗口。注册是弱引用（见 AppBackgroundHooks 的注释），
        // 本实例被回收后该 hook 自动失效，不会去写一个没人用的 store。
        AppBackgroundHooks.register(this) { owner -> (owner as ConversationStore).flush() }
    }

    /**
     * 会话摘要列表（功能五 P1-3：**置顶优先**，组内按 updatedAt 倒序）。
     *
     * 排序契约：`pinned` 降序 → `updatedAt` 降序。用两级比较而非单键，是因为
     * 置顶语义必须是「永远在最前」，不能被新消息顶下去（RikkaHub pinned_chats 同语义）。
     */
    fun list(): List<ConversationSummary> = synchronized(lock) {
        items.map { rec ->
            // 功能五（P1-5）：对**所有轮次的全部变体**求和——重新生成产生的废弃变体
            // 也真实发生过计费，计入比只算选中变体更贴近用户的钱包
            val usage = TokenUsage.sum(
                rec.turns.flatMap { it.variants }
                    .filter { it.role == ROLE_ASSISTANT }
                    .map { TokenUsage(it.promptTokens, it.completionTokens) }
            )
            ConversationSummary(
                id = rec.id,
                title = rec.title,
                updatedAt = rec.updatedAt,
                messageCount = rec.messages.size,
                pinned = rec.pinned,
                promptTokens = usage.promptTokens,
                completionTokens = usage.completionTokens,
                workspaceDir = rec.workspaceDir
            )
        }
            .sortedWith(compareByDescending<ConversationSummary> { it.pinned }
                .thenByDescending { it.updatedAt })
    }

    /**
     * 功能五（P1-3）：置顶 / 取消置顶。
     *
     * 只置排序键，不动 updatedAt——否则「置顶」会把会话伪装成「刚聊过」，
     * 取消置顶后它还会赖在列表顶部，用户会以为没生效。
     */
    fun setPinned(convId: String, pinned: Boolean) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            if (idx < 0) return
            items[idx] = items[idx].copy(pinned = pinned)
            dirtyIds.add(convId)
        }
        schedulePersist()
    }

    /** 加载完整会话；不存在返回 null。返回拷贝，防调用方改内部状态。 */
    fun load(id: String): ConversationRecord? = synchronized(lock) {
        items.firstOrNull { it.id == id }?.let { it.copy(messages = it.messages.toList()) }
    }

    /** 新建会话（标题「新对话」，首条 user 消息到达时自动命名），返回 id。 */
    fun create(): String {
        val now = System.currentTimeMillis()
        val rec = ConversationRecord(
            id = UUID.randomUUID().toString(),
            title = DEFAULT_TITLE,
            createdAt = now,
            updatedAt = now,
            messages = emptyList()
        )
        synchronized(lock) {
            items.add(rec)
            dirtyIds.add(rec.id)
        }
        schedulePersist(urgent = true)
        return rec.id
    }

    /**
     * 追加一条消息（同步更新内存 + 预约落盘）。
     *
     * 两条规则：
     * ① tool 消息按 id 覆盖——ToolStarted（空结果占位）与 ToolFinished（终态）是同一
     *    call.id 的两次写入，后者必须替换前者，与内存 _messages 的 replace 语义一致；
     * ② 首条 user 消息且标题仍是「新对话」时，title = 内容前 [TITLE_CHARS] 字符
     *    （和别家聊天记录一样自动命名，省用户手打）。
     *
     * @return 本次因超过 [MAX_TURNS] 而**转入归档**的轮数；0 = 没发生截断。
     *   调用方（界面投影）据此给一次可见提示——工作集确实变短了，
     *   用户要知道「刚才那几轮去哪了」，而不是等下次翻历史才发现。
     */
    fun appendMessage(convId: String, rec: MsgRecord, asTrace: Boolean = false): Int {
        // W-RT9：被挤出工作集的轮次在这里攒着，出锁后统一落归档。
        val evicted = mutableListOf<TurnRecord>()
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            // 会话已被删：静默丢弃，不崩溃（VM 有运行中守卫，双保险）
            if (idx < 0) return 0
            val conv = items[idx]
            // Phase 2 DoD②：先并入轮次变体结构，再据其展开为平坦缓存 messages
            val turns = appendToTurns(conv.turns, rec, evicted, asTrace)
            val messages = ConversationBranch.flatten(turns)
            var title = conv.title
            if (title == DEFAULT_TITLE && rec.role == ROLE_USER && rec.content.isNotBlank()) {
                title = rec.content.trim().take(TITLE_CHARS)
            }
            items[idx] = conv.copy(
                title = title,
                updatedAt = System.currentTimeMillis(),
                messages = messages,
                turns = turns
            )
            dirtyIds.add(convId)
        }
        // W-RT9：归档写在锁外。它是旁路文件，写失败不影响主数据；
        // 在锁内做 IO 会让同一会话的并发追加排着队等磁盘——主路径不该为「加菜」付这笔钱。
        if (evicted.isNotEmpty()) appendArchive(convId, evicted)
        // 不在这里打日志：本类被 5 个 harness 以「纯 JVM 源码自编译」的方式测
        // （run-r06 / run-r10 的 SOURCES 逐个列文件），引 AgentLogger 会连带拉进
        // 一套日志设施，把「零依赖可跑」这个前提打破。丢弃量已经通过返回值给了
        // 调用方，记日志由宿主在拿到返回值时做。
        schedulePersist()
        return evicted.size
    }

    /**
     * 把一条新消息并入轮次变体结构（纯函数，Phase 2 DoD②）：
     *  - user → 新开一轮（[TurnRecord.user]）；
     *  - assistant → **过程**进当前轮 `trace`（保序，与工具交替）；只有**最终回答**才作为变体追加并把游标指向它
     *    （重新生成也走这条：追加=新变体，原变体保留可切回）。二者由调用方的 `asTrace` 区分——
     *    「有没有正文」判不出来，见下方分支注释。
     *  - tool → 按 id upsert 进**当前轮的 trace**（ToolStarted 空结果占位 → ToolFinished 终态覆盖，
     *    语义与旧 `messages` 的 replace 一致）。
     * 轮数超 [MAX_TURNS] 时最旧轮转入归档（W-RT9 全档保留，见 [archivedTurns]）；
     * 无当前轮（异常数据）时安静忽略，绝不崩溃。
     *
     * @param evicted 出口参数：被挤出工作集的轮次按「旧→新」追加进来。
     *   为什么用可变集合而不是再包一层返回类型：调用点只有一个，
     *   而返回值已经被「新的轮次列表」占用；多一个 Pair 只会让这里更难读。
     */
    private fun appendToTurns(
        turns: List<TurnRecord>,
        rec: MsgRecord,
        evicted: MutableList<TurnRecord>,
        asTrace: Boolean = false
    ): List<TurnRecord> {
        val out = turns.toMutableList()
        when (rec.role) {
            ROLE_USER -> out.add(TurnRecord(user = rec))
            ROLE_ASSISTANT -> {
                val i = out.lastIndex
                if (i >= 0) {
                    val t = out[i]
                    // 只想没答的中间步（content 空、只有 reasoning）是**过程**，不是回答。
                    // 当变体收录的话：一轮会堆出 N 个变体，界面上只剩最后一条，
                    // 前面每一步的思考都看不见——「思考链断了」就是这个。
                    //
                    // asTrace：**有正文但仍是过程**的步（「我先看一下配置」这类，说完接着调工具）。
                    // 判据不能是「content 空不空」——那是把「有没有文字」当成了「是不是回答」。
                    // 谁才配进 variants，只有调用方知道（回合收尾时它手里有 lastAnswer）。
                    // 分错了的代价不是难看：变体只显示选中那条，中间那段正文在界面上消失，
                    // 而 flatten 又把它排除在历史之外，模型下一轮也读不到自己说过的话。
                    if (rec.content.isBlank() || asTrace) {
                        // 连思考都没有的空步没有可看的：不进 trace（旧行为就是不落）
                        if (rec.content.isNotBlank() || rec.reasoning.isNotBlank()) {
                            out[i] = t.copy(trace = t.trace + rec)
                        }
                    } else {
                        val variants = t.variants + rec
                        out[i] = t.copy(variants = variants, selectedIndex = variants.lastIndex)
                    }
                }
            }
            ROLE_TOOL -> {
                val i = out.lastIndex
                if (i >= 0) {
                    val t = out[i]
                    val trace = t.trace.toMutableList()
                    val e = trace.indexOfFirst { it.role == ROLE_TOOL && it.id == rec.id }
                    if (e >= 0) trace[e] = rec else trace.add(rec)
                    out[i] = t.copy(trace = trace)
                }
            }
            else -> Unit
        }
        while (out.size > MAX_TURNS) evicted.add(out.removeAt(0))
        return out
    }

    /**
     * 把某会话里仍是「执行中」占位的工具记录补成终态（R-06）。幂等。
     *
     * ## 为什么必须补
     * 工具卡是**两段写**：`ToolStarted` 先落一条空结果占位，`ToolFinished` 按 id 覆盖成终态。
     * 取消 / 失败 / 进程被杀时第二段永远不来，占位就留在文件里——重新载入后它既不是失败
     * 也不是成功（改动前按空结果渲染成「已完成」，等于对着一条没跑完的调用说「已完成」），
     * 而且下一次运行也没有人认领它。
     *
     * 判据只看 [MsgRecord.pending]，**不看「结果为空」**：静默命令、grep 无匹配这类
     * 正常返回的空输出同样是空结果，按空判会把真终态改成「已中断」。
     *
     * @return 补了几条；0 = 无需补（不动内存、不触发落盘）
     */
    fun settlePendingTools(convId: String): Int {
        var settled = 0
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            if (idx < 0) return 0
            val conv = items[idx]
            val turns = conv.turns.map { turn ->
                if (turn.trace.none { it.role == ROLE_TOOL && it.pending }) turn
                else turn.copy(
                    trace = turn.trace.map { rec ->
                        if (rec.role != ROLE_TOOL || !rec.pending) rec
                        else {
                            settled++
                            rec.copy(
                                // 占位的内容恒为空；真有半截内容时保留它，只补状态
                                content = rec.content.ifBlank { TOOL_INTERRUPTED_NOTE },
                                isError = true,
                                pending = false
                            )
                        }
                    }
                )
            }
            if (settled > 0) {
                items[idx] = conv.copy(
                    updatedAt = System.currentTimeMillis(),
                    turns = turns,
                    messages = ConversationBranch.flatten(turns)
                )
                dirtyIds.add(convId)
            }
        }
        if (settled > 0) schedulePersist(urgent = true)
        return settled
    }

    /**
     * 左右切换某轮的选中变体（Phase 2 DoD②），[delta] = -1 左 / +1 右。
     * 委托 [ConversationBranch.select]（边界 clamp：首个左移、末个右移原地不动；单变体轮不响应）。
     * 切换后同步写回 `messages = flatten(turns)`，保证「下一次请求的历史」用的是选中变体。
     * 会话不存在或轮次越界时静默 no-op（不崩）。
     *
     * @return 切换后该轮选中的变体下标（无法定位时为 0）。
     */
    fun selectVariant(convId: String, turnIndex: Int, delta: Int): Int {
        var selected = 0
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            if (idx < 0) return 0
            val conv = items[idx]
            val turns = ConversationBranch.select(conv.turns, turnIndex, delta)
            selected = turns.getOrNull(turnIndex)?.selectedIndex ?: 0
            items[idx] = conv.copy(
                updatedAt = System.currentTimeMillis(),
                turns = turns,
                messages = ConversationBranch.flatten(turns)
            )
            dirtyIds.add(convId)
        }
        schedulePersist()
        return selected
    }

    /**
     * 为第 [turnIndex] 轮追加一个助手变体并选中（重新生成的持久化写入口）。
     * 轮次越界时 no-op（[ConversationBranch.appendVariant] 原样返回），不崩。
     */
    fun appendVariant(convId: String, turnIndex: Int, variant: MsgRecord) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            if (idx < 0) return
            val conv = items[idx]
            val turns = ConversationBranch.appendVariant(conv.turns, turnIndex, variant)
            items[idx] = conv.copy(
                updatedAt = System.currentTimeMillis(),
                turns = turns,
                messages = ConversationBranch.flatten(turns)
            )
            dirtyIds.add(convId)
        }
        schedulePersist()
    }

    /**
     * 「从中间轮重新发问」的截断半程：保留 `turns[0..keepThroughIndex]`（含该轮），丢弃其后所有轮。
     * 新问题由调用方（VM）随后以 user 消息开一轮（与 send 路径一致）。
     * KDoc 裁决见 [ConversationBranch.reaskAfter]。
     *
     * @return 截断后剩余的轮次数（会话不存在时为 0）。
     */
    fun truncateAfter(convId: String, keepThroughIndex: Int): Int {
        var remaining = 0
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            if (idx < 0) return 0
            val conv = items[idx]
            val end = (keepThroughIndex + 1).coerceIn(0, conv.turns.size)
            val turns = conv.turns.take(end)
            remaining = turns.size
            items[idx] = conv.copy(
                updatedAt = System.currentTimeMillis(),
                turns = turns,
                messages = ConversationBranch.flatten(turns)
            )
            dirtyIds.add(convId)
        }
        schedulePersist()
        return remaining
    }

    /** 重命名（空名回落默认标题，防用户清空文本框后按确定）。 */
    fun rename(convId: String, title: String) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            if (idx < 0) return
            items[idx] = items[idx].copy(
                title = title.trim().ifBlank { DEFAULT_TITLE },
                updatedAt = System.currentTimeMillis()
            )
            dirtyIds.add(convId)
        }
        schedulePersist()
    }

    /**
     * W-28：绑定/解绑项目目录（空串 = 解绑，回到工作区根）。
     * 只改记录字段，不影响消息内容。
     */
    fun setWorkspaceDir(convId: String, dir: String) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == convId }
            if (idx < 0) return
            items[idx] = items[idx].copy(
                workspaceDir = dir.trim().trim('/'),
                updatedAt = System.currentTimeMillis()
            )
            dirtyIds.add(convId)
        }
        schedulePersist()
    }

    /**
     * 删除会话（含其全部消息，不可恢复——UI 层已有二次确认）。
     *
     * W-RT9：分片与归档文件都由落盘线程在 [persist] 里一并清掉（见 `batch.removed`），
     * 这里只登记「待删」，主线程不碰磁盘。
     */
    fun delete(convId: String) {
        synchronized(lock) {
            items.removeAll { it.id == convId }
            dirtyIds.remove(convId)
            removedIds.add(convId)
        }
        schedulePersist(urgent = true)
    }

    /* ------------------ W-RT9：长对话全档保留（归档旁路文件） ------------------ */

    /**
     * 归档文件名：与分片同一套 id 安全编码——归档也会被读写删，路径穿越在这里同样致命。
     */
    private fun archiveFile(convId: String): File = File(archiveDir, "${safeStem(convId)}.jsonl")

    /**
     * 追加被挤出的轮次（JSONL，一轮一行，旧→新）。
     *
     * 整体 runCatching 兜住：归档是「加菜」，磁盘满 / 无权限 / 并发写坏都不能硌着主菜。
     * 宁可少几轮归档，也不能让一次 appendText 抛异常把整轮回答的落盘带崩。
     */
    private fun appendArchive(convId: String, turns: List<TurnRecord>) {
        if (turns.isEmpty()) return
        runCatching {
            archiveDir.mkdirs()
            val text = buildString {
                turns.forEach { append(archiveJson.encodeToString(it)).append('\n') }
            }
            // 一次 appendText 写完整批：逐轮 append 会让同一批产生 N 次 open/close，
            // 而这段正处在「用户正在等回答」的路径上。
            archiveFile(convId).appendText(text)
        }
    }

    /**
     * 读归档：[offset] 起取 [limit] 轮（旧→新；越界由 [ConversationArchive.page] 夹到安全范围）。
     *
     * 坏行（手改、写一半、旧版本 prettyPrint 留下的多行残骸）安静跳过——
     * 归档的诉求是「尽量全」，不是「一个字节不对就全盘拒绝」。
     * 文件不存在就返回空表（从未超限的会话是常态，不是异常）。
     */
    fun archivedTurns(convId: String, offset: Int = 0, limit: Int = Int.MAX_VALUE): List<TurnRecord> {
        // 审计 F45：原来是 `readText()` + 全量解析 + 再做分页——归档「永不重写、只追加」，
        // 一个用了半年的会话，这个文件几十 MB，翻一页要把整份读进堆并解析成对象。
        // 分页本来就是为了「别一次全拿」，结果内存在读文件那步已经付掉了。
        // 改成流式：逐行读、逐行丢，内存只留 [limit] 条。
        if (limit <= 0) return emptyList()
        val file = archiveFile(convId)
        if (!file.exists()) return emptyList()
        val from = offset.coerceAtLeast(0)
        return runCatching {
            val out = ArrayList<TurnRecord>(minOf(limit, 128))
            file.bufferedReader().useLines { lines ->
                var idx = 0
                // 保持「紧凑 JSONL、一轮一行、非空行才解析」的口径（与写入端同一条不变式），
                // 但 sequence 是惰性的：只需要前 limit 条时，后面的行根本不会被读到。
                for (t in lines.map { it.trim() }.filter { it.isNotEmpty() }) {
                    // offset 数的是「能解析出来的记录」，坏行不占号（与旧实现一致）
                    val rec = runCatching {
                        archiveJson.decodeFromString<TurnRecord>(t)
                    }.getOrNull() ?: continue
                    if (idx >= from) {
                        out += rec
                        if (out.size >= limit) break
                    }
                    idx++
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * 归档轮数（UI 判断「有没有更早的历史」用）。
     *
     * 只数非空行，不解析内容：一行一轮是写入端保证的不变式，全量解析一遍只为报个数字
     * 是把「翻页按钮要不要亮」的开销抬到和读正文一个量级。坏行会让这个数字偏大，
     * 可接受的误差——它只用来决定「要不要显示入口」，真正的数据以 [archivedTurns] 为准。
     */
    fun archivedCount(convId: String): Int {
        // 审计 F46：同 F45，只为数个数不该把整份读进内存。
        val file = archiveFile(convId)
        if (!file.exists()) return 0
        return runCatching {
            file.bufferedReader().useLines { it.count { line -> line.isNotBlank() } }
        }.getOrDefault(0)
    }

    /**
     * 保证至少有一个会话：列表空则 create 一个；否则返回最近更新的会话 id。
     * VM 初始化用（首启即有一个可写会话，聊天记录不会「无处可写」）。
     */
    fun ensureNotEmpty(): String {
        synchronized(lock) {
            items.maxByOrNull { it.updatedAt }?.let { return it.id }
        }
        return create()
    }

    /**
     * 功能五（P1-4b）：全量快照（备份用）。返回不可变拷贝——调用方拿到的是
     * records 的浅拷贝列表，record 内部 list 均为不可变 List，外部改不动。
     */
    fun snapshot(): List<ConversationRecord> = synchronized(lock) { items.toList() }

    /**
     * 功能五（P1-4b）：整库重灌（恢复用，**破坏性**——调用方 UI 必须先拿到用户确认）。
     *
     * 三条保证：
     *  ① 每条都过 [migrate]：恢复老备份件（无 turns 字段）时按新格式迁移，不丢历史；
     *  ② 同步替换内存 + 预约落盘：恢复完成后即使进程被杀，落盘内容也是恢复后的数据；
     *  ③ 与 [load] 同语义的 items 替换，无并发窗口（synchronized）。
     * 调用方负责随后重载 UI 状态（会话列表/当前会话/消息），见 ChatViewModel.restoreBackup。
     */
    fun replaceAll(list: List<ConversationRecord>) {
        synchronized(lock) {
            val oldIds = items.map { it.id }.toSet()
            items.clear()
            items.addAll(list.map { migrate(it) })
            val newIds = items.map { it.id }.toSet()
            dirtyIds.clear()
            dirtyIds.addAll(newIds)
            removedIds.clear()
            removedIds.addAll(oldIds - newIds)
        }
        schedulePersist(urgent = true)
    }

    /* ------------------------------ 内部实现 ------------------------------ */

    /**
     * 读盘（R-10）：主文件是 [ConversationIndex] 时按 id 逐个读分片；
     * 主文件还是旧「整库 JSON 数组」时一次性迁移为分片——旧数组由
     * [AtomicJsonFile.write] 自动留成 `.bak`，可回退，不删用户数据。
     *
     * 主文件损坏 / 半截 JSON 由 [AtomicJsonFile.readWithBackupOrNull] 回退 `.bak`；
     * 单个分片损坏由该分片自己的 `.bak` 兜底——容错粒度从「整库」细到「单会话」。
     * 读入的每条会话都过 [migrate]（旧格式 → 轮次变体，向后兼容）。
     */
    private fun load() {
        val raw = AtomicJsonFile.readWithBackupOrNull(file) { text ->
            parseIndexOrNull(text) != null || parseOrNull(text) != null
        }
        if (raw == null) {
            // 主 index 与 .bak 都不可用：分片才是数据真源，扫描目录重建索引。
            // 旧实现「整库单文件」在这里只能认输，分片后每个会话各自完好。
            recoverFromShards()
            return
        }
        val index = parseIndexOrNull(raw)
        if (index != null) {
            val records = index.ids.mapNotNull { id -> readShard(id) }
            synchronized(lock) {
                items.clear()
                items.addAll(records.map { migrate(it) })
            }
            return
        }
        val legacy = parseOrNull(raw) ?: return
        val migrated = legacy.map { migrate(it) }
        synchronized(lock) {
            items.clear()
            items.addAll(migrated)
        }
        migrateLegacyToShards(migrated)
    }

    /** 主文件新格式判定：JSON 对象 + schemaVersion ≥ 2。旧整库是数组，天然不匹配。 */
    private fun parseIndexOrNull(text: String): ConversationIndex? =
        if (!text.trimStart().startsWith("{")) null
        else runCatching { json.decodeFromString<ConversationIndex>(text) }
            .getOrNull()?.takeIf { it.schemaVersion >= ConversationIndex.SCHEMA_VERSION }

    /** 分片解析（单个会话）。 */
    private fun parseShardOrNull(text: String): ConversationShard? =
        if (text.isBlank()) null
        else runCatching { json.decodeFromString<ConversationShard>(text) }.getOrNull()

    /**
     * 文件名安全 stem：合法 id 原样；其它（备份里可能夹带的历史脏 id）按 UTF-8 hex 编码，
     * 杜绝 `../` 之类的路径穿越，且保证同一 id 的加载与写入落到同一个文件。
     *
     * W-RT9：分片与归档共用这一段（之前内联在 [shardFile] 里）。两处各抄一份的话，
     * 哪天只有一边放宽了字符集，同一条会话的分片和归档就会算出不同的名字。
     */
    private fun safeStem(id: String): String =
        if (SAFE_ID.matches(id)) id
        else "h-" + id.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** 分片文件名（`<stem>.json`，stem 见 [safeStem]）。 */
    private fun shardFile(id: String): File = File(shardDir, "${safeStem(id)}.json")

    /**
     * 读一个分片：主分片坏了回退该分片的 .bak；两者都不可用返回 null（该会话跳过，不崩）。
     *
     * `healBackup = true`：回退成功后立刻把内容原子写回主文件。不做这一步的后果不是
     * 「多读一次坏文件」，而是数据会真的丢——下一次写这个分片时，[AtomicJsonFile] 会先把
     * 当前主文件（坏的）复制成 `.bak`，把唯一的好副本覆盖掉。那一刻再断电，主坏、备份也坏。
     */
    private fun readShard(id: String): ConversationRecord? {
        val raw = AtomicJsonFile.readWithBackupOrNull(
            shardFile(id),
            healBackup = true
        ) { text -> parseShardOrNull(text) != null } ?: return null
        return parseShardOrNull(raw)?.toRecord()
    }

    /** 写一个分片：只编码 turn 真源，`messages` 不落盘（R-10 消除双写）。返回写出的字节数。 */
    private fun writeShard(rec: ConversationRecord): Int {
        val payload = runCatching { json.encodeToString(ConversationShard.of(rec)) }.getOrNull() ?: return 0
        return if (AtomicJsonFile.write(shardFile(rec.id), payload)) payload.toByteArray(Charsets.UTF_8).size else 0
    }

    /** 旧整库数组 → 分片 + 新 index（一次性，启动时最多跑一次）。 */
    private fun migrateLegacyToShards(records: List<ConversationRecord>) {
        runCatching { shardDir.mkdirs() }
        for (rec in records) writeShard(rec)
        val payload = json.encodeToString(ConversationIndex(ids = records.map { it.id }))
        // file 此刻仍是旧整库数组：AtomicJsonFile 会先把它复制成 .bak，再 rename 成 index。
        AtomicJsonFile.write(file, payload)
    }

    /**
     * 主索引彻底损坏（含 .bak 也坏）时按分片目录重建 index。
     * 只认 `*.json` 分片，天然排除 `*.json.bak` 与写入中的 `*.json.tmp`。
     *
     * ## 为什么要保留「文件名 stem → 真实 id」这一层
     * 文件名是 [safeStem] 编码后的结果（脏 id 会变成 `h-<hex>`），而正文里的 `id` 才是真身。
     * 重建出的 index 若写 stem，内存里的 id 却是真身，两者就永远对不上：
     * 删除时会按真身去找分片（能删掉），但 index 里残留一个 stem 条目，
     * 下次加载又把这个 stem 读回来——表现为「删掉的会话过一会儿自己回来了」。
     * 所以这里以**正文里的 id** 为准；只有读不出正文的分片才退回 stem
     * （文件还在，值得下次再试一次，而不是直接从索引里消失）。
     */
    private fun recoverFromShards() {
        // listFiles() 返回 null = 目录不存在或不可读，此时没法下任何结论，保持现状
        val files = runCatching { shardDir.listFiles() }.getOrNull() ?: return
        val stems = files
            .filter { it.isFile && it.name.endsWith(".json") }
            .map { it.name.removeSuffix(".json") }
            .sorted()
        val pairs = stems.map { stem -> stem to readShard(stem) }
        val records = pairs.mapNotNull { it.second }
        synchronized(lock) {
            items.clear()
            items.addAll(records.map { migrate(it) })
        }
        // 即使一个分片都没有也写一次空 index：否则每次启动都要重读两个坏文件、
        // 重扫一遍目录，日志里每次都留一条「索引不可用」，看起来像永远没修好。
        val ids = pairs.map { (stem, rec) -> rec?.id ?: stem }.distinct()
        val payload = runCatching { json.encodeToString(ConversationIndex(ids = ids)) }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }

    /**
     * 单条会话的旧格式迁移（纯函数，Phase 2 DoD②）：
     *  - [ConversationRecord.turns] 非空（新格式）→ 只做 [ConversationBranch.normalize]（夹游标）；
     *  - turns 为空、messages 非空（**旧格式，无 variants 字段**）→ [ConversationBranch.fromMessages]
     *    迁移：每个旧会话变体数=1、selectedIndex=0，历史内容进 trace/variants，**不丢**；
     *  - messages 也为空 → 空会话，turns 仍为空。
     *
     * messages 权威保留（不重算）——良构旧数据 `flatten(fromMessages(messages)) == messages`，
     * 故迁移后再落盘内容零变化；仅当新格式文件 messages 意外为空时用 flatten 回填做兜底。
     */
    private fun migrate(rec: ConversationRecord): ConversationRecord {
        val turns = if (rec.turns.isNotEmpty()) {
            ConversationBranch.normalize(rec.turns)
        } else if (rec.messages.isNotEmpty()) {
            ConversationBranch.normalize(ConversationBranch.fromMessages(rec.messages))
        } else {
            emptyList()
        }
        val messages = if (rec.messages.isEmpty() && turns.isNotEmpty()) {
            ConversationBranch.flatten(turns)
        } else {
            rec.messages
        }
        return rec.copy(messages = messages, turns = turns)
    }

    /**
     * 预约一次异步落盘。
     *
     * @param urgent true = 立即写（结构性变更：新建/删除/整库恢复）。
     *   这类操作 400ms 内被杀会「看起来没生效」——删掉的会话又回来了，
     *   比丢一条流式增量难解释得多，所以不吃去抖窗口。
     */
    private fun schedulePersist(urgent: Boolean = false) {
        persistDirty.set(true)
        pendingMutations.incrementAndGet()
        if (urgent) {
            runCatching { pendingPersist.getAndSet(null)?.cancel(false) }
            runCatching { persistScheduler.execute { flushNow() } }
            return
        }
        runCatching {
            val next = persistScheduler.schedule(
                { flushNow() },
                PERSIST_DEBOUNCE_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
            pendingPersist.getAndSet(next)?.cancel(false)
        }
    }

    /** 一次落盘要处理的脏集快照：在锁内一次取齐，锁外只碰文件，不读内存态。 */
    private data class PersistBatch(
        val dirty: Set<String>,
        val removed: Set<String>,
        val records: List<ConversationRecord>
    )

    /**
     * 把脏数据写下去（幂等：没有脏标记就直接返回）。
     *
     * 标志在写之前清除——写的过程中产生的新变更会重新置脏并排下一轮，
     * 不会因为「清得太晚」被吞掉。只有真的写出了内容才计 [persistCount]：
     * 写方法「锁内改脏集 / 锁外置标记」之间有一个极窄窗口，可能排出一次空任务，
     * 把空任务计进去会让去抖判据（R13-3）失真。
     */
    private fun flushNow() {
        if (!persistDirty.getAndSet(false)) return
        // 取走累积计数（与清脏标记同一处），保证「合并了几次」与「这次写」一一对应
        val mutations = pendingMutations.getAndSet(0)
        runCatching {
            if (persist(mutations)) persistCount++
        }
    }

    /**
     * 立即落盘（App 切后台 / 进程即将退出 / 用户点了「导出」时调用）。
     *
     * 不去抖窗口里干等：把写任务直接插到调度器队列，会在 400ms 内完成。
     * 不再先判 persistDirty——无条件排任务，由 [flushNow] 的幂等挡住空写，
     * 顺带堵住「锁内已改脏集、锁外还没置标记」这个窗口里漏掉的一次 flush。
     */
    fun flush() {
        runCatching { persistScheduler.execute { flushNow() } }
    }

    /**
     * 等调度器把**已排队的**写任务跑完（最多 [timeoutMs]）。
     *
     * 为什么需要它：`flush()` 只投递、不等待。任何「调完 flush 就断言磁盘状态」的代码，
     * 都在赌调度器跑得够快——CI 慢机器上这个赌局会输。2026-11-09 main 构建就是这么红的：
     * QA harness 在 flush 后固定 sleep 260ms 再断言「删除会话的分片已清掉」，
     * 而队列还没跑到那一步，于是报失败；同一份代码在负载低的轮次是绿的。
     * 那不是行为缺陷，是判据用错了变量（用了「等了多久」而不是「写完了没有」）。
     *
     * 做法：往同一个**单线程**调度器投一个空任务。FIFO 保证它执行时，
     * 此前排队的 `flushNow` 必然已经跑完。
     *
     * 仅供诊断与 QA harness 使用：生产路径（App 切后台）仍然只调 [flush]，
     * 不阻塞 UI 线程。
     *
     * @return true = 队列已静默；false = 超时（调度器被占用/已拒绝任务）
     */
    fun awaitPersist(timeoutMs: Long = 2_000): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        runCatching { persistScheduler.execute { done.countDown() } }
        return runCatching {
            done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    /**
     * R-10：只把**脏会话**写成各自的分片；会话集合变了才顺带重写轻量 index。
     *
     * 与旧实现的三点差别：① 不再 `encodeToString(items)` 序列化全库；
     * ② `.bak` 由 [AtomicJsonFile] 落在**单个分片**上，不再复制整库；
     * ③ 每个分片只存 turn 真源，`messages` 读时现算，双写消失。
     *
     * @return 是否真的写出了内容（供 [flushNow] 决定计不计 [persistCount]）。
     */
    private fun persist(mutations: Int = 1): Boolean {
        val batch = synchronized(lock) {
            val b = PersistBatch(
                dirty = dirtyIds.toSet(),
                removed = removedIds.toSet(),
                records = items.toList()
            )
            dirtyIds.clear()
            removedIds.clear()
            b
        }
        if (batch.dirty.isEmpty() && batch.removed.isEmpty()) return false

        val started = System.currentTimeMillis()
        runCatching { shardDir.mkdirs() }
        // 删除会话：清掉分片、它的 .bak，以及 W-RT9 归档——会话没了，归档也没意义，
        // 留着只会变成永远没人认领的孤儿文件。清理放在这里而不是 delete() 里，
        // 是为了守住「主线程不碰磁盘」：delete() 只改内存 + 排任务，IO 全在落盘线程。
        for (id in batch.removed) {
            val shard = shardFile(id)
            runCatching { shard.delete() }
            runCatching { AtomicJsonFile.backupOf(shard).delete() }
            runCatching { archiveFile(id).delete() }
        }
        val byId = batch.records.associateBy { it.id }
        var bytes = 0
        var written = 0
        for (id in batch.dirty) {
            val rec = byId[id] ?: continue
            val n = writeShard(rec)
            if (n > 0) { bytes += n; written++ }
        }
        // index 每次落盘都刷新：它只有 id 清单（O(会话数) 字节、不含消息正文），
        // 换来两点硬保证：① 主文件的 .bak 始终是新鲜的上一版，index 坏了能回退；
        // ② ids 与分片目录始终同步。这仍远不是「整库全量重写」。
        val indexPayload = runCatching {
            json.encodeToString(ConversationIndex(ids = batch.records.map { it.id }))
        }.getOrNull()
        var indexWritten = false
        if (indexPayload != null && AtomicJsonFile.write(file, indexPayload)) {
            bytes += indexPayload.toByteArray(Charsets.UTF_8).size
            indexWritten = true
        }
        lastWrittenShardIds = batch.dirty
        // P5-1：落盘计量（字节数按 UTF-8 算）。bytes 是这一次真正写出的总量——
        // 分片后它随「改了几个会话」变，而不是恒等于整库大小。
        StoreWriteTrace.write(
            store = "conversations",
            bytes = bytes,
            durationMs = System.currentTimeMillis() - started,
            coalesced = mutations,
        )
        return written > 0 || batch.removed.isNotEmpty() || indexWritten
    }

    private fun parseOrNull(text: String): List<ConversationRecord>? =
        if (text.isBlank()) null
        else runCatching { json.decodeFromString<List<ConversationRecord>>(text) }.getOrNull()

    companion object {
        /** 去抖窗口：足够合并一次流式输出的高频追加，又短到用户感知不到「刚发的话没存」。 */
        private const val PERSIST_DEBOUNCE_MS = 400L

        /**
         * 单会话**轮数**封顶（超出丢最旧轮）。
         *
         * 公开是给界面拼提示文案用的——截断是有损操作，文案里的数字必须与判据同源，
         * 不能在两处各写一个 200。
         */
        const val MAX_TURNS = 200

        /** 自动命名时取用户首条消息的前 N 个字符。 */
        private const val TITLE_CHARS = 12

        /** R-10：分片目录后缀（`conversations.json` → `conversations.d/`）。 */
        private const val SHARD_DIR_SUFFIX = ".d"

        /** R-10：可直接当文件名的会话 id（UUID 与备份数据均落在此集合内）。 */
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
