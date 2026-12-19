package com.beichen.polaris.core.agent

/**
 * §11.19.3 意图回声第二格：动手前那一句「我要做的是…」的账本。
 *
 * ## 它补的是哪一类失败
 *
 * 不确定度预算抓不到「一路顺风，但目标理解错了」：用户说「退掉那个」，它退了另一个；
 * 每步界面都变了，谓词也在翻真，但对象错了。所以动手前先用一句话复述要做的事——
 * 「我要退的是【订单 20261127001，￥89，未发货】」——摊开给用户看。
 *
 * 这不是问（问要等回复），是摊开（只给一个停的机会）。所以只记录、不拦任何调用，
 * 也不改审批与执行判定。
 *
 * ## 三条口径
 *
 * - **一句一行**：换行与连续空白压成一个空格；空句不收（`Outcome.Empty`），不写账本；
 *   超长截到 [MAX_CHARS] 字（截断留 `…`），别把整段贴进过程流。
 * - **同回合改口**：本回合再记一句 → 覆盖这一回合那一条（账本仍是一条，`firstInTurn = false`），
 *   不给同一回合堆一串重复条目。
 * - **回合只清指针、账本留着**：[reset] 清的是「本回合的当前意图」（与 `TaskDeadline`、`ActivePlaybook`
 *   同批在 `runTurn` 入口调），账本 `entries` 跨回合累积（最多 [MAX_ENTRIES] 条，超出丢最老的）。
 *   账本不进备份、不落盘——进程内。
 */
object IntentLedger {

    /** 一句意图的上限字数：再长就不是「一句话」了，过程流也放不下。 */
    const val MAX_CHARS: Int = 120

    /** 账本上限：只留最近的 N 条，超出丢最老的。 */
    const val MAX_ENTRIES: Int = 30

    /** 账本里的一条：序号（从 1 起、跨回合不重置）、句子、记录时刻（单调钟毫秒）。 */
    data class Entry(val seq: Int, val text: String, val atMonoMs: Long)

    /** 记一句的结果（只有「摊开了」与「空话不收」两种）。 */
    sealed interface Outcome {
        /** 已记下：[firstInTurn] = true 是本回合第一条；false 是同回合改口（覆盖了那条）。 */
        data class Echoed(val entry: Entry, val firstInTurn: Boolean) : Outcome

        /** 空句 / 全空白：不收，账本与当前都不动。 */
        data object Empty : Outcome
    }

    private val entries = ArrayList<Entry>()

    /** 本回合在账本里的那一条 seq；-1 = 本回合还没摊开。只清它不等于清账本。 */
    private var currentSeq: Int = -1

    private var nextSeq: Int = 1

    /**
     * 把模型给的句子归一成「一行」：去首尾空白、换行/连续空白压成一个空格。
     * 空白 → null（空话不收）；超长截到 [MAX_CHARS] 字，截断留 `…`。
     */
    fun normalize(raw: String): String? {
        val one = raw.trim().replace(Regex("[\\s\\u3000]+"), " ")
        if (one.isEmpty()) return null
        return if (one.length <= MAX_CHARS) one else one.take(MAX_CHARS - 1) + "…"
    }

    /**
     * 记一句「我要做的是…」。
     *
     * @param nowMonoMs 当前单调钟（`Monotonic.nowMs()`）
     * @param raw 模型写的那句话
     */
    @Synchronized
    fun record(nowMonoMs: Long, raw: String): Outcome {
        val text = normalize(raw) ?: return Outcome.Empty
        if (currentSeq >= 0) {
            val i = entries.indexOfFirst { it.seq == currentSeq }
            if (i >= 0) {
                val e = entries[i].copy(text = text, atMonoMs = nowMonoMs)
                entries[i] = e
                return Outcome.Echoed(e, firstInTurn = false)
            }
        }
        val e = Entry(nextSeq++, text, nowMonoMs)
        entries.add(e)
        currentSeq = e.seq
        while (entries.size > MAX_ENTRIES) entries.removeAt(0)
        return Outcome.Echoed(e, firstInTurn = true)
    }

    /** 本回合当前摊开的那句（没摊开 / 清了指针 → null）。 */
    @Synchronized
    fun current(): String? = entries.firstOrNull { it.seq == currentSeq }?.text

    /** 账本快照（最近 [MAX_ENTRIES] 条，按记录先后）。 */
    @Synchronized
    fun entries(): List<Entry> = entries.toList()

    /**
     * 回合入口清场：只清「本回合的当前意图」指针，**不清账本**。
     *
     * 供 [com.beichen.polaris.AppGraph.resetAll]（统一清场）与 `RealAgentLoop.runTurn`
     * （每回合入口）调用：意图句只管这一回合——下一回合再 record 会新起一条；
     * 上一回合的句子留在账本里（账本不清，这是「账本」与「本回合指针」的分工）。
     */
    fun reset() {
        synchronized(this) { currentSeq = -1 }
    }

    /** 整本清掉（清空入口 / 测试隔离用；`runTurn` 入口不调它）。 */
    @Synchronized
    fun clear() {
        entries.clear()
        currentSeq = -1
        nextSeq = 1
    }
}
