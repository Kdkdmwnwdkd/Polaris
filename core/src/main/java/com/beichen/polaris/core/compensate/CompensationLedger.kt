package com.beichen.polaris.core.compensate

import com.beichen.polaris.core.io.AtomicJsonFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 清单里的一条记录（落盘形态）。
 *
 * 字段与 [Compensation.Entry] 一一对应，只多一个 [hits]：同一回合里连点两次同一个
 * 按钮（审批重试很常见），记两条会让用户以为真转了两笔。合并后写「×2」。
 *
 * **不抹数字**：`subject` 里带着「转给张三 200 元」这种原文。与坑图相反——
 * 坑图抹数字是为了让同一屏归一，这里抹数字会把两笔钱合成一笔。
 */
@Serializable
data class Note(
    val rule: String,
    val label: String,
    val subject: String,
    val how: String,
    val who: String,
    val at: Long,
    val deadlineAt: Long,
    val hits: Int = 1,
    /** 用户自己登记「已经追回多少」（分）。0 = 没登记过；见 [CompensationPartial]。 */
    val doneCents: Long = 0,
    /** 登记过几次（页面显示「分 N 次记的」）；0 = 没登记过。 */
    val doneTimes: Int = 0,
    /** 标记「全部撤回」的时刻；0 = 未结清。 */
    val settledAt: Long = 0
)

/**
 * 「出了设备边界的事」的账本（总表 §11.20.5 的第二样：事后清单）。
 *
 * ## 为什么要落盘，而不是只活在内存里
 *
 * 出边界的动作，用户往往**过一会儿才想起来要撤**：跑完一轮去干别的，回来才问
 * 「刚才那笔能不能退」。只存内存的话，切后台被系统杀掉就整份没了——而这条清单
 * 的全部价值就在于「事后」。
 *
 * ## 为什么保留期比 TTL 长一天
 *
 * 最长的窗口是转账 24 小时。清单再留 24 小时，是为了让用户第二天还能看到
 * 「已经过期，只能协商」——**过期记录也有用**：它回答「我到底做没做过这件事」。
 * 直接从列表消失，用户会以为记录丢了（与判据库「过期的不删只标」同一条）。
 *
 * ## 为什么不进备份
 *
 * 这里存的是**单号、金额、对方名字**。备份包是要传网盘的（§11.21.8），
 * 把账单一起寄出去，是拿便利换泄漏。跨设备也不同步：这条清单只对「这台手机
 * 刚才做了什么」有意义。
 */
