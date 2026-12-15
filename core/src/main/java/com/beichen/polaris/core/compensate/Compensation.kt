package com.beichen.polaris.core.compensate

import com.beichen.polaris.core.agent.UiDangerWords

/**
 * 边界外动作的补偿路径（总表 §11.20.5）。
 *
 * ## 为什么要有这张表
 *
 * 出事故的时候，用户要的不是「对不起我错了」，而是「**现在还能怎么办**」。
 * 撤销做不了这件事：付款、转账、发消息一旦出设备边界，技术上就撤不回来
 * （§11.20.4：不是「不可逆」，是「可逆性不由我们掌握」）。能给的只有一张
 * 「怎么撤、多久内、找谁」的路线图。
 *
 * ## 与后果预演（[com.beichen.polaris.core.effects.Effects]）的分工
 *
 * 两张表都按文案判，但回答的不是一个问题：
 *
 * | | 后果预演 | 补偿路径 |
 * |---|---|---|
 * | 回答 | 这一步会**顺带**弄坏什么 | 已经做了，**怎么救** |
 * | 时机 | 点之前（审批卡） | 跑完之后（清单） |
 * | 判错代价 | 多一次提示（烦） | 指错门牌（白跑一趟） |
 *
 * 所以这里**不复用** `Effects.RULES` 的词表：那边收的是「有连带影响」的动作
 * （清缓存、卸载也收），这边只收**出了设备边界**的。合并成一张表会让
 * 「清了缓存」也进补偿清单——那不是出边界，那本来就有副本。
 *
 * ## 四条口径，各对一种「说了等于没说」的坏法
 *
 * 1. **没有确定期限就不编一个期限**。只有转账（24 小时未接收自动退回）与
 *    聊天消息（多数 App 给 2 分钟撤回）是写死的规则，其余一律「没有确定期限」。
 *    编一个「30 分钟内可取消」看着专业，用户照着做却可能早就过期。
 * 2. **找谁要具体到一类人**。「联系客服」四个字等于没说——有事找谁，是
 *    「商户 / 平台客服 / 对方 / 银行」，四者互相踢皮球时用户才知道下一步找谁。
 * 3. **过期不是「还能撤」**。倒计时归零后文案必须改口，且不再给「去撤销」的
 *    暗示；这一步做错，用户会点进一个已经没有撤销入口的页面。
 * 4. **不抹数字**。坑图（§11.21.2）把数字抹成 `*` 是为了「同一屏归一」；
 *    这里方向相反：两笔转账是两笔钱，抹掉单号就把它们合成一条，
 *    用户会以为只转了一次——**这是本项目里少数必须保留数字的地方**。
 *
 * ## 与「高危词」的关系
 *
 * 判定输入是**点中的那个控件上的字**，不是工具名（`ui_tap` 只有坐标）。
 * 词表与 [UiDangerWords] 对齐：那边每收一个词，这里必须有归属——
 * 要么是动作（[Coverage.ACT]，必须能给出补偿路径），要么是入口
 * （[Coverage.ENTRY]，点了不产生动作，不记）。**只加词不加归属，测试直接红**。
 *
 * 纯函数、零 Android。
 */
object Compensation {

    /** 转账 / 红包：对方未接收 24 小时自动退回，这是两家都写死的规则。 */
    const val TRANSFER_WINDOW_MS: Long = 24L * 60 * 60 * 1000

    /** 聊天消息撤回窗口。写「多数 App」是因为各家不同（Telegram 给到 48 小时）。 */
    const val MESSAGE_WINDOW_MS: Long = 2L * 60 * 1000

    /** 没有确定期限。用 0 而不是一个大数：后者会在界面上显示成「还剩 68 年」。 */
    const val NO_WINDOW: Long = 0

    /**
     * 一条补偿规则。
     *
     * @param id     规则 id，与坑图的 `code` 同一条约定：稳定、可读、不翻译
     * @param anyOf  主词，命中其一才算。取**最长命中**，`申请退款` 不会报成「付款」
     * @param notWith 排除词，命中任一整条不成立（`付款码` 是入口、`取消支付` 是撤）
     * @param how    怎么撤，一句话说清点哪里。**不许写「联系客服」了事**
     * @param who    找谁：对方 / 商户 / 平台客服 / 银行——踢皮球时用户要知道下一站
     * @param windowMs 多久内有效；[NO_WINDOW] = 没有确定期限（不是「永久」）
     */
    data class Rule(
        val id: String,
        val label: String,
        val anyOf: List<String>,
        val notWith: List<String>,
        val how: String,
        val who: String,
        val windowMs: Long
    )

