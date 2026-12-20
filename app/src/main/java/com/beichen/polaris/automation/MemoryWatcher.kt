package com.beichen.polaris.automation

import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.AppScope
import com.beichen.polaris.core.agent.MemoryGuard
import com.beichen.polaris.runtime.lease.LeaseRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * §11.17.6 (2) 长跑内存看门的 Android 接线：定时采样 + 告急/自净化时提前卸空闲资源。
 *
 * ## 为什么在 app 层
 *
 * 判定（三档水位、降档迟滞、告急拦截、低内存预算收敛）全在零 Android 的
 * [MemoryGuard] 里，执行器每次调用前已顺手采过一次。这里只做两件 app/进程级的事：
 *
 * - **底拍采样**：`ToolExecutor` 只在调用工具时采样；用户长考、等模型回复的时段
 *   没有采样点。60 秒一次的底拍补上这段空白，「连续跑 8 小时的堆曲线」才是连续的。
 *   复用协程 `delay`（不是 AlarmManager）：进程活着才走，不为采样专门唤醒休眠设备。
 * - **把告急/自净化接到空闲卸载**：`MemoryGuard.onCritical`（告急时）与 `onTrim`
 *   （每 120 次采样，对应「跑久了主动清一次」）都调 `LeaseRegistry.releaseIdleNow()`——
 *   不等 30 分钟空闲阈值，立刻卸掉没人用且可安全释放的租约（本地模型、终端池）。
 *
 * ## 失败语义
 *
 * 协程里的采样与回调都包了 `runCatching`：观测是旁路，失败只留痕不崩进程。
 * 回调本身在 [MemoryGuard] 内也是 `runCatching` 包着的，读不到租约数不挡采样。
 *
 * 装在 `BootSequence` 的 `MEMORY_WATCH` 步（`LEASE` 之后、`DEVICE_PROBE` 之前）。
 */
object MemoryWatcher {

    private const val TAG = "Memory"

    /** 底拍间隔：60 秒。 */
    const val SAMPLE_INTERVAL_MS = 60_000L

    @Volatile
    private var job: Job? = null

    /**
     * 装一次：注册告急/自净化回调，并启动底拍采样（幂等）。
     *
     * 默认作用域是 [AppScope.app]：节拍器要活到进程结束，不该跟着某个实例走。
     */
    fun install(scope: CoroutineScope = AppScope.app) {
        MemoryGuard.onCritical = {
            val released = runCatching { LeaseRegistry.releaseIdleNow() }.getOrDefault(0)
            AgentLogger.w(
                TAG,
                "内存告急（${MemoryGuard.summary()}）：提前卸掉 $released 个空闲资源"
            )
        }
        MemoryGuard.onTrim = {
            val released = runCatching { LeaseRegistry.releaseIdleNow() }.getOrDefault(0)
            AgentLogger.i(
                TAG,
                "长跑自净化（${MemoryGuard.summary()}）：卸掉 $released 个空闲资源"
            )
        }
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                delay(SAMPLE_INTERVAL_MS)
                runCatching { MemoryGuard.sample() }
            }
        }
    }

    /**
     * 停掉底拍并断开两个回调（仅供 [com.beichen.polaris.AppGraph.resetAll] 与测试调用）。
     *
     * 两个回调都要清：只停 job 的话，下一个用例里 MemoryGuard 告急仍会调用到
     * 上一个用例（或已重置的 LeaseRegistry）注册的闭包，表现成「没装也触发了一次卸载」。
     */
    fun reset() {
        job?.cancel()
        job = null
        MemoryGuard.onCritical = null
        MemoryGuard.onTrim = null
    }
}
