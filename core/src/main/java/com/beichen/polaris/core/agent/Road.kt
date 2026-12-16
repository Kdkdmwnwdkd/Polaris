package com.beichen.polaris.core.agent

import com.beichen.polaris.core.io.AtomicJsonFile
import com.beichen.polaris.core.pit.PitDigest
import com.beichen.polaris.core.pit.PitSite
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 「路口预警」——同类任务在同一个 App 的同一个阶段反复失败时，动手前提醒一句（总表 §11.19.2 ①）。
 *
 * ## 它补的是哪一段
 *
 * 坑图记的是「哪个位置容易错」：同一个按钮、同一页。可用户真正的痛常常不在按钮上——
 * 「帮我退款」这类事，在微信里每次都在第 4 步卡住（从订单页找不到售后入口），
 * 换个按钮也还是卡。坑图会按位置记成好几个各错 1 次的坑，**一条都到不了提醒门槛**；
 * 而用户看到的是「这破事它每次都做不成」。
 *
 * 所以这里换一把钥匙：**任务类 + 前台包名 + 步号**（总表原文的「任务指纹」）。
 * 三个都是确定性特征，不用模型猜：任务类来自 [DoneLibrary.tasks]（用户话里的动词），
 * 包名来自窗口事件，步号是 loop 里第几轮模型调用。三者任一拿不到就不记也不报——
 * 宁可不提醒，也不要指错路口。
 *
 * ## 与原文的一处改判：没有「页面栈深度序列」
 *
 * 原文写的是「包名 + 目标动词 + 页面栈深度序列」。无障碍树拿不到可靠的页面栈深度
 * （系统只告诉我们当前是哪个 Activity，返回栈里有什么要自己拼，拼错就会把两条不同的路
 * 并成一条）。这里用 **loop 的步号**代替：它同样是确定性的，而且更贴近用户说的「第 7 步」。
 * 页面信息仍留在最近一次的 [RoadNote.site] 里给人看，但不进键——它随时会因指纹算法
 * 或 App 改版变化，进键就等于升一次级失忆一次。
 *
 * ## 什么算「没走通」
 *
 * 只认工具真的失败了（[counts]）：审批拒绝 / 无人回应 / 熔断拦截 / 预算耗尽 / 环境未就绪
 * 都不算——那些是闸门或环境的事，不是这条路不通。同一个回合里同一步错两次（模型换了参数
 * 重试）只算**一个回合**：预警问的是「有多少个回合在这里栽过」，不是「一共报错几次」。
 *
 * ## 只提醒、不拦截（与坑图 / 否定性决策 / 标注同一条）
 *
 * 这份表**绝不回流**任何审批或执行判定。历史上失败过三次，不代表这次一定不行——
 * 对方可能刚修好了入口，用户也可能就想要它再试一次。提醒只说「这里以前没走通，
 * 先换个走法或先核对」，下一步仍由模型和用户自己定。
 *
 * ## 过期与容量
 *
 * 保留 180 天（与判据库同一条）：App 改版后去年的路早就不作数了，过期就不再提醒；
 * 上限 100 条，淘汰回合数最少、最久没再出现的。坏文件当空表；时钟回拨不把记录改旧。
 */
@Serializable
data class RoadNote(
    /** 任务类 id（[DoneLibrary] 的键：refund / pay / delete / …）。 */
    val task: String,
    /** 前台包名（合法包名，见 [PitSite.isPackage]）。 */
    val pkg: String,
    /** 步号（loop 的 0 基模型轮次；界面显示「第 step + 1 步」）。 */
    val step: Int,
    /** 有多少个**不同回合**在这一步失败过。 */
    val turns: Int = 1,
    /** 最近一次失败的工具名。 */
    val tool: String = "",
    /** 最近一次失败的结果码。 */
    val code: String = "",
    /** 最近一次失败的位置键（[PitSite.of] 的输出，只用于翻译人话，不进键）。 */
    val site: String = "",
    /** 最近一次失败的参数摘要（截断；仅本机，给人看）。 */
    val sample: String = "",
    val firstAt: Long = 0,
    val lastAt: Long = 0,
    /**
     * 最近一次记进来的回合令牌。同一个回合里同一步失败多次时靠它去重——
     * 引擎内部字段，界面不显示。
     */
    val lastTurn: String = ""
)

