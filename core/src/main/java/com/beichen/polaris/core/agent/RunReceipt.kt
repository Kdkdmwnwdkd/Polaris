package com.beichen.polaris.core.agent

import com.beichen.polaris.core.llm.ModelPricing

/**
 * §11.21.5 成本可见：一回合结束后，把「花了什么」说成一句人话。
 *
 * ## 为什么只报三样
 *
 * 总表原文列了四样：钱、电、流量、时间。这里只报**时间、钱、流量**，
 * 电量不报——不是没做完，是不该猜。
 *
 * 手机上的电量归因没有可信的公开系数：同一段 CPU 时间，在亮屏/息屏、大小核、
 * 5G/WiFi 下的耗电差三四倍。写一个「6%」出来看着很专业，实际是把一个拍出来的
 * 数字当成测量值给用户——这比不显示更坏。用户会拿它做「值不值」的判断。
 *
 * 流量和钱不一样：流量是字节数，能实测（截图的 base64 长度、请求体大小），
 * 误差来自压缩，量级可信。
 *
 * ## 为什么是「说一句」而不是一页报表
 *
 * 报表没人看。用户只在一个时刻会关心成本：刚看完结果、准备决定「还要不要这么用」。
 * 所以只在值得说的时候出现一条细条，点掉就没了。
 *
 * ## 为什么「值不值得说」也是规则
 *
 * 每句话都弹「1 步 · 3 秒 · 不到 1 分钱」，用户三天就会条件反射地无视它，
 * 等真出现「这轮 0.8 元」时也看不见。沉默是功能的一部分。
 */
object RunReceipt {

    /** 按 1 美元 ≈ 7.2 元折算。写死而不查汇率：离线可用，且这里要的是量级不是账单。 */
    const val USD_TO_CNY = 7.2

    /** 「1 分钱」。低于它按「不到 1 分钱」说，不显示 0.00 元。 */
    private const val TINY_CNY = 0.01

    /** 低于这个金额的回合不打扰（≈1 分钱）。 */
    private const val SHOW_MIN_USD = TINY_CNY / USD_TO_CNY

    /** 短于这个耗时的回合不打扰。 */
    private const val SHOW_MIN_ELAPSED_MS = 20_000L

    /** 少于这个步数的回合不打扰（单步问答不值得占一行）。 */
    private const val SHOW_MIN_STEPS = 2

    /**
     * 这一回合值不值得说一句。
     *
     * 四条**任一**成立就说：多步、够久、花了看得见的钱、价格未知但确实用了 tokens。
     * 最后一条单列，是因为「不知道花了多少」本身就是用户该知道的事——
     * 不能因为算不出金额就整条不显示，那样等于把「未知」伪装成「免费」。
     */
    fun shouldShow(steps: Int, elapsedMs: Long, costUsd: Double?, tokens: Long): Boolean {
        if (costUsd == null) return tokens > 0
        return costUsd >= SHOW_MIN_USD || elapsedMs >= SHOW_MIN_ELAPSED_MS || steps >= SHOW_MIN_STEPS
    }

    /**
     * 这一轮怎么结束的（只用于被打断的回合）。
     *
     * 成功回合说「这轮 …」；被打断的必须在最前面就说清楚「没跑完」，
     * 否则用户会把「这轮 2 步 · 0.03 元」读成一次完整任务的结果。
     */
    enum class End(val label: String) {
        /** 用户点了停止。 */
        STOPPED("已停止"),

        /** 网络/接口/超时等失败。 */
        FAILED("出错了")
    }

    /**
     * 生成那句人话；不该说时返回 null（调用方据此不显示，不显示空串）。
     *
     * @param steps      本回合执行的工具步数
     * @param elapsedMs  本回合耗时（<=0 表示没记到，按「不提」处理）
     * @param promptTokens / completionTokens 本回合合计用量
     * @param modelId    用于查牌价；查不到就如实说未知
     * @param trafficBytes 截图/附件等实测流量；0 表示没有可报的量
     * @param usageReported 供应商是否回传过 usage；false 时 0 tokens 不是「免费」
     */
    fun of(
        steps: Int,
        elapsedMs: Long,
        promptTokens: Long,
        completionTokens: Long,
        modelId: String,
        trafficBytes: Long = 0,
        usageReported: Boolean = true
    ): String? {
        val tokens = promptTokens + completionTokens
        val costUsd = costUsdOf(promptTokens, completionTokens, modelId)
        if (!worthShowing(steps, elapsedMs, costUsd, tokens, usageReported)) return null
        return body(steps, elapsedMs, costUsd, tokens, modelId, trafficBytes, usageReported, "这轮 ")
    }

    /**
     * §11.21.5 未做项：失败 / 被停止的回合的小票。
     *
     * 这两条路径拿不到 loop 的 history，读数来自 [TurnGauge] 接住的 checkpoint 快照。
     * 前缀必须带 [End]：「这轮没跑完（已停止）：…」/「这轮没跑完（出错了）：…」——
     * 少了它，被打断的回合与完整回合长得一模一样。
     *
     * 拿不到的部分说不知道：供应商没回传 usage 时（`usageReported = false`）不写
     * 「费用不到 1 分钱」，写「费用未知（用量未回传）」；没有快照读数时按零步/零用量
     * 处理，不编造。
     */
    fun ofInterrupted(
        steps: Int,
        elapsedMs: Long,
        promptTokens: Long,
        completionTokens: Long,
        modelId: String,
        end: End,
        trafficBytes: Long = 0,
        usageReported: Boolean = true
    ): String? {
        val tokens = promptTokens + completionTokens
        val costUsd = costUsdOf(promptTokens, completionTokens, modelId)
        if (!worthShowing(steps, elapsedMs, costUsd, tokens, usageReported)) return null
        return body(
            steps, elapsedMs, costUsd, tokens, modelId, trafficBytes, usageReported,
            "这轮没跑完（${end.label}）："
        )
    }

