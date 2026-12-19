package com.beichen.polaris.core.agent

/**
 * §11.19.5 时间资源第二格：任务交期——「面向用户与模型」的那一层。
 *
 * ## 与系统回合预算的分工
 *
 * | | 系统预算（`turnBudgetMs`） | 任务交期（本类） |
 * |---|---|---|
 * | 谁说的 | 系统：防止一直占着设备 | 用户：「我 10 分钟后出门」 |
 * | 模型看得见吗 | 看不见 | 最后 60 秒起每步收到一行交期提醒 |
 * | 到点怎么说 | 「连续运行 30 分钟，先停在这里」 | 「到你说的时间了（交期 X 分钟）」 |
 *
 * 两者取**更早**的那个生效（[capEndsAt]），但不合并成同一个变量：
 * 合并后系统止损会替用户说「你说的时间到了」，而用户根本没说过这句话。
 *
 * ## 口径（每条都对应一种「不报错、只是把事做反」）
 *
 * - **同一回合只缩不延**：模型遇到阻力就把 10 分钟改成 20 分钟，等于替用户把承诺往后推——
 *   拒绝（[Outcome.Longer]），让它先问用户；
 * - **只管这一回合**：回合入口 [reset]（同 [ActivePlaybook] 的回合作用域）。不落盘、不进备份，
 *   下一轮说「继续」不会带着一个早已过期的交期；
 * - **到点软收尾**：在步边界判，不打断正在跑的工具（同回合预算的取舍）；单次调用的等待
 *   仍被剩余时间裁剪（loop 传给执行器的剩余时间就是按 [capEndsAt] 算的）；
 * - **只在最后 [WARN_MS] 提醒模型**：离得还远时每步念一遍倒计时，模型会把提醒当噪音，
 *   真剩一分钟时那行就不再被看见；
 * - **坏输入不让它变成「无限」或「立刻到点」**：分钟数夹到 [MIN_MINUTES]–[MAX_MINUTES]
 *   （0/负 = 1 分钟；超过 30 分钟按 30 算——再长也是系统预算先到）。
 *
 * 纯对象、零 Android 依赖，可在 JVM harness 与变异门禁里直接打靶。
 * 进程级单例（与 [PlanBroker] / [ActivePlaybook] 同构）：按「同一时刻只有一条主回合在赶时间」算。
 */
object TaskDeadline {

    /** 最短 1 分钟：再短等于「马上就停」，模型连一步都做不完。 */
    const val MIN_MINUTES: Int = 1

    /** 最长 30 分钟：与 [LoopDefaults.TURN_BUDGET_MS] 同量级——再长也是系统预算先到。 */
    const val MAX_MINUTES: Int = 30

    /** 临近阈值：只剩 60 秒起才在请求里提醒模型收尾。 */
    const val WARN_MS: Long = 60_000L

    /** 一次设定的结果。三态对应三种去向：新设 / 缩短 / 想延长被拒。 */
    sealed interface Outcome {
        /** 本回合第一次设定。 */
        data class Set(val minutes: Int, val endsAtMono: Long) : Outcome

        /** 缩到了更早的时刻（允许）。[fromMinutes] 是缩短前的分钟数。 */
        data class Shortened(val fromMinutes: Int, val minutes: Int, val endsAtMono: Long) : Outcome

        /** 想往后推——拒绝；[minutes] 是当前交期的分钟数，[endsAtMono] 是原到点时刻。 */
        data class Longer(val minutes: Int, val endsAtMono: Long) : Outcome
    }

    private data class Active(val minutes: Int, val endsAtMono: Long)

    @Volatile
    private var active: Active? = null

    /** 把分钟数夹到 [MIN_MINUTES]..[MAX_MINUTES]。 */
    fun clampMinutes(raw: Int): Int = raw.coerceIn(MIN_MINUTES, MAX_MINUTES)