/** 路口口径的纯函数：键 / 计数 / 文案 / 编解码。零 Android，JVM 直接测。 */
object Road {

    /** 至少这么多个**不同回合**在同一步失败过才提醒（与坑图的 3 次同一门槛）。 */
    const val WARN_TURNS = 3

    /** 保留 180 天（与判据库同一条）：App 改版后老路线不再作数。 */
    const val KEEP_MS: Long = 180L * 24 * 60 * 60 * 1000

    /** 最多留 100 条路线，超了淘汰回合数最少、最久没出现的。 */
    const val MAX_ROADS = 100

    /** 参数摘要最多留这么多字符（只用于界面显示，不参与键）。 */
    const val MAX_SAMPLE = 120

    /**
     * 这些结果码**不算**「这条路没走通」：
     *  - 审批闸门：用户拒绝 / 没回应 / 无审批通道；
     *  - 计划闸门与防打转：界外、同批重复、要求换参、回合预算耗尽；
     *  - 取消 / 未派发 / 日志不可用：回合没跑完或存储故障；
     *  - 守卫与出站拦截：守卫超时 / 失败 / 出站被拦；
     *  - 环境未就绪：无障碍服务没起来（重试即好，不是路的问题）。
     *
     * 其余（找不到按钮、参数错误、执行异常、超时、工具未启用、未知工具…）都算：
     * 那些才是「同一条路走到这里就走不下去了」的证据。
     */
    private val IGNORED: Set<String> = setOf(
        "ok",
        "approval_denied", "approval_timeout", "no_approver",
        "plan_out_of_scope", "duplicate_in_batch", "requires_changed_call",
        "turn_budget_exhausted", "journal_unavailable",
        "cancelled", "cancelled_unknown", "not_dispatched",
        "guard_timeout", "guard_failed", "egress_blocked",
        "service_not_ready", "service_unavailable"
    )

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    /** 这个结果码算不算「这一步没走通」。空码不算（没结论谈不上失败）。 */
    fun counts(code: String): Boolean {
        val c = code.trim()
        if (c.isEmpty() || c in IGNORED) return false
        // 闸门类统一按后缀兜：以后加 *_denied / *_blocked 自动不算，不必记得回来改表。
        if (c.endsWith("_denied") || c.endsWith("_blocked")) return false
        return true
    }

    /**
     * 路线键：`任务类|包名|步号`。
     *
     * 任一不合法返回 null（**不记也不报**）：未知任务类（不编类别）、
     * 脏/空包名（会把两件事并成一件）、负步号（脏数据）。
     */
    fun keyOf(task: String, pkg: String, step: Int): String? {
        val t = task.trim()
        val p = pkg.trim()
        if (!DoneLibrary.isTask(t)) return null
        if (!PitSite.isPackage(p)) return null
        if (step < 0) return null
        return "$t|$p|$step"
    }

    /**
     * 从这一轮的用户输入判任务类；判不出就回看最近两条用户消息（「继续」「好的」这类短句
     * 不该让路线断掉）。仍判不出返回空串——**不猜**。
     *
     * @param priorUserTexts 历史里的用户消息文本（按时间正序传进来即可，内部从后往前看）
     */
    fun taskOf(userInput: String, priorUserTexts: List<String>): String {
        DoneLibrary.tasks(userInput).firstOrNull()?.let { return it }
        for (text in priorUserTexts.asReversed().take(2)) {
            DoneLibrary.tasks(text).firstOrNull()?.let { return it }
        }
        return ""
    }