    /**
     * 值不值得说。
     *
     * 与 [shouldShow] 的差别只在「用量没回传」：那时 costUsd 为 0 或 null，按原判据
     * 会永远沉默（「没有可说的」）；但确实跑了多步/耗时很久，用户有权知道这是一轮
     * 没跑完的消费。门槛仍用同一组：2 步或 20 秒，任一满足才说。
     */
    private fun worthShowing(
        steps: Int,
        elapsedMs: Long,
        costUsd: Double?,
        tokens: Long,
        usageReported: Boolean
    ): Boolean {
        if (!usageReported) return steps >= SHOW_MIN_STEPS || elapsedMs >= SHOW_MIN_ELAPSED_MS
        return shouldShow(steps, elapsedMs, costUsd, tokens)
    }

    /** 牌价换算成美元；查不到返回 null（与「0 元」严格区分）。 */
    private fun costUsdOf(promptTokens: Long, completionTokens: Long, modelId: String): Double? {
        val price = ModelPricing.priceFor(modelId)
        return price?.let {
            (promptTokens / 1_000_000.0) * it.per1MIn + (completionTokens / 1_000_000.0) * it.per1MOut
        }
    }

    private fun body(
        steps: Int,
        elapsedMs: Long,
        costUsd: Double?,
        tokens: Long,
        modelId: String,
        trafficBytes: Long,
        usageReported: Boolean,
        lead: String
    ): String {
        val parts = ArrayList<String>(5)
        parts += if (steps <= 0) "没有执行动作" else "$steps 步"
        elapsed(elapsedMs)?.let { parts += it }
        parts += cost(costUsd, modelId, tokens, usageReported)
        trafficText(trafficBytes)?.let { parts += it }
        return lead + parts.joinToString(" · ")
    }

    /** 耗时：0 或负数说明没记到，不写「0 秒」——那会被读成「瞬间完成」。 */
    private fun elapsed(ms: Long): String? {
        if (ms <= 0) return null
        if (ms < 1000) return "不到 1 秒"
        val sec = (ms + 500) / 1000
        return if (sec < 60) "$sec 秒" else "${sec / 60} 分 ${sec % 60} 秒"
    }

    /**
     * 费用：未知要说未知并带上模型名，极低要说「不到 1 分钱」。
     *
     * 三种错法都在这里被挡住：把未知当 0（用户以为免费）、把 0.003 元显示成
     * 「0.00 元」（用户以为算错了）、把美元符号和人民币混着写（0.05$ 写成 0.05 元差七倍）。
     */
    private fun cost(
        costUsd: Double?,
        modelId: String,
        tokens: Long,
        usageReported: Boolean
    ): String {
        // 没回传用量时 0 tokens 不是免费，也不是「不到 1 分钱」——根本不知道用了多少。
        if (!usageReported) return "费用未知（用量未回传）"
        if (costUsd == null) {
            val who = modelId.trim().ifEmpty { "当前模型" }
            return if (tokens > 0) "费用未知（$who 没有牌价）" else "费用未知"
        }
        val cny = costUsd * USD_TO_CNY
        if (cny < TINY_CNY) return "费用不到 1 分钱"
        return if (cny < 1.0) "约 " + fmt(cny, 2) + " 元" else "约 " + fmt(cny, 1) + " 元"
    }

    /** 小数点固定用 `.`：德语等 locale 会输出 `0,05`，同一句话在不同系统上长得不一样。 */
    private fun fmt(v: Double, digits: Int): String =
        String.format(java.util.Locale.US, "%.${digits}f", v)

    /**
     * 本回合的流量：只算**这一回合**真正发出的截图。
     *
     * 为什么不能直接对屏幕上的工具卡求和：点「重来」时上一版尝试的工具卡还挂在
     * 同一轮里（`takeLastWhile { it !is User }` 会一起捞进来），旧卡上的截图与本轮
     * 无关。不过滤的表现是「刚点重来，流量就翻了一倍」——数字看着合理，只是不是
     * 这次花的。按调用 id 对齐是本轮唯一靠得住的证据：history 只含本回合。
     *
     * @param cards 屏幕上的工具卡：调用 id → 图片字节数
     * @param turnToolIds 本回合真实发生过的工具调用 id（取自 history）
     */
    fun traffic(cards: List<Pair<String, Long>>, turnToolIds: Set<String>): Long =
        cards.sumOf { (id, bytes) -> if (id in turnToolIds) bytes else 0L }

    /** 流量：0 不提；KB 取整、MB 一位小数。 */
    private fun trafficText(bytes: Long): String? {
        if (bytes <= 0) return null
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> fmt(bytes / 1024.0 / 1024.0, 1) + " MB"
        }
    }
}