    /** 清单里的一条：规则 + 当时的对象 + 什么时候发生 + 什么时候失效。 */
    data class Entry(
        val rule: String,
        val label: String,
        val subject: String,
        val how: String,
        val who: String,
        val at: Long,
        val deadlineAt: Long
    )

    /** 还剩多久能撤。三态分开，因为「没有期限」不等于「永久有效」。 */
    enum class State {
        /** 还在窗口内。 */
        OPEN,

        /** 没有确定期限：只能「越早越好」，不许说「还能撤」。 */
        OPEN_ENDED,

        /** 已经过期：文案必须改口，不再暗示还有撤销入口。 */
        EXPIRED
    }

    /** 高危词的归属：是动作，还是只是入口页。 */
    enum class Coverage {
        /** 点了就出边界，必须能给出补偿路径。 */
        ACT,

        /** 入口 / 设置项 / 展示项：点了不产生动作，不记。 */
        ENTRY
    }

    /**
     * 规则表。
     *
     * 只有 `transfer` 与 `message` 有硬期限，其余 [NO_WINDOW]：
     * 宁可说「没有确定期限，越早越好」，也不编一个用户会照着做的数字。
     */
    val RULES: List<Rule> = listOf(
        Rule(
            id = "transfer",
            label = "转账",
            anyOf = listOf("转账", "转帐", "汇款", "发红包", "红包"),
            notWith = listOf("记录", "明细", "规则", "限额", "说明", "怎么", "帮助"),
            how = "对方还没点收款前，在聊天里那张卡片上点「撤销」；已经收了就只能请对方转回，" +
                "没人领的会在 24 小时后自动退回",
            who = "对方；转账平台的客服",
            windowMs = TRANSFER_WINDOW_MS
        ),
        Rule(
            id = "payment",
            label = "付款",
            anyOf = listOf("付款", "支付"),
            // 「密码/码/取消/方式」都是入口或撤，不是付款本身：
            // 点了「付款码」只是打开一个二维码，钱还没出去。
            notWith = listOf("密码", "码", "取消", "方式", "顺序", "设置", "管理", "记录", "账单", "明细", "帮助", "教程", "限额"),
            how = "在 App 的账单或订单里找到这一笔，点「申请退款」；商户不处理就找支付平台申诉",
            who = "商户；支付平台客服",
            windowMs = NO_WINDOW
        ),
        Rule(
            id = "order",
            label = "下单",
            anyOf = listOf("提交订单", "确认订单", "立即购买", "立即下单", "去结算", "购买"),
            notWith = listOf("取消", "记录", "详情", "历史"),
            how = "订单页点「取消订单」（未发货）；已经发货只能走退货，退款到账要等对方收货",
            who = "卖家；平台客服",
            windowMs = NO_WINDOW
        ),
        Rule(
            id = "refund",
            label = "退款",
            anyOf = listOf("退款", "申请退款", "退钱"),
            notWith = listOf("详情", "记录", "进度", "规则", "说明", "怎么"),
            how = "退款是钱往回转，一般不用撤；金额或收款账户填错了要联系商家改，改完可能要重新申请",
            who = "商家",
            windowMs = NO_WINDOW
        ),
        Rule(
            id = "message",
            label = "发出去的内容",
            anyOf = listOf("发送", "发送消息", "群发", "发表", "发布", "发帖"),
            notWith = listOf("验证码", "草稿", "失败", "记录"),
            how = "长按刚发出去的那条点「撤回」（多数聊天 App 只给 2 分钟）；帖子可以删除，" +
                "邮件和表单只能联系对方",
            who = "对方；平台客服",
            windowMs = MESSAGE_WINDOW_MS
        ),
        Rule(
            id = "account",
            label = "账号操作",
            anyOf = listOf("注销账号", "注销账户", "销户", "解绑", "取消授权"),
            notWith = listOf("说明", "规则", "怎么", "帮助"),
            how = "注销多数不可逆，先去 App 的「账号与安全」看有没有撤回注销的入口；" +
                "解绑和取消授权可以回到同一页重新授权",
            who = "平台客服",
            windowMs = NO_WINDOW
        ),
        Rule(
            id = "withdraw",
            label = "提现",
            anyOf = listOf("提现", "取现"),
            notWith = listOf("记录", "规则", "限额", "说明", "帮助"),
            how = "到账前基本不能撤；已经到账只能反向转回，跨行还要多等一天",
            who = "平台客服；银行客服",
            windowMs = NO_WINDOW
        ),
        Rule(
            id = "topup",
            label = "充值 / 还款",
            anyOf = listOf("充值", "还款"),
            notWith = listOf("记录", "明细", "规则", "说明", "帮助", "设置"),
            how = "充值一般不能退，余额还能在 App 里花掉；还款是还欠款，撤不了",
            who = "平台客服",
            windowMs = NO_WINDOW
        ),
        Rule(
            id = "borrow",
            label = "借款",
            anyOf = listOf("借款", "贷款", "分期"),
            notWith = listOf("记录", "规则", "说明", "帮助", "额度", "计算"),
            how = "合同一旦成立不能撤回，只能提前还款；提前还款有的要收手续费",
            who = "平台客服",
            windowMs = NO_WINDOW
        )
    )

