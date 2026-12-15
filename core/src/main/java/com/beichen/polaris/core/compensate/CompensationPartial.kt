package com.beichen.polaris.core.compensate

/**
 * 同一笔的「部分撤回」（总表 §11.20.5 仍未做项）。
 *
 * ## 为什么需要它
 *
 * 补偿清单原来只有「动作发生过」与「路线图」：转账 200 元、还能撤 24 小时。
 * 可用户照着做的时候，现实往往是**一部分一部分**回来的——对方先退回 150，
 * 还剩 50 没着落；订单三件退了一件。清单再看时还是原来那一条，用户分不清
 * 「我撤到哪了」，同名的记录一多更会重复跑去申请。
 *
 * 所以这里给每条记录加一本**用户自己填的帐**：已追回多少、分几次、是否结清。
 *
 * ## 为什么不让系统自动判定「撤回了」
 *
 * 清单不知道钱到没到账，也不知道对方点没点收款。把「用户点了申请退款」记成
 * 「已撤回」就是替用户做了一个他还没确认的事实——那是这一页最伤人的错法：
 * 用户以为追回来了，不再去查。所以进度**只由用户登记**，文案里写明
 * 「你自己记的」，且写明「北辰不会去核对」。
 *
 * ## 五条口径，各对一种「不报错、只是账记错了」的坏法
 *
 * 1. **不四舍五入**。输入最多两位小数，第三位直接拒——用户填 1.999 被悄悄
 *    记成 2.00，是改他的数字（与 §11.20.5「不抹数字」同一条）。
 * 2. **0 与负数不是一笔追回**。「撤了 0 元」写进账没有信息量，只会让状态
 *    从「未处理」变成「部分撤回」，看起来像有进展。
 * 3. **超额拒绝，不截断**。总额 200 已记 150，再记 80 直接拒并说「最多还能记
 *    50 元」；悄悄截成 200 会让用户以为退回了 230。
 * 4. **认不出总额就不设上限，也不除百分比**。总额只从用户点中的原文里找
 *    带货币标记的数字（`200 元` / `¥89.9`），找不到就是未知——不编一个
 *    「已完成 0%」。
 * 5. **结清后不能再加、撤完自动结清**。累计恰好等于总额即结清；结清后再记
 *    直接拒并指路「先清掉登记」——否则「已撤完」的条还能继续往上加，
 *    读起来自相矛盾。
 *
 * 纯函数、零 Android。
 */
object CompensationPartial {

    /** 单笔可记金额上限（分）：9,999,999.99 元。防手滑输入一长串数字。 */
    const val MAX_CENTS: Long = 999_999_999L

    /** 同一笔最多记多少次，再多也只是重复点击。 */
    const val MAX_TIMES: Int = 9

    /** 一条记录的进度状态。 */
    enum class Stage {
        /** 还没登记过任何追回。 */
        NONE,

        /** 记过一部分，还没结清。 */
        PARTIAL,

        /** 已标记全部撤回（或累计恰好等于总额）。 */
        DONE
    }

    /**
     * 一次登记的结果。
     *
     * [note] 为 null 表示**拒绝**，账本一个字都不动；[message] 是给用户的那句话
     * （成功时也是它，用来 Toast；拒绝时是原因与下一步）。
     */
    data class Outcome(val note: Note?, val message: String) {
        val ok: Boolean get() = note != null
    }

    /**
     * 把用户填的金额解析成「分」。
     *
     * 接受：`150`、`150.5`、`150.50`、`¥150`、`150 元`、`1,200`（千分位必须是
     * 三位一组）。拒绝：空、非数字、负数、0、三位及以上小数、超过上限、乱放的逗号。
     * 一律返回 null——调用方据此拒收并提示，不做任何「尽量理解」。
     */
    fun parseCents(input: String): Long? {
        var s = input.trim().replace(" ", "")
        if (s.startsWith("¥") || s.startsWith("￥")) s = s.substring(1)
        if (s.endsWith("元")) s = s.dropLast(1)
        if (s.isEmpty()) return null
        val plain = if (s.contains(',')) {
            // 千分位：只认 1,200 / 12,345.60 这种三位分组；1,20 不是钱数。
            if (!Regex("""^\d{1,3}(,\d{3})+(\.\d{1,2})?$""").matches(s)) return null
            s.replace(",", "")
        } else {
            s
        }
        if (!Regex("""^\d+(\.\d{1,2})?$""").matches(plain)) return null
        val parts = plain.split(".")
        val yuan = parts[0].toLongOrNull() ?: return null
        if (yuan > MAX_CENTS / 100) return null
        val frac = if (parts.size > 1) parts[1].padEnd(2, '0').toLong() else 0L
        val cents = yuan * 100 + frac
        return if (cents in 1..MAX_CENTS) cents else null
    }

    /** 后缀金额：`200 元` / `3 块`。前面不能紧跟数字或小数点，避免从长串里截出半截。 */
    private val SUFFIX_AMOUNT = Regex("""(?:^|[^0-9.,])(\d[\d,]*(?:\.\d{1,2})?)\s*(?:元|块)""")

    /** 前缀金额：`¥89.9` / `￥1,200`。 */
    private val PREFIX_AMOUNT = Regex("""[¥￥]\s*(\d[\d,]*(?:\.\d{1,2})?)""")

