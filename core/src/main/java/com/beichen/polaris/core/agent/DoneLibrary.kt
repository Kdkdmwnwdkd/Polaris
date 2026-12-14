package com.beichen.polaris.core.agent

import com.beichen.polaris.core.pit.PitSite
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 一条「做完这类事，屏幕上应该长什么样」的记录（总表 §11.21.8 ①：判据可携带）。
 *
 * @param task 任务类 id（见 [DoneLibrary.TASKS] 的键），不是用户原话
 * @param lines 判据原文（已抹掉订单号一类的变量，见 [DoneLibrary.portable]）
 * @param hits 这类事在这台机器上核过几次
 * @param lastAt 最近一次核过的时刻
 */
@Serializable
data class DoneNote(
    val task: String,
    val lines: List<String>,
    val hits: Int = 1,
    val lastAt: Long = 0
)

/**
 * 完成判据库：把上一轮做成的 [DoneCriteria] 按**任务类**存起来，下次提计划时当提示。
 *
 * ## 它补的是哪一段
 *
 * 上一轮让判据成了数据对象（写得出、判得了），但它跟计划同生命周期——计划一清，
 * 判据就没了。总表说「判据可以带过去」，指的不是序列化，是**归属**：要说清
 * 「这条判据属于什么」，才谈得上攒、带、再拿出来用。
 *
 * ## 为什么键是任务类，不是 App
 *
 * 坑图的键是「包名 + 页面」，因为它**在执行那一刻**记、也在执行那一刻查——
 * 那时前台就是被操作的 App。判据库不一样，它要**在提计划时**给用户看，
 * 而那一刻用户正看着北辰的对话页：前台永远是北辰自己（[PitSite.withoutOwner]
 * 会把它抹成空串）。硬用 App 键，查到的永远是空表——**功能齐全、一条都不响**，
 * 正是本项目最怕的那种坏法。
 *
 * 换一个键也不成立：任务没有 id，模型每次措辞都不同，按摘要哈希跨设备对不上。
 *
 * 剩下唯一稳定又不依赖前台的归属是**任务类**：退款、付款、卸载、删除、注销、
 * 外发、安装。它由计划的**动词**判出来，跨 App、跨设备都成立——「退款做完是
 * 退款成功」这件事不因为换了个 App 而改。这也正是总表那张表的第一列：
 * 「完成判据的写法」能共享，「具体路径」要重学。
 *
 * ## 为什么只当提示，不当判据
 *
 * 任务类比「这件事」粗：付款和退款都落在 `pay`/`refund` 里，但同一个任务类下的
 * 验收句子未必一样（微信说「退款成功」，某些商城说「退款申请已提交」）。
 * 拿库里的话**直接当本次判据**，等于用上一次的证据宣布这一次完成——那不是
 * 省事，是伪造完成。
 *
 * 所以这条边界必须落在**代码结构**上，而不是一句承诺：本库的输出只进
 * `PlanBroker.Plan.hint`（卡片上的一行灰字），永远不拼进 [DoneCriteria.judge]
 * 的判据列表。判据列表只有一个来源：本次计划里写的 `expect`。
 *
 * ## 什么才算「学会」
 *
 * 只有**全部核过**的回合才记（`met == total && total > 0`）。没过、没法核的回合
 * 记的是「这次没做成」，把它存成「做完的样子」是本末倒置。
 *
 * ## 入库前先抹变量
 *
 * 判据里会带用户数据：`出现：尾号 8823 的卡已付款`、`出现：订单 20261127001 已退款`。
 * 库跟着备份走，等于把含个人信息的句子搬来搬去。所以入库前逐行走
 * [PitSite.scrub]（≥4 位数字与整串金额/日期抹成 `#`）——与坑图同一个口径，
 * 不另写一套正则。
 *
 * 纯函数、零 Android：归属、合并、过期都能在 JVM 上直接测。
 */
object DoneLibrary {

    /** 库最多留几条任务类（现在是七类，留余量给以后加）。 */
    const val MAX_NOTES = 24

    /** 一条记录最多存几条判据。 */
    const val MAX_LINES = 5

    /** 单条判据的字符上限（抹完变量之后再截）。 */
    const val MAX_LINE = 60

    /** 提示里最多显示几条，其余写「还有 N 条」。 */
    const val SHOW_LINES = 3

    /**
     * 多久之内算「还新鲜」。
     *
     * 超过就不提示，但仍然留在库里：App 的提示语会随版本改，半年前的「退款成功」
     * 现在可能是「退款已到账」。宁可不提，也不要让用户拿一句过时的话当依据。
     */
    const val KEEP_DAYS = 180L

