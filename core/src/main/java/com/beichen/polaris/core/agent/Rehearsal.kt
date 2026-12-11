package com.beichen.polaris.core.agent

/**
 * 「两段式执行」的演练账本（总表 §11.21.1 / §11.21.10）。
 *
 * ## 它补的是哪一段
 *
 * 仓库里早有 `plan_propose`（W-25）：模型列几条步骤、用户点批准、然后执行。
 * 但那只是「**说**一遍计划」，不是「**看**一遍」——模型完全可以在没打开过任何
 * 页面的情况下写「第 5 步点申请退款」，用户看到的是一句没有依据的话。
 *
 * 总表要的第一段是：**只读走一遍，把每步要点的东西定位出来，验证存在、验证文案
 * 对得上，但不点**。定不到就说明这条路不通，应该现在说，而不是走到第 5 步才发现。
 *
 * 所以这里不新增工具，只给 `plan_propose` 加一道前置：**步骤里用「」标出的目标，
 * 必须先只读确认过**；没确认过的计划不会提交给用户批准，而是退回让模型去 `ui_tree`。
 *
 * ## 为什么风险不靠模型自评
 *
 * 总表 §3.2 有一条硬结论：模型自报成功率 70–75%，实际 20–35%。让它自己说
 * 「这步危险吗」，结果一定是该问的不问。所以出界/不可撤全部由**文案关键词**判定，
 * 与 `UiDangerWords` 同源——判错的代价不对称：误报只是多一次确认，漏报是钱出去了。
 *
 * ## 三档风险
 *
 * | 档 | 含义 | 用户要做什么 |
 * |---|---|---|
 * | 出界 | 会真的发出去 / 花钱 / 删东西 | 执行到这一步前必须再确认 |
 * | 不可撤 | 做了回不去（卸载、清空、注销） | 批准前就想清楚 |
 * | 未定位 | 演练时没在界面上找到这个目标 | 先别批准，让它重新找 |
 *
 * 纯函数、零 Android，JVM 与 harness 都能直接断言。
 */
object Rehearsal {

    /** 风险档。顺序即严重程度：一步只报最高的那一档。 */
    enum class Kind { OUT_OF_BOUNDS, IRREVERSIBLE, UNLOCATED }

    /** 计划里的一步。[anchor] 是「」里的目标文案，没有则为 null。 */
    data class Step(val index: Int, val text: String, val anchor: String?)

    /** 一条风险。[word] 命中的词；未定位时为锚点本身。 */
    data class Risk(val step: Int, val kind: Kind, val word: String)

    /**
     * 演练结果。
     *
     * [ok] / [missing] / [skipped] 由模型在只读验证后回填；没回填的锚点算「没演练」，
     * 计划不提交批准。`skipped` 是给「这步不需要看界面」（读文件、算数）用的，
     * 不能拿它当「我懒得看」的出口——所以只有带锚点的步骤才需要表态。
     */
    data class Verified(
        val ok: Set<Int> = emptySet(),
        val missing: Set<Int> = emptySet(),
        val skipped: Set<Int> = emptySet()
    )

