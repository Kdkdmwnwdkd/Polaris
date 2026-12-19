package com.beichen.polaris.core.agent

/**
 * §11.19.5 时间资源第三格：动作时间窗——「这个动作最早什么时候能做、最晚什么时候之前做」。
 *
 * ## 与任务交期（[TaskDeadline]）的分工
 *
 * | | 任务交期 | 动作时间窗（本类） |
 * |---|---|---|
 * | 问题 | 「在 X 分钟内做完」 | 「X 秒之后才做、Y 秒之前得做」 |
 * | 到点 | 回合收尾 | 写动作被拦住不执行 |
 * | 谁受限 | 整回合 | 只有写动作（只读与等待类放行） |
 *
 * ## 口径（每条都对应一种「悄悄做反」）
 *
 * - **只缩不宽**：新窗必须整个落在旧窗内（比绝对时刻），相等或更窄接受、越界拒绝——
 *   模型解不了题就把窗放宽（「等 10 秒再点」变成「随便什么时候点」）；
 * - **过期不能续命**：窗过期后再设只会得到更晚的绝对时刻，同样判为放宽而拒绝；
 * - **只管这一回合**：回合入口 [reset]（同 [TaskDeadline]），不落盘、不进备份；
 * - **只拦写动作**：只读（读屏 / 查状态 / 问用户）与等待类（`resume_later`）放行——
 *   窗还没到时若连「等」都被自己拦住，模型就无路可走；
 * - **秒数夹紧**：[MIN_SECONDS]..[MAX_SECONDS]（0–30 分钟）：坏输入不会变成「永远等不到」
 *   或「窗已经过了」。
 *
 * 纯对象、零 Android 依赖，可在 JVM harness 与变异门禁里直接打靶。
 * 进程级单例（与 [TaskDeadline] / [ActivePlaybook] 同构）。
 */
object ActionWindow {

    /** 最早偏移下界：0 秒 = 设窗后立刻可做。 */
    const val MIN_SECONDS: Int = 0

    /** 最晚偏移下界：1 秒——0 秒的窗等于「设完就已经过了」。 */
    const val MIN_LATEST_SECONDS: Int = 1

    /** 两端上限：30 分钟，与交期 / 系统预算同量级。 */
    const val MAX_SECONDS: Int = 1800

    /** 等待类工具：不是对设备的动作，窗太早时它是唯一退路，必须放行。 */
    private val EXEMPT: Set<String> = setOf("resume_later")

    /** 一次设窗的结果。四态对应：新设 / 收紧 / 想放宽被拒 / 窗本身无效。 */
    sealed interface Outcome {
        /** 本回合第一次设窗。 */
        data class Set(
            val earliestSeconds: Int,
            val latestSeconds: Int,
            val fromMono: Long,
            val untilMono: Long
        ) : Outcome

        /** 收紧到旧窗内（允许）。[fromEarliestSeconds] / [fromLatestSeconds] 是收紧前的旧窗。 */
        data class Narrowed(
            val fromEarliestSeconds: Int,
            val fromLatestSeconds: Int,
            val earliestSeconds: Int,
            val latestSeconds: Int,
            val fromMono: Long,
            val untilMono: Long
        ) : Outcome

        /** 想放宽——拒绝；字段是当前窗（原值不动）。 */
        data class Wider(
            val earliestSeconds: Int,
            val latestSeconds: Int,
            val fromMono: Long,
            val untilMono: Long
        ) : Outcome

        /** 夹紧后最早不早于最晚（空窗 / 反窗），不设。 */
        data class Invalid(val earliestSeconds: Int, val latestSeconds: Int) : Outcome
    }

    /** 现在处在窗的哪一段。 */
    sealed interface Phase {
        /** 还没到最早：还差 [waitMs] 毫秒。 */
        data class Before(val waitMs: Long) : Phase

        /** 窗内（含两端边界）：写动作照常。 */
        data object Within : Phase

        /** 已经过最晚：已过 [lateMs] 毫秒。 */
        data class After(val lateMs: Long) : Phase
    }

    /** 窗外写动作的拦截回执（[ToolExecutor] 直接翻成 `ToolResult.fail`）。 */
    data class Block(val code: String, val message: String, val hint: String)

    private data class Window(
        val earliestSeconds: Int,
        val latestSeconds: Int,
        val fromMono: Long,
        val untilMono: Long
    )

    @Volatile
    private var active: Window? = null

    /** 最早偏移夹到 [MIN_SECONDS]..[MAX_SECONDS]。 */
    fun clampEarliest(raw: Int): Int = raw.coerceIn(MIN_SECONDS, MAX_SECONDS)

