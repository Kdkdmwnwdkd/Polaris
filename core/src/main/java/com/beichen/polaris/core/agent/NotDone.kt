package com.beichen.polaris.core.agent

import com.beichen.polaris.core.io.AtomicJsonFile
import com.beichen.polaris.core.pit.PitDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 「没做，为什么」——否定性决策的账本（总表 §11.19.6）。
 *
 * ## 缺的是什么
 *
 * 记忆库记「做了什么」，坑图记「哪里失败了」，两者都没记「**决定不做**」：
 *
 * - 用户在审批卡上点了拒绝 → 同回合内 `DenyMessage` 告诉过模型不要再试，但**跨回合就忘了**：
 *   下次同一个位置、同一个动作，又弹一张一模一样的卡，用户第三次拒绝开始烦。
 * - 确认卡超时没人回应 → 它不是拒绝（真机 2026-11-22 用户原话：「我没点拒绝」），
 *   下次却与拒绝混在一起被当成「用户不要」。
 * - 同一处反复失败被熔断 → 坑图有「这里错过 N 次」，但没有一句「上次试了几次就放弃了」。
 *
 * 所以这里只记**系统能确认的三类否定决策**，不猜原因：
 *
 * | 原因 | 什么时候记 | 下次提醒什么 |
 * |---|---|---|
 * | [NotDoneReason.REFUSED] | 审批卡上用户点了「拒绝」 | 上次这里被你拒绝过——这次允不允许仍由你定 |
 * | [NotDoneReason.UNANSWERED] | 确认卡超时没人回应 | 上次确认卡没人回应——**不是拒绝** |
 * | [NotDoneReason.STUCK] | 同一调用失败到第 2 次（熔断阈值） | 上次同一处试了几次没过就放弃了 |
 *
 * 「要验证码」「那个按钮历史上有扣款」之类需要推断的理由**不自动写**——没有可靠信号时
 * 硬编一句就是编。
 *
 * ## 只告知、不拦截
 *
 * 与坑图同一条纪律：这份表**绝不回流审批或熔断判定**。下次到同一位置时只多一行灰字，
 * 用户仍可以点允许；模型仍可以再试。若用它自动拒掉动作，就把「上次不想」变成了
 * 「以后永远不行」——用户改主意也无路可走。
 *
 * ## 键
 *
 * 与坑图共用 `PitSite` 的位置键（包名 / 页面 / 结构指纹 / 工具 / 动作锚点）。
 * 同一个「这里」在两个账本里是同一个键，所以「上次在哪拒绝过」和「上次在哪失败过」
 * 指的一定是同一个位置，不会各算各的。
 */
enum class NotDoneReason(val code: String) {
    REFUSED("refused"),
    UNANSWERED("unanswered"),
    STUCK("stuck");

    /** 给用户看的短原因。 */
    fun label(): String = when (this) {
        REFUSED -> "你当时没允许"
        UNANSWERED -> "确认卡没人回应"
        STUCK -> "同一处试了几次没过，放弃了"
    }