    /** 最近一次失败的动作翻成人话（复用坑图同一套：「点了「确认」」）。 */
    fun actionOf(note: RoadNote): String {
        val site = PitDigest.site(note.site)
        val tool = site.tool.ifEmpty { note.tool }
        return if (tool.isBlank()) "做了一次操作" else PitDigest.action(tool, site.anchor)
    }

    /**
     * 挂在工具结果第一行的预警。
     *
     * 三句话必须都在，各防一种误读：
     *  - 「同类任务 / 这个 App / 第 N 步」：说清是哪个路口，否则用户以为是这一步本身有问题；
     *  - 「N 个回合没走通」：说清是历史，不是这一次的结论；
     *  - 「先换一条路或先核对…只提醒，不拦你」：不让它读成平台已禁止这一步。
     */
    fun advice(note: RoadNote): String {
        val label = DoneLibrary.label(note.task)
        val last = buildString {
            append(actionOf(note))
            if (note.code.isNotEmpty()) append("（${note.code}）")
        }
        return "⚠️ 路口预警：这类任务（$label）在 ${note.pkg} 的第 ${note.step + 1} 步，" +
            "历史上已有 ${note.turns} 个回合没走通（最近一次：$last）。" +
            "这条路走过不止一次走不通——先换一条路或先核对当前页面，不要照着原样重试。只提醒，不拦你。"
    }

    /** 列表页一行：「退款 · 点了「确认」· 第 4 步 · 3 个回合没走通 · 2 天前」。 */
    fun describe(note: RoadNote, now: Long): String =
        "${DoneLibrary.label(note.task)} · ${actionOf(note)} · 第 ${note.step + 1} 步 · " +
            "${note.turns} 个回合没走通 · ${PitDigest.age(now, note.lastAt)}"

    fun decodeOrNull(text: String?): List<RoadNote>? {
        if (text.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<List<RoadNote>>(text) }.getOrNull()
    }

    /** 解析并净化；坏文件当空表（不崩、不挡住对话）。 */
    fun decode(text: String?): List<RoadNote> = sanitize(decodeOrNull(text).orEmpty())

    fun encode(notes: List<RoadNote>): String = json.encodeToString(sanitize(notes))

    /**
     * 净化：丢掉不合法的条目（坏任务类 / 脏包名 / 负步号 / 零回合），同键合并
     * （回合数大的优先，平手取较新的）。磁盘是外部输入，不能假设只有自己写的东西。
     */
    private fun sanitize(notes: List<RoadNote>): List<RoadNote> {
        val kept = LinkedHashMap<String, RoadNote>()
        notes.forEach { n ->
            val key = keyOf(n.task, n.pkg, n.step) ?: return@forEach
            val clean = n.copy(
                task = n.task.trim(),
                pkg = n.pkg.trim(),
                turns = n.turns.coerceAtLeast(1),
                tool = n.tool.take(64),
                code = n.code.take(64),
                site = n.site.take(256),
                sample = n.sample.take(MAX_SAMPLE)
            )
            val old = kept[key]
            if (old == null || clean.turns > old.turns ||
                (clean.turns == old.turns && clean.lastAt > old.lastAt)
            ) kept[key] = clean
        }
        return kept.values.toList()
    }
}

/**
 * 路口账本的落盘实现。整表读入、整表写回，所以**必须走单例**（见 app 层 `RoadStore`）。
 */
