package com.beichen.polaris.core.agent

/**
 * §11.17.6 (1)：手机过热保护——「它突然变笨了」多半是热，不是模型不行。
 *
 * ## 为什么要有这一层
 *
 * 一个 agent 连续跑二十分钟，CPU 和 NPU 一起烧，机身烫手，然后系统降频——
 * 表现就是「它突然变笨了」。用户不会认为是散热问题，会认为是模型不行。
 * 这一层把 Android 的热状态（`PowerManager` 的 0–6 档）翻成三件事：
 *
 * | 生效档 | 系统状态 | 做什么 |
 * |---|---|---|
 * | 正常 | NONE(0) / LIGHT(1) | 照常 |
 * | 限速 | MODERATE(2) / SEVERE(3) | 每次真正执行工具前多等 [PACE_MODERATE_MS] / [PACE_SEVERE_MS] |
 * | 停止 | CRITICAL(4) / EMERGENCY(5) / SHUTDOWN(6) | 一切工具调用都拦下（读屏也在烧 CPU） |
 *
 * 停止档的回执要明说「不是模型不行」并叫模型直接告诉用户先歇一歇——模型拿到
 * 失败若只看到「被拦了」，会换个工具再试，反而继续烧 CPU。
 *
 * ## 两条口径（写歪了都不报错，只会把保护做成噪声或摆设）
 *
 * - **升温立即生效，降温要等冷却**：从高档回落时，低档必须连续保持 [COOL_MS] 才生效，
 *   期间任何一次回升都重置计时。手机刚离开「危急」就说「好了」，下一秒又冲回去——
 *   来回翻会让工具一会儿拦一会儿放行，用户和模型都读不懂。
 * - **只停设备动作，不替模型收尾**：停档只拦工具调用、不改 `TurnExit`、不改回合状态；
 *   温度回落（冷却满）后自动恢复。保护是环境状态，不随回合清场（[reset] 只供
 *   [com.beichen.polaris.AppGraph.resetAll] 与测试）。
 *
 * 纯对象、零 Android 依赖，可在 JVM harness 与变异门禁里直接打靶。
 * 进程级单例（与 [ActionWindow] / [TaskDeadline] 同构）；系统状态由 app 层
 * `ThermalWatcher` 经 `PowerManager.addThermalStatusListener` 喂给 [observe]。
 */
object ThermalGuard {

    /** Android `PowerManager` 热状态取值上限（`THERMAL_STATUS_SHUTDOWN = 6`）。 */
    const val MAX_STATUS: Int = 6

    /** 降档迟滞：温度回落后，低档要连续保持这么久（毫秒）才算真的降下来。 */
    const val COOL_MS: Long = 60_000L

    /** 中度过热（2）时每次真正执行前补的等待（毫秒）。 */
    const val PACE_MODERATE_MS: Long = 400L

    /** 严重过热（3）时每次真正执行前补的等待（毫秒）。 */
    const val PACE_SEVERE_MS: Long = 1_500L

    /** 从这一档起只「限速」：MODERATE(2) / SEVERE(3)。 */
    const val THROTTLE_AT: Int = 2

    /** 从这一档起「停止」：CRITICAL(4) / EMERGENCY(5) / SHUTDOWN(6)。 */
    const val STOP_AT: Int = 4

    /** 三档动作。 */
    enum class Tier {
        /** 正常：不加等待、不拦。 */
        NORMAL,

        /** 限速：每次真正执行前补一段等待，给 CPU 喘口气。 */
        THROTTLE,

        /** 停止：一切工具调用都拦下，让手机先凉下来。 */
        STOP,
    }

    /** 停档拦截回执（[ToolExecutor] 直接翻成 `ToolResult.fail`）。 */
    data class Block(val code: String, val message: String, val hint: String)

    @Volatile
    private var effective: Int = 0

    /** 第一次观察到低于当前生效档的时间（单调毫秒）；-1 = 当前没有在冷却计时。 */
    @Volatile
    private var lowerSinceMono: Long = -1L

    /** 脏值夹到 0..[MAX_STATUS]：坏输入不能变成「永远停」或「永远不会热」。 */
    fun clampStatus(raw: Int): Int = raw.coerceIn(0, MAX_STATUS)

    /** 某个系统状态对应哪一档（不含迟滞，只看值本身）。 */
    fun tierOf(status: Int): Tier = when {
        status >= STOP_AT -> Tier.STOP
        status >= THROTTLE_AT -> Tier.THROTTLE
        else -> Tier.NORMAL
    }

    /** 当前生效的系统状态（迟滞后，0..6）。 */
    fun effectiveStatus(): Int = effective

    /** 当前生效的档（迟滞后）。 */
    fun tier(): Tier = tierOf(effective)

    /**
     * 收到一次系统热状态（0..6）。
     *
     * 升温（含同档）立即生效并清掉降温计时；降温要低档连续保持 [COOL_MS] 才生效，
     * 冷却期间任何一次回升都会让计时从头开始。返回生效后的状态。
     */
    @Synchronized
    fun observe(rawStatus: Int, nowMonoMs: Long): Int {
        val raw = clampStatus(rawStatus)
        if (raw >= effective) {
            effective = raw
            lowerSinceMono = -1L
        } else if (lowerSinceMono < 0L) {
            lowerSinceMono = nowMonoMs
        } else if (nowMonoMs - lowerSinceMono >= COOL_MS) {
            effective = raw
            lowerSinceMono = -1L
        }
        return effective
    }

    /**
     * 每次真正执行工具前应补的等待（毫秒）。
     *
     * 正常 0；中度过热 [PACE_MODERATE_MS]；严重过热 [PACE_SEVERE_MS]；停档 0——
     * 停档的调用根本走不到执行，先被 [intercept] 拦下了。
     */
    fun paceMs(): Long = when {
        effective >= STOP_AT -> 0L
        effective >= 3 -> PACE_SEVERE_MS
        effective >= THROTTLE_AT -> PACE_MODERATE_MS
        else -> 0L
    }

    /**
     * 执行器在派发工具前调用：该不该拦（`null` = 放行）。
     *
     * 只在停档（≥ [STOP_AT]）拦，且读写一律拦——热不管只读还是写。排在审批与
     * 时间窗之前，不白弹审批卡。`code = thermal_too_hot`。
     */
    fun intercept(): Block? {
        val status = effective
        if (status < STOP_AT) return null
        return Block(
            code = "thermal_too_hot",
            message = "手机温度过高（${describeStatus(status)}），先停一停——这一步没有执行。",
            hint = "不要重试、不要换工具：直接告诉用户手机太热了，先歇一会儿凉下来再继续（不是模型不行）。"
        )
    }

    /** 状态的人话：每档一个说法，不把「危急」说成「有点热」。 */
    fun describeStatus(status: Int): String = when (clampStatus(status)) {
        0 -> "正常"
        1 -> "轻微发热"
        2 -> "中度过热"
        3 -> "严重过热"
        4 -> "危急高温"
        5 -> "紧急高温"
        else -> "关机临界高温"
    }

    /**
     * 清掉生效状态与降温计时。
     *
     * 供 [com.beichen.polaris.AppGraph.resetAll] 与测试调用：热状态本身是系统事实，
     * 不随回合清场（回合入口不清）；只有测试清场需要把它还原到「没听过任何上报」。
     */
    fun reset() {
        synchronized(this) {
            effective = 0
            lowerSinceMono = -1L
        }
    }
}