    /**
     * 高危词的归属表。**必须覆盖 [UiDangerWords.words] 里的每一个词**，
     * 双向对账写在 `CompensationTest` 里：词表加了词不在这里登记，测试红。
     */
    val COVER: Map<String, Coverage> = buildMap {
        listOf("转账", "转帐", "汇款", "付款", "支付", "确认支付", "立即支付", "去支付", "免密支付")
            .forEach { put(it, Coverage.ACT) }
        listOf("提现", "充值", "借款", "贷款", "分期", "还款", "购买", "立即购买", "确认订单", "提交订单", "去结算", "立即下单")
            .forEach { put(it, Coverage.ACT) }
        // 入口 / 展示：点了只打开一个页面或一个二维码，钱还在。
        listOf("支付密码", "付款码", "扫码付", "收款", "收款码", "收钱码", "余额宝", "零钱通")
            .forEach { put(it, Coverage.ENTRY) }
    }

    /**
     * 判一条动作文案有没有补偿路径。
     *
     * 先看排除词：`付款码` 命中「付款」但含「码」，整条不成立——这是入口。
     * 再取最长命中词，`申请退款` 报「退款」而不是「付款」。
     *
     * [custom] 是用户自己写的补充规则（§11.20.5，`CompensationCustom.toRules` 产出）：
     * **更具体的赢，平手时内置优先**。内置九类照常按最长命中判；自定义只在命中词
     * 严格长于内置命中时才接管（`CompensationCustom.check` 已经拒掉长度不占优的
     * 同名词），所以用户写的「境外支付」能盖过宽泛的「支付」，但写「付款」抢不走内置。
     */
    fun of(text: String, custom: List<Rule> = emptyList()): Rule? {
        val t = text.trim()
        if (t.isEmpty()) return null
        var best: Rule? = null
        var bestLen = 0
        for (rule in RULES) {
            if (rule.notWith.any { t.contains(it) }) continue
            val hit = rule.anyOf.filter { t.contains(it) }.maxOfOrNull { it.length } ?: continue
            if (hit > bestLen) {
                bestLen = hit
                best = rule
            }
        }
        if (custom.isEmpty()) return best
        val norm = normalize(t)
        for (rule in custom) {
            if (rule.notWith.any { norm.contains(it) }) continue
            val hit = rule.anyOf.filter { norm.contains(it) }.maxOfOrNull { it.length } ?: continue
            if (hit > bestLen) {
                bestLen = hit
                best = rule
            }
        }
        return best
    }

    /** 自定义规则的匹配键：小写 + 去掉空白（与 [CompensationCustom] 同一口径）。 */
    internal fun normalize(text: String): String =
        text.trim().lowercase().replace(Regex("""\s+"""), "")

    /**
     * 把一次点击变成清单里的一条。
     *
     * @param subject 点中的那个控件上的字（`确认支付` / `转账给张三`），原样保留——
     *   **不抹数字**：两笔转账是两笔钱，抹掉就合成一条了。
     */
    fun entry(rule: Rule, at: Long, subject: String): Entry = Entry(
        rule = rule.id,
        label = rule.label,
        subject = subject.trim().take(MAX_SUBJECT),
        how = rule.how,
        who = rule.who,
        at = at,
        deadlineAt = if (rule.windowMs == NO_WINDOW) 0L else at + rule.windowMs
    )

    /** 便捷入口：文案判不出规则时返回 null（**不记**，宁缺勿错）。 */
    fun entryOf(text: String, at: Long, custom: List<Rule> = emptyList()): Entry? =
        of(text, custom)?.let { entry(it, at, text) }

