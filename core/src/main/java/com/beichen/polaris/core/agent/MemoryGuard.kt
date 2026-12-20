package com.beichen.polaris.core.agent

/**
 * §11.17.6 (2)：跑久了会漏内存——「它突然不动了」可能是堆满到被系统杀，
 * 不是模型不行，也不是指令写错。
 *
 * ## 为什么要有这一层
 *
 * §11.14 记过 AutoX.js 的实测：脚本跑几个小时后越来越慢，最后被系统杀掉。
 * 两个原因——截图 Bitmap 没回收、日志越堆越多。那时留下三个没人答得上来的问题：
 * **每次截图回收了吗？日志有没有上限？连续跑 8 小时后堆内存曲线是什么形状？**
 * 前两个后来各自补齐（截图有 `recycle()`、日志有 500 条内存环 + 2MB 轮转）；
 * 第三个一直没有观测点——出问题时只能看到「进程没了」，看不到它是一路涨上去的。
 *
 * 这一层做三件事，全部是纯逻辑、零 Android 依赖：
 *
 * 1. **堆水位采样与曲线**（[observe] / [sample] / [curve]）：环形缓冲固定上限
 *    [HISTORY_CAP]，自己不会成为新的泄漏源；`summary()` 一句话答完「现在多少、
 *    最高到过多少、采样了几次」。
 * 2. **水位三档**：正常 / 偏紧（≥ [TIGHT_PERCENT]%）/ 告急（≥ [CRITICAL_PERCENT]%）。
 *    告急时 [intercept] 返回拦截（`memory_too_low`），执行器把工具调用拦下——
 *    不等系统把整个进程杀掉；模型收到明确回执后收尾，把已完成的部分交给用户。
 * 3. **低内存机型自动收敛**（[convergeBudget]）：IRIDIS 的「低内存机型自动收敛」——
 *    堆上限 ≤ [LOW_RAM_MAX_HEAP_BYTES] 的机器，上下文预算先打到 3/5，
 *    还没发请求就先省下一截；不是等 OOM 了再回头砍。
 *
 * ## 两条口径（写歪了都不报错，只会把保护做成噪声或摆设）
 *
 * - **升档立即生效，降档要连续 [COOL_SAMPLES] 次确认**：一次 GC 就能把水位
 *   从 90% 打到 50%，若一次采样就解除拦截，下一步又冲回 90%——用户看到的是
 *   「一会儿能跑一会儿不能跑」。和过热保护同一条思路：确认回落了再放行。
 * - **脏值不改档、不记采样**：`maxBytes <= 0` 或 `usedBytes < 0`（运行时还没报数、
 *   系统读不到）只表示「这次不知道」，不能把它当成「内存很宽裕」把告急档清掉。
 *
 * ## 与其它层的关系
 *
 * - 采样由 `ToolExecutor` 每次调用前顺手做一次（轻：只读 `Runtime` 两个数）；
 *   app 层 `MemoryWatcher` 再以 60 秒为底拍补采，闲时也有曲线。
 * - 告急 / 每 [TRIM_EVERY_SAMPLES] 次采样的「长跑自净化」通过回调交给 app 层：
 *   `MemoryWatcher.install` 把它接到 `LeaseRegistry.releaseIdleNow()`——不等空闲
 *   30 分钟，立刻卸掉没人用且可安全释放的资源（本地模型、终端池）。
 * - 内存是**设备状态**，不随回合清场（[reset] 只供
 *   [com.beichen.polaris.AppGraph.resetAll] 与测试调用，且保留已注册的回调——
 *   清掉回调等于把保护断开）。
 */
object MemoryGuard {

    /** 偏紧阈值（百分比，含）：堆已用 ≥ 70% 算偏紧。 */
    const val TIGHT_PERCENT: Int = 70

    /** 告急阈值（百分比，含）：堆已用 ≥ 85% 直接拦调用。 */
    const val CRITICAL_PERCENT: Int = 85

    /** 低内存机型的堆上限：≤ 256MB 按低内存自动收敛。 */
    const val LOW_RAM_MAX_HEAP_BYTES: Long = 256L * 1024 * 1024

    /** 低内存收敛比例：预算取配置的 3/5。 */
    const val LOW_RAM_NUM: Int = 3

    /** 低内存收敛分母。 */
    const val LOW_RAM_DEN: Int = 5