    /** 次数上限。见 `PitPortability.MAX_HITS`：只用于排序，溢出会让比较反号。 */
    const val MAX_HITS = 100_000

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /**
     * 任务类词表：id → 判词。
     *
     * 三张表的分工别混：`Effects` 说「会顺带弄坏什么」，`Rehearsal` 说「要不要停下来问」，
     * 这张表说「这类事做完长什么样」。前两张按**后果的严重度**分档，粒度细到单个按钮
     * （「确认」也算资金词）；这里要的是**任务类别**，粗到一类事一句话，所以单独一张。
     *
     * 宁可窄：判错的提示会让用户学会忽略全部提示，而漏判只是少提一句。
     */
    private val TASKS: List<Pair<String, List<String>>> = listOf(
        // 「退掉」是口语里最常见的那个说法（「把这单退掉」），少了它就等于只认书面语。
        "refund" to listOf("退款", "退货", "退单", "退钱", "退差价", "退掉"),
        "pay" to listOf("付款", "支付", "转账", "结账", "下单", "充值", "缴费"),
        "uninstall" to listOf("卸载"),
        "delete" to listOf("删除", "清空", "移除"),
        "account" to listOf("注销", "解绑", "退订", "销户"),
        "send" to listOf("发送", "转发", "分享", "发布", "评论", "投稿"),
        "install" to listOf("安装")
    )

    /** 提示里怎么说这类事（用户看得懂的话，不是内部 id）。 */
    private val LABELS: Map<String, String> = mapOf(
        "refund" to "退款",
        "pay" to "付款",
        "uninstall" to "卸载",
        "delete" to "删除",
        "account" to "注销或解绑",
        "send" to "外发内容",
        "install" to "安装"
    )

    private val DAY = DateTimeFormatter.ofPattern("MM-dd")

    /** 这个 id 是不是表里的任务类。备份文件是外部输入，脏 id 直接丢。 */
    fun isTask(id: String): Boolean = LABELS.containsKey(id)

    /**
     * 这类事的中文说法（「退款」而不是 `refund`）。
     *
     * 公开出来是给判据库页面用的：界面与提示里说的必须是**同一句话**——界面写「退款」、
     * 提示写「refund」，用户会以为是两样东西。所以表只留一张，界面来取，不另抄一份。
     *
     * 未知 id 原样返回：它来自磁盘（备份文件、老版本写的），我们不会为它崩，
     * 但也不假装认识它。
     */
    fun label(task: String): String = LABELS[task] ?: task

    /**
     * 这条记录还在「值得提示」的期内吗。
     *
     * **界面与 [hint] 必须共用这一处**：一处说「还在提示」、另一处不提示，用户会以为
     * 界面在骗他，从此不再信这一页。分成两份判定迟早走偏，所以只留一份。
     */
    fun fresh(note: DoneNote, now: Long): Boolean {
        val last = note.lastAt.coerceAtMost(now)
        // lastAt <= 0 只可能来自损坏的文件：算出来是 1970 年，按「过期」处理。
        if (last <= 0L) return false
        return now - last <= KEEP_DAYS * DAY_MS
    }

    /**
     * 从计划的文字里判任务类（`summary + steps` 拼起来传进来即可）。
     *
     * 返回按「命中词长度降序」排的前两个：长词更具体（「退差价」比「退款」窄），
     * 而两个以上说明这句话同时在说几件事，再用下去就是猜。
     *
     * **一步都不命中就返回空表**——不猜、不兜底。空表意味着「这类事没见过」，
     * 与「见过但没记」在消费方同样是「不提示」，不必区分。
     */
    fun tasks(text: String): List<String> {
        val t = norm(text)
        if (t.isEmpty()) return emptyList()
        val hits = ArrayList<Pair<String, Int>>(2)
        for ((id, words) in TASKS) {
            val longest = words.filter { t.contains(it) }.maxOfOrNull { it.length } ?: continue
            hits += id to longest
        }
        return hits.sortedByDescending { it.second }.take(2).map { it.first }
    }

    /**
     * 记一次「做成」。
     *
     * 同一条任务类已有记录时**用新的判据替换旧的**、次数加一：App 改版后旧的
     * 「退款成功」可能已经变成「退款已到账」，最新一次成功更接近现在的样子。
     * 次数留着的用途是排序——同一个类反复核过，说明它稳。
     *
     * @param tasks 由 [tasks] 从本次计划判出；空表时原样返回（不可归属的不入库）
     * @param lines 本次判据的原文（未抹变量，本函数负责）
     */
    fun remember(notes: List<DoneNote>, tasks: List<String>, lines: List<String>, now: Long): List<DoneNote> {
        val clean = portable(lines)
        if (clean.isEmpty() || tasks.isEmpty()) return notes
        val out = ArrayList<DoneNote>(notes.size + 1)
        out += notes.filter { it.task !in tasks }
        for (t in tasks.distinct()) {
            if (!isTask(t)) continue
            val old = notes.firstOrNull { it.task == t }
            out += if (old == null) {
                DoneNote(task = t, lines = clean, hits = 1, lastAt = now)
            } else {
                old.copy(
                    lines = clean,
                    hits = (old.hits.toLong() + 1).coerceAtMost(MAX_HITS.toLong()).toInt(),
                    // 时钟回拨时不能把记录改旧：与坑图合并同一条纪律。
                    lastAt = maxOf(old.lastAt, now)
                )
            }
        }
        return out.sortedByDescending { it.lastAt }.take(MAX_NOTES)
    }