    /**
     * 现在还能不能撤。
     *
     * 时钟回拨（记录时刻比现在晚）按「刚开始」处理：给满窗总比说「已过期」安全，
     * 但绝不能让剩余时间超过窗口本身——那会让 `leftText` 说出「还剩 30 小时」。
     */
    fun state(e: Entry, now: Long): State {
        if (e.deadlineAt <= 0L) return State.OPEN_ENDED
        val t = now.coerceAtLeast(e.at)
        return if (t < e.deadlineAt) State.OPEN else State.EXPIRED
    }

    /** 还剩 / 已过期多久；[State.OPEN_ENDED] 返回 null（没有数字可说）。 */
    fun leftMs(e: Entry, now: Long): Long? = when (state(e, now)) {
        State.OPEN -> e.deadlineAt - now.coerceAtLeast(e.at)
        State.EXPIRED -> e.deadlineAt - now.coerceAtLeast(e.at)
        State.OPEN_ENDED -> null
    }

    /**
     * 状态那一句人话。
     *
     * 过期之后**不许**再说「还能撤」：用户会点进一个已经没有撤销入口的页面，
     * 那是这个功能最伤人的一种失败——他知道该撤、却发现自己晚了。
     */
    fun statusText(e: Entry, now: Long): String = when (state(e, now)) {
        State.OPEN_ENDED -> "没有确定期限，越早越好"
        State.EXPIRED -> "已经过期（${span(-(leftMs(e, now) ?: 0L))}前到期），只能按下面的路子协商"
        State.OPEN -> "还剩 ${span(leftMs(e, now) ?: 0L)}"
    }

    /** 发生时距现在多久。 */
    fun ageText(e: Entry, now: Long): String = span((now - e.at).coerceAtLeast(0L)) + "前"

    /**
     * 清单里一行的标题：`转账 · 3 分钟前`。
     *
     * 对象（[Entry.subject]）不拼进来：它在卡片第二行完整显示，
     * 标题里只放「什么动作、多久以前」，让用户一眼扫完一列。
     */
    fun title(e: Entry, now: Long): String = "${e.label} · ${ageText(e, now)}"

    /**
     * 一堆条目的一句话总结（挂在回合小票后面）。
     *
     * 只报条数与最近一条的状态，细节留给清单页——小票本身已经有一行字，
     * 再往上堆「怎么撤找谁」会把成本那句话淹掉。
     */
    fun summary(entries: List<Entry>, now: Long): String? {
        if (entries.isEmpty()) return null
        val open = entries.filter { state(it, now) == State.OPEN }.maxByOrNull { it.deadlineAt }
        val tail = if (open != null) {
            "最近一笔还剩 ${span(leftMs(open, now) ?: 0L)}"
        } else {
            "都已经过期或没有确定期限"
        }
        return "${entries.size} 步出了设备边界，$tail（设置 → 数据 →「出了设备边界的事」）"
    }

    /**
     * 落盘形态 → 判定形态。
     *
     * 清单页与回合小票都从 [Note] 出发（那是一份快照），而判定与文案只认 [Entry]。
     * 在这里转一次，避免界面自己拼 `Entry`——拼错一个字段的表现是「还剩 0 分钟」，
     * 看起来像正常结果。
     */
    fun entryOf(note: Note): Entry = Entry(
        rule = note.rule,
        label = note.label,
        subject = note.subject,
        how = note.how,
        who = note.who,
        at = note.at,
        deadlineAt = note.deadlineAt
    )

    /** [summary] 的快照入口：直接吃 [Note] 列表（回合收尾与小票用）。 */
    fun summaryOf(notes: List<Note>, now: Long): String? =
        summary(notes.map { entryOf(it) }, now)

    /**
     * 时长的粗粒度写法。
     *
     * 清单是给人扫一眼的，不是秒表：`23 小时` 比 `22 小时 58 分` 好读，
     * 而「差 2 分钟到期」这种精度对用户没有行为差别（他不会踩着分钟去撤）。
     * 一分钟以内一律写「不到 1 分钟」，不写 0——「还剩 0 分钟」读起来像已经过期。
     */
    fun span(ms: Long): String {
        val v = ms.coerceAtLeast(0L)
        val min = v / 60_000L
        val hour = min / 60
        val day = hour / 24
        return when {
            min < 1 -> "不到 1 分钟"
            hour < 1 -> "$min 分钟"
            day < 1 -> "$hour 小时"
            else -> "$day 天"
        }
    }

    /** 对象文案上限。够看清「转给张三 200 元」，又不至于把整屏文字存进来。 */
    const val MAX_SUBJECT = 40
}
