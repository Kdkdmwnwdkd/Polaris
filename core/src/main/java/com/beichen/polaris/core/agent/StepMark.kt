package com.beichen.polaris.core.agent

import com.beichen.polaris.core.io.AtomicJsonFile
import com.beichen.polaris.core.pit.PitDigest
import com.beichen.polaris.core.pit.PitSite
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * 「标注入库」——用户看着过程流点某一步「这步不该这么点」（总表 §11.19.2 ③）。
 *
 * ## 缺的是什么
 *
 * 坑图记的是「系统自己失败的位置」，否定性决策记的是「系统自己知道没做成的事」。
 * 两者都是**系统判断**；可还有一类经验只有用户有：它每一步都没报错，界面也变了，
 * 但用户看着过程流说「这一步就不该这么点」——比如该选 A 选项却点了 B，
 * 该先核对金额却直接点了确认。
 *
 * 这类经验原来的去处只有一个：用户自己在对话里说「你刚才点错了」。说完就沉在历史里，
 * 下一个会话它不记得，下下次同一个位置照样点。
 *
 * 所以这里做一件事：**允许用户在回放（过程流）里对某一步打个标**，
 * 记进本机账本，同时写成一条负知识记忆（`MemoryStore`，pinned）。
 *
 * ## 只提醒、不拦截（与坑图 / 否定性决策同一条）
 *
 * 这份表**绝不回流**任何审批或执行判定：下次走到同一处只多一行灰字，用户仍可选允许，
 * 模型仍可走这一步。「上次标过不该这么点」是用户当时的判断，不是永久禁令。
 *
 * ## 键
 *
 * 复用坑图的位置键口径（[PitSite.of]，不带包名 / 页面 / 指纹——回放里拿不到
 * 「当时前台是谁」，所以**只按工具 + 动作锚点匹配**）。无锚点的工具（`write_file`
 * `shell_run` 这类）用 path / command 等第一参数补一个锚点，避免所有文件写入
 * 并同一个 `write_file#`。
 *
 * 边界写清：在 A 应用标过「确认」，到 B 应用点同名的「确认」也会看到这一行——
 * 键不带应用。宁可多说一句，也好过把提醒指到不相干的地方却说不出原因；
 * 真正要管住跨应用，得把当时的前台包名一起存进步骤（那是另一件改动）。
 */
@Serializable
data class StepMarkNote(
    /** 位置键（[StepMark.keyOf] 产出）。 */
    val key: String,
    /** 工具名（给人看「它当时想干什么」，不参与判定）。 */
    val tool: String = "",
    /** 累计标注次数（同一步被标多次）。 */
    val hits: Int = 1,
    val firstAt: Long = 0,
    val lastAt: Long = 0
)

/** 标注口径的纯函数：键 / 文案 / 编解码。零 Android，可独立跑全套边界。 */
object StepMark {

    /** 用户能点的唯一一句标注。不给自由文本：多一个输入框就多一版清洗与审核。 */
    const val NOTE = "这步不该这么点"

    /** 保留 90 天：比否定性决策的 30 天长——「别这么点」是经验，不是一次性提醒。 */
    const val KEEP_MS: Long = 90L * 24 * 60 * 60 * 1000

    /** 上限 200 条：只留最常被标的位置。 */
    const val MAX_MARKS = 200

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    /** 无锚点工具用来补锚点的第一参数，按「人怎么认这一步」的顺序。 */
    private val FALLBACK = listOf("path", "file_path", "command", "query", "url", "prompt")