    /** 最晚偏移夹到 [MIN_LATEST_SECONDS]..[MAX_SECONDS]。 */
    fun clampLatest(raw: Int): Int = raw.coerceIn(MIN_LATEST_SECONDS, MAX_SECONDS)

    /**
     * 设定 / 收紧这一回合的动作窗（[nowMonoMs] 为 `Monotonic` 时刻，不受校时影响）。
     *
     * 省略的一端取默认：最早缺省 0（现在）、最晚缺省 [MAX_SECONDS]。
     * 先夹紧、再判空窗（[Outcome.Invalid]），最后与当前窗比**绝对时刻**：
     * 新窗整个落在旧窗内（`from >= 旧from && until <= 旧until`）→ 接受（[Outcome.Narrowed]）；
     * 否则 [Outcome.Wider] 且原窗不动。窗已过期时任何新窗都只会更晚，同样被拒——不能续命。
     */
    fun set(nowMonoMs: Long, rawEarliestSeconds: Int?, rawLatestSeconds: Int?): Outcome {
        val earliest = clampEarliest(rawEarliestSeconds ?: 0)
        val latest = clampLatest(rawLatestSeconds ?: MAX_SECONDS)
        if (earliest >= latest) return Outcome.Invalid(earliest, latest)
        val from = nowMonoMs + earliest * 1000L
        val until = nowMonoMs + latest * 1000L
        val cur = active
        return when {
            cur == null -> {
                active = Window(earliest, latest, from, until)
                Outcome.Set(earliest, latest, from, until)
            }
            from >= cur.fromMono && until <= cur.untilMono -> {
                active = Window(earliest, latest, from, until)
                Outcome.Narrowed(
                    cur.earliestSeconds, cur.latestSeconds,
                    earliest, latest, from, until
                )
            }
            else -> Outcome.Wider(cur.earliestSeconds, cur.latestSeconds, cur.fromMono, cur.untilMono)
        }
    }

    /** 现在在窗的哪一段；`null` = 这一回合没设过窗。 */
    fun check(nowMonoMs: Long): Phase? {
        val w = active ?: return null
        return when {
            nowMonoMs < w.fromMono -> Phase.Before(w.fromMono - nowMonoMs)
            nowMonoMs > w.untilMono -> Phase.After(nowMonoMs - w.untilMono)
            else -> Phase.Within
        }
    }

    /**
     * 执行器在派发工具前调用：该不该拦（`null` = 放行）。
     *
     * 放行：没设窗、窗内、只读工具、等待类（[EXEMPT]）。
     * 拦截：写动作落在窗前（[Block.code] = `action_window_too_early`）或窗后
     * （`action_window_expired`）——这一步不执行、不弹审批卡，回执写清还差 / 已过多久。
     */
    fun intercept(nowMonoMs: Long, toolName: String, readOnly: Boolean): Block? {
        if (readOnly || toolName in EXEMPT) return null
        val w = active ?: return null
        return when (val p = check(nowMonoMs) ?: return null) {
            is Phase.Before -> Block(
                code = "action_window_too_early",
                message = "动作窗还没到：还差 ${describeDuration(p.waitMs)}" +
                    "（最早在设窗后 ${w.earliestSeconds} 秒才可执行写动作）。这一步没有执行。",
                hint = "这之前只能做只读的事，或用 resume_later 到点再继续；别提前做写动作。"
            )
            is Phase.After -> Block(
                code = "action_window_expired",
                message = "动作窗已过：最晚只到设窗后 ${w.latestSeconds} 秒" +
                    "（已过 ${describeDuration(p.lateMs)}）。这一步没有执行。",
                hint = "窗口外的写动作不会补做。把已经做成的事和卡在哪说清楚，让用户决定下一步。"
            )
            Phase.Within -> null
        }
    }

    /** 时长的说法（回执共用）：向上取整到秒，整分钟说分钟，否则「M 分 S 秒」。 */
    fun describeDuration(ms: Long): String {
        if (ms <= 0L) return "0 秒"
        val sec = (ms + 999L) / 1000L
        val m = sec / 60L
        val s = sec % 60L
        return when {
            m == 0L -> "$s 秒"
            s == 0L -> "$m 分钟"
            else -> "$m 分 $s 秒"
        }
    }

    /**
     * 清掉上一回合的动作窗。
     *
     * 供 [com.beichen.polaris.AppGraph.resetAll] 与 `RealAgentLoop.runTurn` 入口调用：
     * 窗是「这一回合的时间约定」，不是会话级偏好——不清的话下一轮第一个写动作就被旧窗拦住。
     */
    fun reset() {
        active = null
    }
}
