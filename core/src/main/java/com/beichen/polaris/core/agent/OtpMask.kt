package com.beichen.polaris.core.agent

/**
 * 验证码打码（总表 §7 第 6 条）。
 *
 * ## 为什么要在**读的时候**打，而不是读完之后再说「别外发」
 *
 * 通知正文一旦进了模型上下文，就同时进了三处：请求体（供应商侧）、会话历史（落盘）、
 * 记忆导出（用户可导出后发给别人）。前两处还能靠审批挡一挡，**第三处挡不住**——
 * 导出的是本地文件，没有任何人再看一眼。
 *
 * 而验证码是**有时效的一次性凭据**：它的价值窗口只有几分钟，但一旦落进一个会被
 * 备份、同步、导出、贴进聊天框的文件里，就永久留在那儿了。这类数据「不收集」永远
 * 强于「收集后不外发」。
 *
 * ## 为什么不是一刀切把数字全打掉
 *
 * 通知里全是数字：快递单号、体温、股价、比分、日期。全打掉，通知就废了——
 * 用户问「刚才那条说了什么」，模型只能答「有人发了些数字」。
 *
 * 所以只打**验证码形态**的数字，靠两条锚：
 *  1. **关键词锚**：数字所在**短句**里出现「验证码 / 校验码 / OTP / verification code」等；
 *  2. **整条即码锚**：整条通知去掉括号落款后**只有**这一串 4–8 位数字（短信验证码的常见形态）。
 *
 * 两条都不中的数字原样保留。宁可漏（用户自己还能看原文），不可错杀（把快递单号打成
 * 圆点，模型就没法回答用户了）。
 *
 * ## 打码之后模型还能干什么
 *
 * 能说清新码的**位数**和**来源应用**——这正是用户需要的（「短信验证码 6 位，自己看一下」），
 * 而模型不需要它本身。真要自动填入，那是另一档授权（见 [NotificationScope.ARG_CODES]）。
 *
 * 纯函数、零 Android 依赖。
 */
object OtpMask {

    /** 打码用的字符。用 `•` 而不是 `*`：后者会被当成 Markdown 强调符，渲染出来是斜体。 */
    const val MASK_CHAR = '•'

    /** 一次最多打几处：超过说明这条通知不对劲（或关键词判定过宽），不必无限替换。 */
    const val MAX_MASKS = 8

    /**
     * 关键词。顺序无关，全部按小写比较（英文关键词要先 `lowercase()`）。
     *
     * 「code」太泛（`error code 500`、`postal code`），所以只用 `otp` / `passcode` /
     * `verification code` / `one-time` 这类**明确指向一次性凭据**的词。
     */
    private val KEYWORDS = listOf(
        "验证码", "校验码", "动态码", "确认码", "安全码", "授权码", "激活码", "短信密码",
        "verification code", "one-time", "one time", "otp", "passcode", "security code",
        "auth code", "login code", "access code"
    )

    /**
     * 候选数字串：4–8 位连续数字，且左右不是数字。
     *
     * 4 位下限：银行卡后四位、门禁码都在这个长度；再短（3 位）误报率陡增。
     * 8 位上限：再长基本是流水号、IMEI、订单号。
     */
    private val DIGITS = Regex("""(?<!\d)\d{4,8}(?!\d)""")

    /** 电话号码形态（含区号/分隔符），先整段剔除，避免 11 位手机号里截出 8 位打码。 */
    private val PHONE = Regex("""(?<!\d)(?:\+?\d{1,3}[ -]?)?1[3-9]\d{9}(?!\d)""")

    /** 打码结果。 */
    data class Result(
        /** 打码后的文本。 */
        val text: String,
        /** 打了几处（0 表示原文没动）。 */
        val masked: Int
    ) {
        val changed: Boolean get() = masked > 0
    }