    /** 一次完整的演练：[steps] 是清洗后的步骤，[risks] 按步骤序，[needsRehearsal] 为待验证步。 */
    data class Result(
        val steps: List<Step>,
        val risks: List<Risk>,
        val needsRehearsal: List<Step>
    ) {
        /** 还有锚点没表态：计划不能提交批准。 */
        val blocked: Boolean get() = needsRehearsal.isNotEmpty()

        /** 卡片上每步一行（不含序号，UI 自己加）。风险直接写进行尾。 */
        fun cardLines(): List<String> = steps.map { s ->
            val hit = risks.filter { it.step == s.index }
            if (hit.isEmpty()) s.text else s.text + "　" + hit.joinToString(" ") { mark(it) }
        }

        /** 给用户的一句话总结；没有风险时返回 null（卡片不必多一行）。 */
        fun headline(): String? {
            if (risks.isEmpty()) return null
            val out = risks.count { it.kind == Kind.OUT_OF_BOUNDS }
            val irre = risks.count { it.kind == Kind.IRREVERSIBLE }
            val miss = risks.count { it.kind == Kind.UNLOCATED }
            val parts = mutableListOf<String>()
            if (out > 0) parts += "$out 步会出界"
            if (irre > 0) parts += "$irre 步不可撤"
            if (miss > 0) parts += "$miss 步没找到目标"
            return "注意：" + parts.joinToString("，") + "。"
        }

        /**
         * 批准后交给模型的执行简报。
         *
         * 三个必须写进去的东西：
         * 1. **不要重新规划**——用户批的是这一份，不是「差不多的一份」；
         * 2. **未定位的步先重定位**，找不到就停下说清楚，不许盲点；
         * 3. **出界的步到点先确认**，批准计划不等于批准把钱付出去。
         */
        fun brief(): String {
            val sb = StringBuilder()
            sb.append("用户已批准这份计划（").append(steps.size).append(" 步）。按顺序执行，")
                .append("不要重新规划、不要合并或跳过步骤。\n")
            steps.forEach { sb.append(it.index).append(". ").append(it.text).append('\n') }

            val missing = risks.filter { it.kind == Kind.UNLOCATED }
            if (missing.isNotEmpty()) {
                sb.append("\n执行前先处理这些没定位到的目标（先 ui_tree 重新找，找不到就停下说明，不要盲点）：\n")
                missing.forEach { sb.append("- 第 ").append(it.step).append(" 步「").append(it.word).append("」\n") }
            }

            val out = risks.filter { it.kind == Kind.OUT_OF_BOUNDS }
            if (out.isNotEmpty()) {
                sb.append("\n这些步会出界（对外发生或花钱），走到它们之前必须停下来等用户确认：\n")
                out.forEach { sb.append("- 第 ").append(it.step).append(" 步（").append(it.word).append("）\n") }
            }

            val irre = risks.filter { it.kind == Kind.IRREVERSIBLE }
            if (irre.isNotEmpty()) {
                sb.append("\n这些步不可撤，执行前再核对一遍对象：\n")
                irre.forEach { sb.append("- 第 ").append(it.step).append(" 步（").append(it.word).append("）\n") }
            }
            return sb.toString().trimEnd()
        }

        private fun mark(r: Risk): String = when (r.kind) {
            Kind.OUT_OF_BOUNDS -> "⚠️ 出界·${r.word}"
            Kind.IRREVERSIBLE -> "⚠️ 不可撤·${r.word}"
            Kind.UNLOCATED -> "✗ 没找到「${r.word}」"
        }
    }

    /**
     * 会**出界**的词：动作的结果离开这台手机、花掉钱、或让别人的东西发生变化。
     *
     * 资金类直接复用 [UiDangerWords]，不另抄一份——两张表迟早会走偏，而这里判错的
     * 方向恰好是「漏报」。
     */
    private val OUT_OF_BOUNDS: List<String> = LinkedHashSet<String>().apply {
        addAll(UiDangerWords.words())
        // 外发：别人看得见，撤不回
        addAll(listOf("发送", "发出", "发布", "分享", "转发", "评论", "上传", "投稿", "投递"))
        // 删除/作废：东西没了
        addAll(listOf("删除", "清空", "注销", "解绑", "退订", "撤销", "作废", "移除"))
        // 授权：把权限交出去
        addAll(listOf("授权", "同意", "允许", "绑定", "开通", "签约", "订阅", "免密"))
        // 提交：表单一旦提交就进入别人的流程
        addAll(listOf("提交", "确认支付", "确认订单", "确认删除", "确认提交", "立即购买", "下单", "支付"))
        // 退款分两段：「申请退款」边界内、可撤（商家还没处理）；「确认退款」才出界。
        // 只认后者——把前者也算进来，用户每退一单都会被多问一次，很快就学会闭眼点。
        add("确认退款")
    }.toList()

    /**
     * 文案里命中的出界词；没命中返回 `null`。
     *
     * 抽成函数是因为有两个调用方：演练时判「这一步会不会出界」，
     * 执行期 [Playbook] 判「这次动作算不算出界」。两处各抄一份表，
     * 迟早会走偏——而走偏的方向恰好是「执行期漏报」。
     */
    fun outOfBoundsWord(text: String): String? = OUT_OF_BOUNDS.firstOrNull { text.contains(it) }

    /**
     * **不可撤**的词：做了就回不到原样，或者回去的成本很高。
     *
     * 与出界有重叠（注销既是出界也不可撤），[of] 里一步只取最高档，不重复报。
     */
    private val IRREVERSIBLE: List<String> = listOf(
        "卸载", "格式化", "恢复出厂", "批量删除", "删除全部", "清除数据", "注销账号", "解绑"
    )