class CompensationLedger(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis
) {

    private val lock = Any()

    /** 按时间倒序存：最新的在前，界面直接取前 N 条。 */
    private val notes = ArrayList<Note>()

    init {
        load()
    }

    /**
     * 记一批（一个回合的动作）。
     *
     * 合并口径：**同一批里 rule + subject 相同算同一次动作**，只留一条、`hits + 1`，
     * 时间取最早的那次——取最晚会让「还剩 23 小时」说多一分钟，
     * 而多报一分钟正是「用户以为还来得及」的来源。
     *
     * @return 实际新增（合并后）的条数
     */
    fun record(entries: List<Compensation.Entry>, at: Long = now()): Int {
        if (entries.isEmpty()) return 0
        val merged = LinkedHashMap<String, Note>()
        entries.forEach { e ->
            val key = e.rule + "\u0000" + e.subject
            val old = merged[key]
            merged[key] = if (old == null) {
                Note(e.rule, e.label, e.subject, e.how, e.who, e.at, e.deadlineAt)
            } else {
                old.copy(at = minOf(old.at, e.at), hits = (old.hits + 1).coerceAtMost(MAX_HITS))
            }
        }
        synchronized(lock) {
            merged.values.forEach { notes.add(0, it) }
            prune(at)
        }
        persist()
        return merged.size
    }

    /** 全部记录（时间倒序）。界面自己按需要过滤，不做第二套查询语义。 */
    fun snapshot(): List<Note> = synchronized(lock) { notes.toList() }

    /** `since` 之后记了几条——回合小票只用这个数，不需要整份列表。 */
    fun countSince(since: Long): Int = synchronized(lock) { notes.count { it.at >= since } }

    fun size(): Int = synchronized(lock) { notes.size }

    /** 用户在清单页点「清空」。 */
    fun clear() {
        synchronized(lock) { notes.clear() }
        persist()
    }

    /**
     * 登记一笔「部分撤回」（§11.20.5）。
     *
     * 定位键是 `at + rule`：同一批里同一条会被合并（只留最早那次），`at` 在一次
     * 合并后唯一；再加 `rule` 防止两条不同规则碰巧同毫秒。
     * 找不到这一条（被清空 / 过了 48 小时 / 键不对）时拒绝，不凭空造一条。
     */
    fun partial(at: Long, rule: String, input: String, atNow: Long = now()): CompensationPartial.Outcome {
        val cur = synchronized(lock) { notes.firstOrNull { it.at == at && it.rule == rule } }
            ?: return CompensationPartial.Outcome(null, "找不到这一条（可能已被清空或过了 48 小时）")
        val out = CompensationPartial.add(cur, input, atNow)
        val next = out.note ?: return out
        val swapped = synchronized(lock) {
            val idx = notes.indexOfFirst { it.at == at && it.rule == rule }
            if (idx < 0) false else {
                notes[idx] = next
                true
            }
        }
        if (!swapped) return CompensationPartial.Outcome(null, "这一条已经不在了")
        persist()
        return out
    }

    /** 标记「全部撤完」。 */
    fun settle(at: Long, rule: String, atNow: Long = now()): CompensationPartial.Outcome {
        val cur = synchronized(lock) { notes.firstOrNull { it.at == at && it.rule == rule } }
            ?: return CompensationPartial.Outcome(null, "找不到这一条（可能已被清空或过了 48 小时）")
        val out = CompensationPartial.settle(cur, atNow)
        val next = out.note ?: return out
        val swapped = synchronized(lock) {
            val idx = notes.indexOfFirst { it.at == at && it.rule == rule }
            if (idx < 0) false else {
                notes[idx] = next
                true
            }
        }
        if (!swapped) return CompensationPartial.Outcome(null, "这一条已经不在了")
        persist()
        return out
    }

    /** 清掉用户自己记的进度（原始动作记录不动）。返回是否找到了这一条。 */
    fun resetPartial(at: Long, rule: String): Boolean {
        val swapped = synchronized(lock) {
            val idx = notes.indexOfFirst { it.at == at && it.rule == rule }
            if (idx < 0) false else {
                notes[idx] = CompensationPartial.reset(notes[idx])
                true
            }
        }
        if (swapped) persist()
        return swapped
    }

    /**
     * 过期清理 + 容量上限。
     *
     * 上限淘汰「最老的」而不是「过期最久的」：一条今天的、没有确定期限的记录
     * （比如付款）比三天前的转账更值得留着核对。
     */
    private fun prune(at: Long) {
        notes.removeAll { isExpired(it, at) }
        while (notes.size > MAX_NOTES) {
            notes.removeAt(notes.lastIndex)
        }
    }

    /**
     * 什么时候可以丢掉一条。
     *
     * 基础保留 [KEEP_MS]（48 小时，覆盖内置最长窗口 24 小时 + 次日回看）；
     * 用户自己写的期限可能长于 48 小时（§11.20.5 自定义补偿路径，最长 30 天），
     * 这时按「到期后再留一天」算——否则一条 7 天可退的记录会在第 3 天被删掉，
     * 用户还没来得及去撤就查不到了。
     */
    private fun isExpired(n: Note, at: Long): Boolean {
        val until = if (n.deadlineAt > n.at + KEEP_MS) {
            n.deadlineAt + AFTER_DEADLINE_MS
        } else {
            n.at + KEEP_MS
        }
        return at > until
    }

    private fun load() {
        val parsed = runCatching {
            if (file.exists()) json.decodeFromString<List<Note>>(file.readText()) else null
        }.getOrNull() ?: return
        synchronized(lock) {
            notes.clear()
            notes.addAll(parsed.sortedByDescending { it.at })
            prune(now())
        }
    }

    /** 原子写；写失败不让主流程崩（记不住一条清单，远没有把对话打挂严重）。 */
    private fun persist() {
        val payload = runCatching { json.encodeToString(snapshot()) }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }

    companion object {
        /** 保留 48 小时：最长内置窗口 24 小时 + 一天，够用户第二天回来看。 */
        const val KEEP_MS: Long = 48L * 60 * 60 * 1000

        /** 自定义期限超过 48 小时时，到期后再留一天（与内置转账的「过期后仍可回看」同一条）。 */
        const val AFTER_DEADLINE_MS: Long = 24L * 60 * 60 * 1000

        /** 上限。比坑图（200）小得多：这是「这台手机刚才做了什么」，不是长期经验。 */
        const val MAX_NOTES = 40

        /** 同一次动作被合并的最多显示次数。再多就是异常重试，写「×9」没有信息量。 */
        const val MAX_HITS = 9

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }
    }
}