class RoadBook(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis
) {

    private val lock = Any()
    private val notes = LinkedHashMap<String, RoadNote>()

    init {
        load()
    }

    /**
     * 记一次这一步没走通。同一个回合重复记只更新最近一次，不增加回合数。
     *
     * @param turn 回合令牌（同一回合内同一个值）；空串时按「每次都是新回合」处理，
     *   只用于无回合上下文的测试/调用点。
     * @return 更新后的记录；结果码不算 / 键非法返回 null（不写盘）。
     */
    fun record(
        turn: String,
        task: String,
        pkg: String,
        step: Int,
        tool: String,
        code: String,
        site: String = "",
        sample: String = "",
        at: Long = now()
    ): RoadNote? {
        if (!Road.counts(code)) return null
        val key = Road.keyOf(task, pkg, step) ?: return null
        val t = task.trim()
        val p = pkg.trim()
        val updated = synchronized(lock) {
            val old = notes[key]
            val note = if (old == null) {
                RoadNote(
                    task = t,
                    pkg = p,
                    step = step,
                    turns = 1,
                    tool = tool.take(64),
                    code = code.take(64),
                    site = site.take(256),
                    sample = sample.take(Road.MAX_SAMPLE),
                    firstAt = at,
                    lastAt = at,
                    lastTurn = turn
                )
            } else {
                val sameTurn = turn.isNotEmpty() && old.lastTurn == turn
                old.copy(
                    turns = if (sameTurn) old.turns else old.turns + 1,
                    tool = tool.ifBlank { old.tool }.take(64),
                    code = code.take(64),
                    site = site.ifBlank { old.site }.take(256),
                    sample = sample.ifBlank { old.sample }.take(Road.MAX_SAMPLE),
                    // 时钟回拨不把记录改旧（与坑图 / 标注同一条）。
                    lastAt = maxOf(old.lastAt, at),
                    lastTurn = turn
                )
            }
            notes[key] = note
            prune(at)
            trimToLimit()
            note
        }
        persist()
        return updated
    }

    /**
     * 这一步值不值得提醒：**只有历史回合数到门槛且没过期**才返回记录。
     *
     * 空任务 / 脏包名 / 负步号直接 null——与记的时候同一把键判据，写得进去就查得出来。
     */
    fun warn(task: String, pkg: String, step: Int, at: Long = now()): RoadNote? {
        val key = Road.keyOf(task, pkg, step) ?: return null
        val note = synchronized(lock) { notes[key] } ?: return null
        if (note.turns < Road.WARN_TURNS) return null
        if (expired(note, at)) return null
        return note
    }

    /** 全量（未过期），回合数多的在前、平手取较新的。 */
    fun snapshot(at: Long = now()): List<RoadNote> = synchronized(lock) {
        notes.values
            .filter { !expired(it, at) }
            .sortedWith(compareByDescending<RoadNote> { it.turns }.thenByDescending { it.lastAt })
    }

    fun size(): Int = synchronized(lock) { notes.size }

    /** 清空（用户在「没做的事」页点清掉路线时用）。 */
    fun clear() {
        synchronized(lock) { notes.clear() }
        persist()
    }

    /* ------------------------------ 内部实现 ------------------------------ */

    /** 过期：超过 [Road.KEEP_MS] 没再失败就丢掉。时钟回拨时差值非正 → 不算过期。 */
    private fun expired(n: RoadNote, at: Long): Boolean = at - n.lastAt > Road.KEEP_MS

    private fun prune(at: Long) {
        notes.entries.removeAll { expired(it.value, at) }
    }

    /** 容量保护：淘汰回合数最少、最久没出现的。 */
    private fun trimToLimit() {
        while (notes.size > Road.MAX_ROADS) {
            val victim = notes.values
                .minWithOrNull(compareBy<RoadNote> { it.turns }.thenBy { it.lastAt })
                ?: return
            notes.remove(Road.keyOf(victim.task, victim.pkg, victim.step))
        }
    }

    private fun load() {
        val text = AtomicJsonFile.readWithBackupOrNull(file) {
            Road.decodeOrNull(it) != null
        }
        synchronized(lock) {
            notes.clear()
            Road.decode(text).forEach {
                Road.keyOf(it.task, it.pkg, it.step)?.let { k -> notes[k] = it }
            }
        }
    }

    private fun persist() {
        // 不按当前时刻过滤：写盘写全内存表，免得跨过保留期那一刻把整表写成空文件。
        val payload = runCatching {
            Road.encode(synchronized(lock) { notes.values.toList() })
        }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }
}