    /**
     * 查这次该提示什么：命中任务类里**最近核过**的那条；并列时取次数多的。
     *
     * 不做「由细到粗」的回退——任务类没有层级，退一步就是另一类任务，
     * 那就成了指错门牌（与坑图「永不跨 App」同一条理由）。
     */
    fun find(notes: List<DoneNote>, tasks: List<String>): DoneNote? {
        if (tasks.isEmpty()) return null
        return notes.filter { it.task in tasks }
            .maxWithOrNull(compareBy({ it.lastAt }, { it.hits }))
    }

    /**
     * 给计划卡片的那一行灰字；没有可提示的返回 null（卡片上不出现这块）。
     *
     * 三句话缺一不可：
     *  - **归哪一类**（「退款这类事」）——用户才知道这提示是不是在说他现在要做的事；
     *  - **什么时候**（`12-11`）——App 改版后旧提示会失真，日期是唯一的线索；
     *  - **不是本次判据**——这是本库存在的全部边界，写在文案里让用户也看得见。
     */
    fun hint(note: DoneNote?, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? {
        val n = note ?: return null
        if (n.lines.isEmpty()) return null
        if (!fresh(n, now)) return null
        val last = n.lastAt.coerceAtMost(now)
        val day = Instant.ofEpochMilli(last).atZone(zone).format(DAY)
        val shown = n.lines.take(SHOW_LINES).joinToString("；")
        val more = if (n.lines.size > SHOW_LINES) "（还有 ${n.lines.size - SHOW_LINES} 条）" else ""
        val label = label(n.task)
        return "上次做${label}这类事，做完时是这样的（$day）：$shown$more。" +
            "仅供参考——换一个 App 提示语可能不一样，这不是本次判据。"
    }

    /**
     * 入库前的整理：抹变量、去重、截断。
     *
     * 顺序是「先抹再截」：先截会把 `订单 20261127001 已退款` 剪成半截数字，
     * 抹不干净反而更像真的。
     */
    fun portable(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        val seen = HashSet<String>(lines.size)
        for (raw in lines) {
            // 复用坑图那套「抹变量」的规则（金额 / 日期 / 时刻 / ≥4 位数字）。长度传 MAX_VALUE：
            // 截断留在下面显式做，这样「被截过」看得见（末尾有「…」）——scrub 自己截会静默剪半句。
            val scrubbed = PitSite.scrub(raw, Int.MAX_VALUE).trim()
            if (scrubbed.isEmpty()) continue
            val line = if (scrubbed.length > MAX_LINE) scrubbed.take(MAX_LINE - 1) + "…" else scrubbed
            if (seen.add(line)) out += line
            if (out.size >= MAX_LINES) break
        }
        return out
    }

    /**
     * 把另一台机器学会的并进来（备份恢复）。
     *
     * **合并**而不是覆盖：两台机器各自攒的「这类事做完长什么样」是经验，
     * 不是同一份文档的两个副本。与坑图同一条理由（见 `PitPortability`）。
     */
    fun merge(local: List<DoneNote>, incoming: List<DoneNote>, now: Long): List<DoneNote> {
        val merged = LinkedHashMap<String, DoneNote>(local.size)
        local.forEach { if (isTask(it.task)) merged[it.task] = normalize(it, now) }
        for (raw in incoming) {
            if (!isTask(raw.task)) continue
            val inc = normalize(raw, now)
            val cur = merged[inc.task]
            if (cur == null) {
                merged[inc.task] = inc
            } else {
                // 判据跟「时间更新的那一边」走：这次的 App 改版之后，旧句子就不准了。
                val newer = if (inc.lastAt >= cur.lastAt) inc else cur
                merged[inc.task] = cur.copy(
                    lines = newer.lines,
                    hits = (cur.hits.toLong() + inc.hits).coerceAtMost(MAX_HITS.toLong()).toInt(),
                    lastAt = maxOf(cur.lastAt, inc.lastAt)
                )
            }
        }
        return merged.values.sortedByDescending { it.lastAt }.take(MAX_NOTES)
    }

    /**
     * 时间与次数的归一（外部数据入口）。
     *
     * - 未来的 [DoneNote.lastAt] 夹到 [now]：对方时钟快几天是常态，不夹的话
     *   提示里会出现「上次做退款是明天」；
     * - 次数夹到 `[1, MAX_HITS]`：0 或负数只可能来自损坏文件。
     */
    fun normalize(n: DoneNote, now: Long): DoneNote = n.copy(
        lines = portable(n.lines),
        hits = n.hits.coerceIn(1, MAX_HITS),
        lastAt = if (n.lastAt > now) now else n.lastAt.coerceAtLeast(0)
    )

    private fun norm(raw: String): String = raw.lowercase().replace(Regex("""\s+"""), "")
}
