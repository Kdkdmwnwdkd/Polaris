package com.beichen.polaris.automation

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.agent.ThermalGuard
import com.beichen.polaris.core.time.Monotonic

/**
 * §11.17.6 (1) 过热监听的 Android 接线：把 `PowerManager` 的热状态喂给 [ThermalGuard]。
 *
 * ## 为什么在 app 层
 *
 * 判定（三档、降温迟滞、限速等待、停档回执）全在零 Android 的 [ThermalGuard] 里；
 * 这里只做两件 Android 才能做的事：
 *
 * - **注册监听**：`PowerManager.addThermalStatusListener`（API 29+）。低于 Android 10
 *   没有这个接口，直接留一条日志不启用（老系统本来也不报热状态，不能猜）。
 * - **注册当下先读一次**：`currentThermalStatus`——手机可能在 App 启动前就热着，
 *   等着「下一次变化」才上报的话，最热的那一段时间恰好没有保护。
 *
 * ## 失败语义
 *
 * 注册失败只留日志、不挡启动：过热保护是加分项，不能因为它让 App 起不来。
 * 不回滚 [ThermalGuard] 的既有状态（可能已经由别处喂过）。
 *
 * 装在 `BootSequence` 的 `THERMAL_WATCH` 步（`LOGGER` 之后、`DEVICE_PROBE` 之前）。
 */
object ThermalWatcher {

    private const val TAG = "Thermal"

    /** 装一次：注册热状态监听，并把当前状态先喂给 [ThermalGuard]。 */
    fun install(app: Application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AgentLogger.i(TAG, "系统低于 Android 10，没有热状态接口，过热保护不启用")
            return
        }
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        runCatching {
            pm.addThermalStatusListener(PowerManager.OnThermalStatusChangedListener { status ->
                val effective = ThermalGuard.observe(status, Monotonic.nowMs())
                AgentLogger.i(
                    TAG,
                    "热状态变化 ${ThermalGuard.describeStatus(status)} → 生效 " +
                        "${ThermalGuard.describeStatus(effective)}（档 ${ThermalGuard.tier()}）"
                )
            })
            // 注册当下先确认一次：手机可能已经热着，别等下一次变化。
            val now = Monotonic.nowMs()
            val effective = ThermalGuard.observe(pm.currentThermalStatus, now)
            AgentLogger.i(TAG, "过热监听已装：当前 ${ThermalGuard.describeStatus(effective)}（档 ${ThermalGuard.tier()}）")
        }.onFailure {
            AgentLogger.w(TAG, "过热监听注册失败（不挡启动）：${it.message}")
        }
    }
}