    companion object {
        /** 未知码返回 null：读到脏记录时宁可不显示，也不猜成某一类。 */
        fun of(code: String): NotDoneReason? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 一条「没做」的记录。
 *
 * @param key 位置键（`PitSite` 产出），与坑图同源。
 * @param reason [NotDoneReason.code]；存字符串以便前后兼容。
 * @param tool 工具名（给人看「它当时想干什么」，不参与判定）。
 * @param sample 最近一次的参数摘要（截断；与坑图同一条：键里抹掉变量，这里保留原文）。
 * @param hits 累计次数（同位置同原因）。
 */
@Serializable
data class NotDoneNote(
    val key: String,
    val reason: String,
    val tool: String = "",
    val sample: String = "",
    val hits: Int = 1,
    val firstAt: Long = 0,
    val lastAt: Long = 0
)

/** 否定性决策的纯函数口径（文案 / 翻译 / 编解码），零 Android、可独立测。 */
object NotDone {

    /** 保留 30 天：比坑图短——「上次我没允许」过一个月再提，用户自己也不记得那是什么了。 */
    const val KEEP_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** 上限 100 条：这是提醒用的，不是全量日志。 */
    const val MAX_NOTES = 100

    /** 参数摘要上限，与坑图同一条（够看清点的哪个按钮，又不至于整棵树进磁盘）。 */
    const val MAX_SAMPLE_CHARS = 160

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /**
     * 下次在同一位置提醒用户的一句话。
     *
     * 三种原因各说各的——尤其「没人回应」必须明说**不是拒绝**：
     * 把它说成拒绝，等于把「用户没看屏幕」记成「用户不要」，用户回来会莫名其妙。
     * 原因未知返回空串（调用方跳过这一行，不编）。
     */
    fun hintOf(note: NotDoneNote, now: Long): String {
        val reason = NotDoneReason.of(note.reason) ?: return ""
        val age = PitDigest.age(now, note.lastAt)
        val more = if (note.hits > 1) "，累计 ${note.hits} 次" else ""
        return when (reason) {
            NotDoneReason.REFUSED ->
                "上次（$age）这一步被你拒绝了$more。这次允不允许仍由你定。"
            NotDoneReason.UNANSWERED ->
                "上次（$age）这张确认卡没人回应$more——不是拒绝。"
            NotDoneReason.STUCK ->
                "上次（$age）同一处试了几次没过，后来放弃了$more。"
        }
    }

    /** 位置键 → 人话动作（「点了「确认」」），复用坑图同一套翻译。 */
    fun actionOf(note: NotDoneNote): String {
        val site = PitDigest.site(note.key)
        return PitDigest.action(site.tool.ifEmpty { note.tool }, site.anchor)
    }

    /** 页面里一行描述：「你当时没允许 · 共 2 次 · 3 小时前」。 */
    fun describe(note: NotDoneNote, now: Long): String {
        val why = NotDoneReason.of(note.reason)?.label() ?: note.reason.ifBlank { "原因不明" }
        return "$why · 共 ${note.hits} 次 · ${PitDigest.age(now, note.lastAt)}"
    }

    fun decodeOrNull(text: String?): List<NotDoneNote>? {
        if (text.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<List<NotDoneNote>>(text) }.getOrNull()
    }

    /** 解析并净化；坏文件当空表（不崩、不挡住对话）。 */
    fun decode(text: String?): List<NotDoneNote> = sanitize(decodeOrNull(text).orEmpty())

    fun encode(notes: List<NotDoneNote>): String = json.encodeToString(sanitize(notes))

    /**
     * 净化：去掉空键、未知原因、非正次数；同键同因只留一条（次数大的优先，平手取较新）。
     * 磁盘上的数据可能被手改坏或来自旧版本，不能让它把整页弄崩。
     */
    private fun sanitize(notes: List<NotDoneNote>): List<NotDoneNote> {
        val kept = LinkedHashMap<String, NotDoneNote>()
        notes.forEach { n ->
            val key = n.key.trim()
            if (key.isEmpty() || NotDoneReason.of(n.reason) == null) return@forEach
            val clean = n.copy(
                key = key,
                tool = n.tool.take(64),
                sample = n.sample.take(MAX_SAMPLE_CHARS),
                hits = n.hits.coerceAtLeast(1)
            )
            val id = idOf(key, clean.reason)
            val old = kept[id]
            if (old == null || clean.hits > old.hits ||
                (clean.hits == old.hits && clean.lastAt > old.lastAt)
            ) kept[id] = clean
        }
        return kept.values.toList()
    }

    private fun idOf(key: String, reason: String): String = "$key\u0000$reason"
}

/**
 * 落盘的否定性决策表。整表读入、整表写回，所以**必须走单例**（见 app 层 `NotDoneStore`）。
 *
 * 写失败不让主流程崩：记不住一条「没做」，远没有「因为记它把对话打挂」严重。
 */
class NotDoneBook(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis
) : com.beichen.polaris.core.NotDoneSink {

    private val lock = Any()
    private val notes = LinkedHashMap<String, NotDoneNote>()

    init {
        load()
    }

    /**
     * 记一次否定决策。
     *
     * 同键同因累加次数、刷新最近时间；`firstAt` 保留第一次。时钟回拨时 `lastAt`
     * 取较大值（不把记录改旧——与坑图合并同一条），过期按 `lastAt` 算。
     *
     * @return 更新后的记录；空键直接忽略返回 null。
     */
    fun record(
        key: String,
        reason: NotDoneReason,
        tool: String = "",
        sample: String = "",
        at: Long = now()
    ): NotDoneNote? {
        val k = key.trim()
        if (k.isEmpty()) return null
        val updated = synchronized(lock) {
            val id = "$k\u0000${reason.code}"
            val old = notes[id]
            val note = if (old == null) {
                NotDoneNote(
                    key = k, reason = reason.code, tool = tool.take(64),
                    sample = sample.trim().take(NotDone.MAX_SAMPLE_CHARS),
                    hits = 1, firstAt = at, lastAt = at
                )
            } else {
                old.copy(
                    tool = tool.take(64).ifEmpty { old.tool },
                    sample = sample.trim().take(NotDone.MAX_SAMPLE_CHARS).ifEmpty { old.sample },
                    hits = old.hits + 1,
                    lastAt = maxOf(old.lastAt, at)
                )
            }
            notes[id] = note
            prune(at)
            trimToLimit()
            note
        }
        persist()
        return updated
    }

    /* ------------------------------ NotDoneSink（写口） ------------------------------ */

    override fun refused(key: String, tool: String, sample: String) {
        record(key, NotDoneReason.REFUSED, tool, sample)
    }

    override fun unanswered(key: String, tool: String, sample: String) {
        record(key, NotDoneReason.UNANSWERED, tool, sample)
    }

    override fun stuck(key: String, tool: String, sample: String) {
        record(key, NotDoneReason.STUCK, tool, sample)
    }

    /**
     * 某个位置最近一条（审批卡上补那一行用）。过期的不返回。
     *
     * 同一位置可能有不止一种原因（比如先被拒过、又超时过）：取 `lastAt` 最新的那条，
     * 卡片上一行只说最近发生的事，不叠成一段。
     */
    fun latestAt(key: String, at: Long = now()): NotDoneNote? = synchronized(lock) {
        notes.values
            .filter { it.key == key && !expired(it, at) }
            .maxWithOrNull(compareBy<NotDoneNote> { it.lastAt }.thenBy { it.hits })
    }

    /** 全量（未过期），最近的在前；页面用。 */
    fun snapshot(at: Long = now()): List<NotDoneNote> = synchronized(lock) {
        notes.values
            .filter { !expired(it, at) }
            .sortedWith(compareByDescending<NotDoneNote> { it.lastAt }.thenByDescending { it.hits })
    }

    fun size(): Int = synchronized(lock) { notes.size }

    /** 清空（用户在「没做的事」页点清空时用）。 */
    fun clear() {
        synchronized(lock) { notes.clear() }
        persist()
    }

    /* ------------------------------ 内部实现 ------------------------------ */

    /**
     * 过期：超过 [NotDone.KEEP_MS] 没再发生就丢掉。
     * 时钟回拨（`at < lastAt`）时差值非正 → 不算过期，不误删。
     */
    private fun expired(n: NotDoneNote, at: Long): Boolean = at - n.lastAt > NotDone.KEEP_MS

    private fun prune(at: Long) {
        notes.entries.removeAll { expired(it.value, at) }
    }

    /**
     * 容量保护：淘汰「次数最少且最久没出现」的（与坑图同一条：
     * 被拒过 20 次的位置比上周才被拒 1 次的更该留着提醒）。
     */
    private fun trimToLimit() {
        while (notes.size > NotDone.MAX_NOTES) {
            val victim = notes.values
                .minWithOrNull(compareBy<NotDoneNote> { it.hits }.thenBy { it.lastAt })
                ?.let { it.key + "\u0000" + it.reason }
                ?: return
            notes.remove(victim)
        }
    }

    private fun load() {
        val text = AtomicJsonFile.readWithBackupOrNull(file) {
            NotDone.decodeOrNull(it) != null
        }
        synchronized(lock) {
            notes.clear()
            NotDone.decode(text).forEach { notes[it.key + "\u0000" + it.reason] = it }
        }
    }

    private fun persist() {
        // 不按当前时刻过滤：过期清理是 record/load 的事，写盘必须写全内存表，
        // 否则「时钟刚好跨过 30 天」的那一刻会把整表写成空文件。
        val payload = runCatching {
            NotDone.encode(synchronized(lock) { notes.values.toList() })
        }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }
}