    /**
     * 清洗步骤。
     *
     * 容错方向与 `PlanLogic` 一致（模型爱写 `1.` `-`），但这里多一件事：
     * **抽出「」里的目标**。有锚点才谈得上演练；没有锚点的步骤（「想一想」）
     * 不需要看界面，也就不该被卡住。
     */
    fun parse(raw: String): List<Step> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val lines = if (text.contains('\n')) text.lines() else text.split('；', ';')
        // 不去重：同一屏上连点两次「确认」是真实存在的步骤，去掉一次，
        // 演练出的步数就比实际少，用户按编号核对时会错位。
        val cleaned = lines.asSequence()
            .map { stripBullet(it) }
            .filter { it.isNotEmpty() }
            .toList()
        return cleaned.mapIndexed { i, s -> Step(i + 1, s, anchorOf(s)) }
    }

    /** 去掉行首序号/项目符号。与 `PlanLogic.stripBullet` 同规则（那边已上线，不能动）。 */
    fun stripBullet(line: String): String {
        var s = line.trim()
        s = s.replaceFirst(Regex("^\\d{1,2}\\s*[.、)．]\\s*"), "")
        s = s.replaceFirst(Regex("^[-*•·]\\s*"), "")
        return s.trim()
    }

    /** 取第一个引号里的文案作为定位锚；支持「」『』""''。 */
    fun anchorOf(text: String): String? {
        val m = ANCHOR.find(text) ?: return null
        val s = m.groupValues[1].trim()
        return s.ifEmpty { null }
    }

    private val ANCHOR = Regex("[「『\"“']([^」』\"”']{1,40})[」』\"”']")

    /**
     * 解析模型回填的验证结果。
     *
     * 接受 `1=ok,2=missing,3=skip`，也接受 `1:ok;2:no`。认不出的整条忽略——
     * 宁可让它再验一次，也不能把「没看懂」当成「验过了」。
     */
    fun parseVerified(raw: String?): Verified {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return Verified()
        val ok = mutableSetOf<Int>()
        val missing = mutableSetOf<Int>()
        val skipped = mutableSetOf<Int>()
        text.split(',', ';', '，', '；').forEach { item ->
            val kv = item.split('=', ':').map { it.trim() }
            if (kv.size != 2) return@forEach
            val idx = kv[0].toIntOrNull() ?: return@forEach
            when (kv[1].lowercase()) {
                "ok", "found", "yes", "有", "找到" -> ok += idx
                "missing", "no", "notfound", "无", "没找到" -> missing += idx
                "skip", "na", "不适用" -> skipped += idx
            }
        }
        return Verified(ok, missing, skipped)
    }

    /**
     * 把步骤与验证结果合成演练结论。
     *
     * [screenText] 是**工具自己读到的当前屏幕文案**（无障碍树 JSON，可为 null）。
     * 有它的时候，锚点在屏上就自动算已验证——这是唯一不依赖模型自报的证据。
     * 反过来，模型说 missing 而屏上确实有，也以屏幕为准（证据比自报硬）。
     * 跨页目标仍要模型确认：工具看不到还没打开的那一页。
     */
    fun of(steps: List<Step>, verified: Verified = Verified(), screenText: String? = null): Result {
        val risks = mutableListOf<Risk>()
        val pending = mutableListOf<Step>()
        val screen = screenText?.takeIf { it.isNotBlank() }
        steps.forEach { s ->
            // 一步只报最高档：出界 > 不可撤 > 未定位。
            val out = outOfBoundsWord(s.text)
            val irre = IRREVERSIBLE.firstOrNull { s.text.contains(it) }
            if (out != null) {
                risks += Risk(s.index, Kind.OUT_OF_BOUNDS, out)
            } else if (irre != null) {
                risks += Risk(s.index, Kind.IRREVERSIBLE, irre)
            }

            val anchor = s.anchor
            if (anchor != null) {
                when {
                    // 屏幕证据优先：工具真看到了，就不再采信任何自报。
                    screen != null && screen.contains(anchor) -> Unit
                    s.index in verified.missing -> risks += Risk(s.index, Kind.UNLOCATED, anchor)
                    s.index in verified.ok || s.index in verified.skipped -> Unit
                    else -> pending += s
                }
            }
        }
        return Result(steps, risks.sortedBy { it.step }, pending)
    }

    /**
     * 未演练时退回给模型的话。
     *
     * 要点是**说清楚下一步做什么**：不是「计划不合格」，而是「这些目标先只读确认」。
     * 只报「需要演练」而不给锚点，模型会重新编一份计划，等于白走一轮。
     */
    fun rehearsalRequest(result: Result): String {
        val sb = StringBuilder()
        sb.append("计划还没有先看过界面，暂不提交用户批准。先只读确认这些目标是否存在：\n")
        result.needsRehearsal.forEach { s ->
            sb.append("- 第 ").append(s.index).append(" 步「").append(s.anchor).append("」\n")
        }
        sb.append("\n做法：用 ui_tree（或 ui_click 的只读定位）在当前/目标页面找到这些文案，")
            .append("不要点任何按钮。然后带 verified 重新调用 plan_propose，")
            .append("格式 `1=ok,2=missing`（找不到就写 missing，不用硬凑）。")
        return sb.toString()
    }
}