    /**
     * 工具 + 参数 JSON → 位置键。参数解析不了 / 工具名为空返回 null（**不记**，宁缺勿错）。
     *
     * 键与坑图同源：`ui_tap#确认`、`ui_tap#@500,1200`；数字变量抹成 `#`。
     * 无锚点（键以 `#` 结尾）时用 path / command 等第一参数补锚点——否则
     * 「所有 write_file」会并成同一步。
     */
    fun keyOf(tool: String, argsJson: String): String? {
        val t = tool.trim()
        if (t.isEmpty()) return null
        val args = runCatching {
            json.parseToJsonElement(argsJson) as? JsonObject
        }.getOrNull() ?: return null
        val bare = PitSite.of(t, args)
        if (bare.isNotEmpty() && !bare.endsWith("#")) return bare
        val extra = FALLBACK.firstNotNullOfOrNull { k ->
            (args[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
        return if (extra != null) "$t#${PitSite.scrub(extra)}" else bare
    }

    /** 位置键 → 人话动作（复用坑图同一套翻译：「点了「确认」」）。 */
    fun actionOf(note: StepMarkNote): String {
        val site = PitDigest.site(note.key)
        return PitDigest.action(site.tool.ifEmpty { note.tool }, site.anchor)
    }

    /**
     * 审批卡上补的一行。没有匹配的标注时调用方跳过（返回空串）。
     * 与否定性决策同一条：**明说这次仍由用户决定**，别读成平台已经拒了。
     */
    fun hintOf(note: StepMarkNote, now: Long): String {
        val age = PitDigest.age(now, note.lastAt)
        val more = if (note.hits > 1) "，累计 ${note.hits} 次" else ""
        return "上次（$age）你在这步标过「$NOTE」$more。这次仍由你决定。"
    }

    /** 写进记忆库的负知识一句（会随提示词给模型看）。 */
    fun memoryContent(note: StepMarkNote): String {
        val tool = PitDigest.site(note.key).tool.ifEmpty { note.tool }
        val suffix = if (tool.isNotEmpty()) "（$tool）" else ""
        return "用户标注过不该这么做：${actionOf(note)}$suffix"
    }

    /** 列表页一行：「不该这么点 · 共 2 次 · 3 小时前」。 */
    fun describe(note: StepMarkNote, now: Long): String =
        "不该这么点 · 共 ${note.hits} 次 · ${PitDigest.age(now, note.lastAt)}"

    fun decodeOrNull(text: String?): List<StepMarkNote>? {
        if (text.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<List<StepMarkNote>>(text) }.getOrNull()
    }

    /** 解析并净化；坏文件当空表（不崩、不挡住对话）。 */
    fun decode(text: String?): List<StepMarkNote> = sanitize(decodeOrNull(text).orEmpty())

    fun encode(notes: List<StepMarkNote>): String = json.encodeToString(sanitize(notes))

    /** 净化：去空键、补正次数；同键只留一条（次数大的优先，平手取较新）。 */
    private fun sanitize(notes: List<StepMarkNote>): List<StepMarkNote> {
        val kept = LinkedHashMap<String, StepMarkNote>()
        notes.forEach { n ->
            val key = n.key.trim()
            if (key.isEmpty() || '#' !in key) return@forEach
            val clean = n.copy(
                key = key,
                tool = n.tool.take(64),
                hits = n.hits.coerceAtLeast(1)
            )
            val old = kept[key]
            if (old == null || clean.hits > old.hits ||
                (clean.hits == old.hits && clean.lastAt > old.lastAt)
            ) kept[key] = clean
        }
        return kept.values.toList()
    }
}

/**
 * 落盘的标注表。整表读入、整表写回，所以**必须走单例**（见 app 层 `StepMarkStore`）。
 */
class StepMarkBook(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis
) {

    private val lock = Any()
    private val notes = LinkedHashMap<String, StepMarkNote>()

    init {
        load()
    }

    /**
     * 标一步。同键累加次数、刷新最近时间；时钟回拨时 `lastAt` 取较大值（不把记录改旧）。
     *
     * @return 更新后的记录；空键返回 null（不写盘）。
     */
    fun record(key: String, at: Long = now()): StepMarkNote? {
        val k = key.trim()
        if (k.isEmpty() || '#' !in k) return null
        val updated = synchronized(lock) {
            val old = notes[k]
            val note = if (old == null) {
                StepMarkNote(
                    key = k,
                    tool = PitDigest.site(k).tool,
                    hits = 1,
                    firstAt = at,
                    lastAt = at
                )
            } else {
                old.copy(
                    tool = old.tool.ifEmpty { PitDigest.site(k).tool },
                    hits = old.hits + 1,
                    lastAt = maxOf(old.lastAt, at)
                )
            }
            notes[k] = note
            prune(at)
            trimToLimit()
            note
        }
        persist()
        return updated
    }

    /** 某一步是否被标过（审批卡 / 页面查；过期的不返回）。 */
    fun latestAt(key: String, at: Long = now()): StepMarkNote? = synchronized(lock) {
        notes[key.trim()]?.takeIf { !expired(it, at) }
    }

    /** 全量（未过期），最近的在前。 */
    fun snapshot(at: Long = now()): List<StepMarkNote> = synchronized(lock) {
        notes.values
            .filter { !expired(it, at) }
            .sortedWith(compareByDescending<StepMarkNote> { it.lastAt }.thenByDescending { it.hits })
    }

    fun size(): Int = synchronized(lock) { notes.size }

    /** 清空（用户在「没做的事」页点清掉标注时用）。 */
    fun clear() {
        synchronized(lock) { notes.clear() }
        persist()
    }

    /* ------------------------------ 内部实现 ------------------------------ */

    /** 过期：超过 [StepMark.KEEP_MS] 没再被标就丢掉。时钟回拨时差值非正 → 不算过期。 */
    private fun expired(n: StepMarkNote, at: Long): Boolean = at - n.lastAt > StepMark.KEEP_MS

    private fun prune(at: Long) {
        notes.entries.removeAll { expired(it.value, at) }
    }

    /** 容量保护：淘汰「次数最少且最久没出现」的。 */
    private fun trimToLimit() {
        while (notes.size > StepMark.MAX_MARKS) {
            val victim = notes.values
                .minWithOrNull(compareBy<StepMarkNote> { it.hits }.thenBy { it.lastAt })
                ?.key
                ?: return
            notes.remove(victim)
        }
    }

    private fun load() {
        val text = AtomicJsonFile.readWithBackupOrNull(file) {
            StepMark.decodeOrNull(it) != null
        }
        synchronized(lock) {
            notes.clear()
            StepMark.decode(text).forEach { notes[it.key] = it }
        }
    }

    private fun persist() {
        // 不按当前时刻过滤：写盘写全内存表，免得跨过保留期那一刻把整表写成空文件。
        val payload = runCatching {
            StepMark.encode(synchronized(lock) { notes.values.toList() })
        }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }
}