    /** 曲线环形缓冲上限：超过丢最旧，**固定上限**防止保护自己泄漏。 */
    const val HISTORY_CAP: Int = 240

    /** 降档迟滞：低档要连续这么多次采样才真的降下来（防 GC 抖动来回翻）。 */
    const val COOL_SAMPLES: Int = 2

    /** 长跑自净化周期：每这么多次采样触发一次「卸掉空闲资源」。 */
    const val TRIM_EVERY_SAMPLES: Long = 120L

    /** 堆水位三档。 */
    enum class Pressure(val label: String) {
        /** 正常：照常跑。 */
        NORMAL("正常"),

        /** 偏紧：先记着，暂不拦（低内存收敛与自净化会更快发生）。 */
        TIGHT("偏紧"),

        /** 告急：拦下工具调用，让模型收尾。 */
        CRITICAL("告急"),
    }

    /** 一次采样（曲线上的一个点）。 */
    data class Sample(
        val usedBytes: Long,
        val maxBytes: Long,
        val percent: Int,
        val pressure: Pressure,
        val atMonoMs: Long,
    )

    /** 告急拦截回执（[ToolExecutor] 直接翻成 `ToolResult.fail`）。 */
    data class Block(val code: String, val message: String, val hint: String)

    /**
     * 进入告急档时触发一次（回调由 app 层 `MemoryWatcher.install` 注册）。
     *
     * 保留可空：`reset()` 不清它——回调是启动期接线，清了等于把保护断开。
     */
    @Volatile
    var onCritical: (() -> Unit)? = null

    /**
     * 长跑自净化：每 [TRIM_EVERY_SAMPLES] 次采样触发一次。
     *
     * 对应 AutoX.js 的「脚本内部计数到一定轮数主动重跑自己把状态清零」：
     * 不用等系统来回收，跑一阵子就主动把空闲资源卸掉。
     */
    @Volatile
    var onTrim: (() -> Unit)? = null

    private val history = ArrayDeque<Sample>()

    private var currentPressure: Pressure = Pressure.NORMAL

    /** 连续低于当前档的采样次数（降档迟滞用）。 */
    private var lowerStreak: Int = 0

    private var total: Long = 0L

    private var lastPct: Int = 0

    private var peakPct: Int = 0

    /** 堆占用百分比（向下取整，夹到 0..100）。脏值返回 0。 */
    fun percentOf(usedBytes: Long, maxBytes: Long): Int {
        if (maxBytes <= 0L || usedBytes <= 0L) return 0
        if (usedBytes >= maxBytes) return 100
        return ((usedBytes * 100L) / maxBytes).toInt().coerceIn(0, 100)
    }

    /**
     * 按水位百分比判档（纯函数，不含迟滞）。
     *
     * 用整数交叉相乘比较（`used * 100 >= max * 阈值`）而不是拿四舍五入后的百分比比：
     * 84.6% 不该被当成 85% 报「告急」，边界差一点结果就反了。
     * 脏值（`maxBytes <= 0` 或 `usedBytes < 0`）返回 [Pressure.NORMAL]——
     * 调用方（[observe]）会先挡掉脏值，这里只是给纯函数一个不抛的兜底。
     */
    fun classify(usedBytes: Long, maxBytes: Long): Pressure {
        if (maxBytes <= 0L || usedBytes < 0L) return Pressure.NORMAL
        if (usedBytes * 100L >= maxBytes * CRITICAL_PERCENT) return Pressure.CRITICAL
        if (usedBytes * 100L >= maxBytes * TIGHT_PERCENT) return Pressure.TIGHT
        return Pressure.NORMAL
    }

    /**
     * 收到一次堆水位。
     *
     * 升档立即生效；降档要低档连续 [COOL_SAMPLES] 次才生效（中间任何一次不低就重来）。
     * 脏值忽略：不改档、不记采样、不计数、不触发回调。返回生效后的档位。
     */
    @Synchronized
    fun observe(usedBytes: Long, maxBytes: Long, nowMonoMs: Long): Pressure {
        if (maxBytes <= 0L || usedBytes < 0L) return currentPressure
        val raw = classify(usedBytes, maxBytes)
        val prev = currentPressure
        if (raw < currentPressure) {
            lowerStreak++
            if (lowerStreak >= COOL_SAMPLES) {
                currentPressure = raw
                lowerStreak = 0
            }
        } else {
            currentPressure = raw
            lowerStreak = 0
        }
        val pct = percentOf(usedBytes, maxBytes)
        lastPct = pct
        if (pct > peakPct) peakPct = pct
        total++
        history.addLast(Sample(usedBytes, maxBytes, pct, currentPressure, nowMonoMs))
        while (history.size > HISTORY_CAP) history.removeFirst()
        if (currentPressure == Pressure.CRITICAL && prev != Pressure.CRITICAL) {
            runCatching { onCritical?.invoke() }
        }
        if (total % TRIM_EVERY_SAMPLES == 0L) {
            runCatching { onTrim?.invoke() }
        }
        return currentPressure
    }