    /**
     * 打码主入口。
     *
     * 幂等：对已打码的文本再调一次，`masked` 为 0 且文本不变（圆点不是数字，进不了候选）。
     */
    fun apply(raw: String): Result {
        if (raw.isEmpty()) return Result(raw, 0)

        // 先把电话号码整段挖成占位，再用占位换回——避免它被切出 8 位候选。
        // 占位用不可打印控制符组合，正常通知里不会出现，换回时不会误伤。
        val phones = ArrayList<String>(2)
        val noPhone = PHONE.replace(raw) { m ->
            phones += m.value
            "\u0001${phones.size - 1}\u0002"
        }

        // 不额外排除「年份形」数字（`2026`）：它同样可能是 4 位验证码，
        // 而「2026 年放假安排」这类文本本来就过不了两条锚（句内有汉字、整条不是码）。
        // 早前写过 `^(19|20)\d{2}$` 排除，那会让「验证码 2026」漏打——漏打的代价是
        // 一次性凭据落进历史，比多打一串圆点贵得多。
        val hits = DIGITS.findAll(noPhone).filter { m ->
            nearKeyword(noPhone, m.range) || isWholeMessageCode(noPhone, m.range)
        }.take(MAX_MASKS).toList()

        var text = noPhone
        // 从后往前替换：前面的替换不改变后面 range 的起点。
        for (m in hits.asReversed()) {
            val dots = MASK_CHAR.toString().repeat(m.value.length)
            text = text.substring(0, m.range.first) + dots + text.substring(m.range.last + 1)
        }

        // 换回电话号码（从后往前，避免索引位移）。
        for (i in phones.indices.reversed()) {
            text = text.replace("\u0001$i\u0002", phones[i])
        }

        return Result(text, hits.size)
    }

    /**
     * 句内分隔符。数字与关键词必须**在同一个短句里**才算同一语义单元。
     *
     * 为什么按逗号也断：「验证码已发送，您的快递 1234 到了」里，16 字符窗口会把
     * 快递单号圈进来；断句后它所在的短句只有「您的快递 1234 到了」，没有关键词。
     * 而「您的验证码是 123456，5 分钟内有效」断句后数字仍与关键词同句，照常命中。
     */
    private const val SENTENCE_BREAK = "\n。！？!?；;，,"

    /**
     * 关键词锚：数字所在短句内出现关键词。
     *
     * 用「同一短句」而不是「固定字符窗口」：窗口是按长度猜语义，短句是按语法定边界。
     * 前者在「关键词 …… 数字」这种句子里必然误杀，后者不会。
     */
    private fun nearKeyword(text: String, range: IntRange): Boolean {
        var start = range.first
        while (start > 0 && text[start - 1] !in SENTENCE_BREAK) start--
        var end = range.last + 1
        while (end < text.length && text[end] !in SENTENCE_BREAK) end++
        val sentence = text.substring(start, end).lowercase()
        return KEYWORDS.any { sentence.contains(it) }
    }

    /** 括号里的落款：`【某某银行】`、`[XX]`、`（客服）`。 */
    private val BRACKETED = Regex("""【[^】]{0,20}】|\[[^\]]{0,20}\]|（[^）]{0,20}）|\([^)]{0,20}\)""")

    /** 落款与数字之间允许残留的字符：空白与标点（中英文都列全，`\p{Punct}` 只覆盖 ASCII）。 */
    private const val FILLER = " \t\n：:，,。.、!！?？-—_·~…*"

    /**
     * 整条即码锚：删掉数字与括号落款后，**什么都不剩**。
     *
     * 短信验证码常写成 `【某某】123456`，没有「验证码」字样。这条规则只在整条
     * 就是一个码（外加落款）时生效——「您的快递 1234 已到驿站」删掉数字后剩
     * 「您的快递 已到驿站」，不满足，于是不打码。
     */
    private fun isWholeMessageCode(text: String, range: IntRange): Boolean {
        if (text.length > 40) return false
        val withoutDigits = text.removeRange(range.first, range.last + 1)
        val withoutSender = BRACKETED.replace(withoutDigits, "")
        return withoutSender.all { it.isWhitespace() || it in FILLER }
    }
}
