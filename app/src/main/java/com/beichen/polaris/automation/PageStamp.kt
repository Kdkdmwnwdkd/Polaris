package com.beichen.polaris.automation

import com.beichen.polaris.core.pit.PitStamp

/**
 * 最近一次看到的**这一屏结构指纹**（§11.21.8 最后一格：单 Activity 的页面特征）。
 *
 * ## 它解决什么
 *
 * `DeviceContextStore` 的页面段只认 Activity 类名。Flutter / ReactNative / Compose /
 * 单 Activity+Fragment 的 App 全应用只有一个类名，于是首页与支付页在坑图里仍是
 * 同一条记录。结构指纹由 [PitStamp] 从无障碍树的资源 id 算出，**不依赖类名**，
 * 补的正是这一半。
 *
 * ## 为什么缓存而不是每次现算
 *
 * 位置键在 `ToolExecutor` 里、动作**执行之前**算出；而指纹要读整棵无障碍树。
 * 如果让 `PitSite` 每次临时抓树：一次点击要多遍历一遍界面，可能拿到过渡态，
 * 还可能把「点完之后」的树算成「点之前」的键。所以由已经有树的两个地方写入：
 *
 *  - `ui_tree` 读屏时（模型几乎总是先读屏再点）；
 *  - `runOnService` 动作前后各一次（模型没读屏直接点、或上一步换了屏）。
 *
 * ## 三条边界（错了都不报错，只会指错门牌）
 *
 *  - **绑定包名**：指纹是「某个 App 的某一屏」，换了 App 旧指纹必须作废。查询时
 *    传入当前前台包名，不一致就返回空串。不是靠窗口事件清缓存——事件会丢。
 *  - **同一条新鲜度**：与 `DeviceContextStore.foregroundPackageFresh()` 同为 60 秒，
 *    超时返回空串。几分钟前的指纹配上刚才的包名会拼出用户没去过的键。
 *  - **拿不到证据就清空**：`remember(pkg, "")` 会把旧指纹覆盖成空串。自绘界面
 *    （没有资源 id）与 <3 个地标的页面必须让键退回 Activity 级，**不能沿用上一屏的
 *    指纹**——那会把两屏合并成一个坑，比不区分更误导。
 *
 * 单实例、无 Android 依赖：JVM 单测与 harness 可直接断言。
 */
object PageStamp {

    /**
     * 指纹有效期，与 `DeviceContextStore.FOREGROUND_FRESH_MS` 同值。
     *
     * 不引用对方私有常量是为了让本对象保持零 Android 依赖（DeviceContextStore 有
     * `android.content.Context` 参数）。改一处必须改另一处——两者是「同一份前台证据」
     * 的两半，新鲜度分叉会出现「包名是现在的、指纹是上辈子的」。
     */
    private const val FRESH_MS = 60_000L

    /** 一次原子替换的状态，避免分字段读写看到「新包名 + 旧指纹」。 */
    private data class Held(val pkg: String, val stamp: String, val at: Long)

    @Volatile
    private var held: Held? = null

    /**
     * 记下这一屏的指纹。
     *
     * @param pkg 这一屏的包名（通常来自 `UiTreeSnapshot.rootPackage`）；空白 = 不知道是哪一屏，
     *   直接清空——不知道归属的指纹比没有更危险。
     * @param stamp [PitStamp.of] 的输出；空串或畸形值都会被存成空串（等于清掉旧指纹）。
     * @param now 单调时钟毫秒，测试可注入。
     */
    fun remember(pkg: String, stamp: String, now: Long = nowMs()) {
        val p = pkg.trim()
        if (p.isEmpty()) {
            held = null
            return
        }
        val s = stamp.trim()
        held = Held(p, if (PitStamp.isStamp(s)) s else "", now)
    }

    /**
     * 当前可用的指纹；拿不到返回空串（键退回 Activity/App 级）。
     *
     * @param pkg 当前前台包名；与记录不一致或为空时返回空串（换 App 即作废）。
     * @param maxAgeMs 最大年龄，默认 [FRESH_MS]。
     * @param now 单调时钟毫秒，测试可注入。
     */
    fun fresh(pkg: String, maxAgeMs: Long = FRESH_MS, now: Long = nowMs()): String {
        val p = pkg.trim()
        if (p.isEmpty()) return ""
        val h = held ?: return ""
        if (h.pkg != p || h.stamp.isEmpty()) return ""
        val age = now - h.at
        return if (age in 0..maxAgeMs) h.stamp else ""
    }

    /** 作废（自绘界面、读树失败、切 App 时用）。 */
    fun invalidate() {
        held = null
    }

    /**
     * 清空缓存给 AppGraph.resetAll / harness 用。
     *
     * 与 [invalidate] 同一个动作：测试之间必须清，否则上一个用例的屏会算进下一个用例的键。
     */
    fun reset() {
        held = null
    }

    /** 单调时钟：改系统时间/时区不影响新鲜度判定。 */
    private fun nowMs(): Long = System.nanoTime() / 1_000_000L
}