    /**
     * 设定 / 缩短这一回合的交期（[nowMonoMs] 为 `Monotonic` 时刻，不受校时影响）。
     *
     * 先夹紧分钟数，再与当前交期比**绝对到点时刻**：更晚 → [Outcome.Longer]（不改原值）；
     * 相等或更早 → 接受并覆盖。到点之后（原截止已过）再来设定只会算出更晚的时刻，同样被拒——
     * 过期的交期不能靠再调一次自己续命，要续由下一轮重新说。
     */
    fun set(nowMonoMs: Long, rawMinutes: Int): Outcome {
        val minutes = clampMinutes(rawMinutes)
        val endsAt = nowMonoMs + minutes * 60_000L
        val cur = active
        return when {
            cur == null -> {
                active = Active(minutes, endsAt)
                Outcome.Set(minutes, endsAt)
            }
            endsAt > cur.endsAtMono -> Outcome.Longer(cur.minutes, cur.endsAtMono)
            else -> {
                active = Active(minutes, endsAt)
                Outcome.Shortened(cur.minutes, minutes, endsAt)
            }
        }
    }

    /** 距交期还剩多少毫秒；`null` = 这一回合没定过交期。到点后为 0 或负。 */
    fun remainingMs(nowMonoMs: Long): Long? = active?.let { it.endsAtMono - nowMonoMs }

    /** 当前交期的分钟数（到点收尾的文案用）；`null` = 没定过。 */
    fun activeMinutes(): Int? = active?.minutes

    /** 系统回合截止与交期取更早者——步边界与执行器剩余时间共用这一个口径。 */
    fun capEndsAt(turnEndsAtMonoMs: Long): Long {
        val a = active ?: return turnEndsAtMonoMs
        return minOf(turnEndsAtMonoMs, a.endsAtMono)
    }

    /**
     * 剩余时间的人话（工具回执与提醒共用）。
     *
     * 向上取整到秒：还剩 1 毫秒也说「1 秒」——说「0 秒」看着像已经到点。
     * 整分钟说「N 分钟」，非整分钟说「M 分 S 秒」。
     */
    fun describeRemaining(remainingMs: Long): String {
        if (remainingMs <= 0L) return "到点了"
        val sec = (remainingMs + 999L) / 1000L
        val m = sec / 60L
        val s = sec % 60L
        return when {
            m == 0L -> "$s 秒"
            s == 0L -> "$m 分钟"
            else -> "$m 分 $s 秒"
        }
    }

    /**
     * 只给模型看的一行交期提醒（不落盘、不上界面）；不在窗口内返回 null。
     *
     * 窗口 = 还剩 1..[WARN_MS] 毫秒：太早念倒计时会变成噪音；到点后由步边界收尾，
     * 不再提醒。返回 String 而不是消息对象——本类保持零依赖，消息包装留给 loop。
     */
    fun reminder(nowMonoMs: Long): String? {
        val r = remainingMs(nowMonoMs) ?: return null
        if (r <= 0L || r > WARN_MS) return null
        return "⏳（交期提醒）距离你说的时间只剩 ${describeRemaining(r)}：从现在起别再开新步骤，" +
            "把手头这步做完就收尾；把已经做成的结果说清楚，没做完的写明停在哪。"
    }

    /** 到点收尾的对话文案（与系统预算的「连续运行 30 分钟」分开说，不替用户开口）。 */
    fun stopMessage(minutes: Int): String =
        "⏱ 到你说的时间了（交期 $minutes 分钟），先停在这里。\n" +
            "已经做完的都在，结果也都保留着；回复「继续」可以接着做——交期只管这一轮，下一轮再按新时间算。"

    /**
     * 清掉上一回合的交期。
     *
     * 供 [com.beichen.polaris.AppGraph.resetAll]（统一清场）与 `RealAgentLoop.runTurn`
     * （每回合入口）调用：交期是「这一回合赶时间」的约定，不是会话级偏好——
     * 不清的话，下一轮说「继续」会带着一个早已过期的交期，第一步就被拦住收尾。
     */
    fun reset() {
        active = null
    }
}