    /**
     * 从用户点中的原文里认这笔的总额（分）；认不出返回 0（= 未知，不是 0 元）。
     *
     * **宁可不认，也不猜**：只认紧挨货币标记（`元` / `块` / `¥` / `￥`）的数字；
     * 原文里有多个时取最靠后的那个（通常是结论金额）。`转账给张三` / `订单 2026-12-15`
     * 这类没有货币标记的一律未知——拿订单号当金额比不设上限更坏。
     */
    fun totalCentsOf(subject: String): Long {
        if (subject.isBlank()) return 0L
        val found = ArrayList<Pair<Int, Long>>()
        SUFFIX_AMOUNT.findAll(subject).forEach { m ->
            parseCents(m.groupValues[1])?.let { found.add(m.range.first to it) }
        }
        PREFIX_AMOUNT.findAll(subject).forEach { m ->
            parseCents(m.groupValues[1])?.let { found.add(m.range.first to it) }
        }
        return found.maxByOrNull { it.first }?.second ?: 0L
    }

    /** 分 → 人话金额：整元不带小数，其余两位小数（`150.50`）。 */
    fun yuan(cents: Long): String {
        val v = cents.coerceAtLeast(0L)
        val y = v / 100
        val f = v % 100
        return if (f == 0L) y.toString() else "$y.${f.toString().padStart(2, '0')}"
    }

    /** 一条记录当前处在哪一步。 */
    fun stage(note: Note): Stage = when {
        note.settledAt > 0L -> Stage.DONE
        note.doneCents > 0L || note.doneTimes > 0 -> Stage.PARTIAL
        else -> Stage.NONE
    }

    /**
     * 登记一笔追回。
     *
     * 满额时自动结清（`settledAt = atNow`）——用户已经填到原文写的那个数，
     * 再让他多点一次「全部撤完」是多余的；总额未知时永远不自动结清，
     * 因为无从判断「全部」是多少。
     */
    fun add(note: Note, input: String, atNow: Long): Outcome {
        if (note.settledAt > 0L) {
            return Outcome(null, "这一笔已经标记全部撤回；记错了先点「清掉登记」再重记")
        }
        val add = parseCents(input)
            ?: return Outcome(null, "金额填得不对：只填数字，最多两位小数（比如 150 或 150.5）")
        val total = totalCentsOf(note.subject)
        val done = note.doneCents.coerceAtLeast(0L)
        if (total > 0L && done + add > total) {
            return Outcome(null, "会超过原金额 ${yuan(total)} 元；这一笔最多还能记 ${yuan(total - done)} 元")
        }
        if (done + add > MAX_CENTS) {
            return Outcome(null, "累计金额太大了，填错了？")
        }
        val next = done + add
        val settled = if (total > 0L && next == total) atNow else 0L
        val updated = note.copy(
            doneCents = next,
            doneTimes = (note.doneTimes + 1).coerceAtMost(MAX_TIMES),
            settledAt = settled
        )
        val msg = if (settled > 0L) {
            "已记下并结清：共追回 ${yuan(next)} 元（你自己记的）"
        } else {
            val tail = if (total > 0L) "，还差 ${yuan(total - next)} 元" else ""
            "已记下追回 ${yuan(add)} 元，累计 ${yuan(next)} 元$tail"
        }
        return Outcome(updated, msg)
    }

    /**
     * 「全部撤完」：用户明确确认这一笔处理完了。
     *
     * 总额已知时把已追回金额补到总额——用户点的就是「全部」，不补会让页面
     * 显示「追回 150 / 共 200」却标着已撤完，自己跟自己打架；总额未知时保留
     * 已记金额，只标结清。
     */
    fun settle(note: Note, atNow: Long): Outcome {
        if (note.settledAt > 0L) return Outcome(null, "已经标记全部撤回了")
        val total = totalCentsOf(note.subject)
        val updated = note.copy(
            doneCents = if (total > 0L) total else note.doneCents.coerceAtLeast(0L),
            settledAt = atNow
        )
        return Outcome(updated, "已标记全部撤回（你自己记的，北辰不会去核对）")
    }

    /** 清掉用户自己记的进度；原始动作记录一个字不动。 */
    fun reset(note: Note): Note =
        note.copy(doneCents = 0L, doneTimes = 0, settledAt = 0L)

    /**
     * 进度那一行字（[Stage.NONE] 为空串，页面不显示这一行）。
     *
     * 每一句都带「你自己记的」：系统没有查过账，不能让这句话读起来像系统核实过的。
     */
    fun progressText(note: Note): String {
        val total = totalCentsOf(note.subject)
        val done = note.doneCents.coerceAtLeast(0L)
        val times = if (note.doneTimes > 1) "分 ${note.doneTimes} 次记的，" else ""
        return when (stage(note)) {
            Stage.NONE -> ""
            Stage.DONE -> when {
                done > 0L -> "已全部撤回：追回 ${yuan(done)} 元（${times}你自己记的）"
                else -> "已标记全部撤回（你自己记的，北辰不会去核对）"
            }
            Stage.PARTIAL -> if (total > 0L) {
                "已记下追回 ${yuan(done)} 元 / 共 ${yuan(total)} 元，还差 ${yuan(total - done)} 元（${times}你自己记的）"
            } else {
                "已记下追回 ${yuan(done)} 元（${times}你自己记的；原文里认不出总额，不设上限）"
            }
        }
    }

    /**
     * 卡片右上角的状态句。
     *
     * 已结清后不再说「还剩 23 小时」——那一句会让刚处理完的用户再跑去一次；
     * 只说「已撤完（你记的）」。其余沿用 [Compensation.statusText]。
     */
    fun headerStatus(note: Note, now: Long): String =
        if (note.settledAt > 0L) "已撤完（你记的）"
        else Compensation.statusText(Compensation.entryOf(note), now)
}