    /**
     * 现场采一次堆水位并交给 [observe]。
     *
     * `used = totalMemory() - freeMemory()`（JVM 当前已用）、`max = maxMemory()`（堆上限）。
     * 默认时间源是 `System.nanoTime()` 换算毫秒（单调钟，不受墙钟调整影响）。
     */
    fun sample(nowMonoMs: Long = System.nanoTime() / 1_000_000L): Pressure {
        val rt = Runtime.getRuntime()
        return observe(rt.totalMemory() - rt.freeMemory(), rt.maxMemory(), nowMonoMs)
    }

    /** 当前生效档位。 */
    @Synchronized
    fun pressure(): Pressure = currentPressure

    /** 每次调用采样一次时，执行器在派发工具前调用：该不该拦（`null` = 放行）。 */
    @Synchronized
    fun intercept(): Block? {
        if (currentPressure != Pressure.CRITICAL) return null
        return Block(
            code = "memory_too_low",
            message = "内存告急（堆已用 $lastPct%），再调用工具可能被系统直接杀掉进程——这一步没有执行。",
            hint = "不要重试、不要换工具：先收尾，把已完成的部分告诉用户，等内存回落再继续。"
        )
    }

    /** 最近一次采样的堆占用百分比；从未采样时为 0。 */
    @Synchronized
    fun lastPercent(): Int = lastPct

    /** 历史峰值百分比（环形缓冲顶掉旧点也不丢）。 */
    @Synchronized
    fun peakPercent(): Int = peakPct

    /** 累计采样次数（含被环形缓冲顶掉的）。 */
    @Synchronized
    fun sampleCount(): Long = total

    /** 堆内存曲线（从旧到新的采样副本）。 */
    @Synchronized
    fun curve(): List<Sample> = history.toList()

    /**
     * 低内存机型判定：堆上限为正且 ≤ [LOW_RAM_MAX_HEAP_BYTES]。
     *
     * `maxHeapBytes <= 0`（读不到）不算低内存——不能因为未知把所有人的预算先砍了。
     */
    fun isLowRam(maxHeapBytes: Long): Boolean = maxHeapBytes in 1..LOW_RAM_MAX_HEAP_BYTES

    /**
     * 低内存机型自动收敛上下文预算：≤ [LOW_RAM_MAX_HEAP_BYTES] 时取
     * `configured * 3 / 5`（至少 1）；其余原样返回。
     *
     * 不收敛时返回**原值**（字符级相等），低内存时也不允许把正数算成 0——
     * 预算 0 会让 `fitToBudget` 把当前步都裁掉，模型等于什么都没看到。
     */
    fun convergeBudget(configuredTokens: Int, maxHeapBytes: Long): Int {
        if (configuredTokens <= 0) return configuredTokens
        if (!isLowRam(maxHeapBytes)) return configuredTokens
        return (configuredTokens.toLong() * LOW_RAM_NUM / LOW_RAM_DEN).toInt().coerceAtLeast(1)
    }

    /** 一句话人话：现在堆多少、峰值多少、档位、采样几次。 */
    @Synchronized
    fun summary(): String {
        if (total == 0L) return "尚未采样"
        return "堆 ${lastPct}%（峰值 $peakPct%），档位 ${currentPressure.label}，采样 $total 次"
    }

    /**
     * 清掉采样、曲线、档位与计数。
     *
     * 供 [com.beichen.polaris.AppGraph.resetAll] 与测试调用：内存是设备状态，
     * 不随回合清场。**不动 [onCritical] / [onTrim]**——那是 app 层装上的接线。
     */
    fun reset() {
        synchronized(this) {
            history.clear()
            currentPressure = Pressure.NORMAL
            lowerStreak = 0
            total = 0L
            lastPct = 0
            peakPct = 0
        }
    }
}
