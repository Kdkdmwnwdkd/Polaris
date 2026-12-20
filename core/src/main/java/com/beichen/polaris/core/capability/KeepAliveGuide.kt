package com.beichen.polaris.core.capability

/**
 * 省电策略 / 后台自启动的**机型放行指引**（§11.17.6 (3)）。
 *
 * ## 为什么这是一张表，不是一段 if
 *
 * 「后台一定会被杀，而且各家 ROM 杀法不一样」——同一句「把电池优化设为无限制」，
 * 在小米是「自启动 + 省电策略无限制」，在华为是「应用启动管理关掉自动」，
 * 在 vivo 是「后台高耗电」，在 OPPO 是「耗电管理」。写一篇通用文档没人看，
 * 正确做法是**检测到厂商 → 说清这一家该开什么 → 直接把用户送到那一页**。
 *
 * 本文件只做「厂商 → 候选页面（组件 / Action） + 人话提示」的纯映射，零 Android 依赖：
 *  - Activity 能不能打开，只有真机知道，所以每家给的是一串**按经验排序的候选**，
 *    app 层逐个尝试，打不开就换下一个，最后回落到系统通用的电池优化页；
 *  - 纯函数能进 JUnit / harness / 变异门禁，把「荣耀被当成华为」「realme 没认成 OPPO」
 *    这类映射错误当场拦下——它们不会崩溃，只会悄悄导错页。
 *
 * 边界如实写：这些页面是厂商私有 Activity，系统升级可能改名或删掉；所以每一家都
 * 必须在候选列表末尾接上两页系统通用入口，永远不能只靠私有页。
 */

/** 影响后台存活策略的厂商分组（只认这五家 + 其他）。 */
enum class DeviceVendor(val displayName: String) {
    XIAOMI("小米 / Redmi / POCO"),
    HUAWEI("华为"),
    HONOR("荣耀"),
    VIVO("vivo / iQOO"),
    OPPO("OPPO / realme / 一加"),
    OTHER("其他品牌")
}

/**
 * 由 `Build.MANUFACTURER` / `Build.BRAND` 认厂商。
 *
 * 两个字段都要看：有些机型 manufacturer 是 `Xiaomi`、brand 是 `Redmi`；
 * 子品牌（Redmi / POCO / iQOO / realme / 一加）必须并回母品牌，否则会落进 OTHER、
 * 拿不到对应那一页。统一转小写再匹配，大小写不能影响结果。
 */
fun vendorOf(manufacturer: String, brand: String = ""): DeviceVendor {
    val text = "${manufacturer.trim().lowercase()} ${brand.trim().lowercase()}"
    return when {
        listOf("xiaomi", "redmi", "poco").any { text.contains(it) } -> DeviceVendor.XIAOMI
        text.contains("honor") -> DeviceVendor.HONOR
        text.contains("huawei") -> DeviceVendor.HUAWEI
        listOf("vivo", "iqoo").any { text.contains(it) } -> DeviceVendor.VIVO
        listOf("oppo", "realme", "oneplus").any { text.contains(it) } -> DeviceVendor.OPPO
        else -> DeviceVendor.OTHER
    }
}

/**
 * 一个候选设置页。
 *
 * @param label 日志 / 断言用的人话名
 * @param component `包名/类名`；非空时按组件打开
 * @param action 系统 Action；`component` 为空时按 Action 打开
 * @param withPackageData 是否附带 `package:<本应用包名>` 数据（部分系统弹窗需要）
 */
data class KeepAlivePage(
    val label: String,
    val component: String = "",
    val action: String = "",
    val withPackageData: Boolean = false
)

/** 系统通用「请求加入电池优化白名单」弹窗（带 package 数据）。 */
const val ACTION_REQUEST_IGNORE_BATTERY = "android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"

/** 系统通用「电池优化」列表页（没有弹窗时的下位选择）。 */
const val ACTION_BATTERY_OPT_LIST = "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS"

/** 厂商私有入口（按尝试顺序）。其他品牌没有可直达的私有页，返回空表。 */
fun vendorPages(vendor: DeviceVendor): List<KeepAlivePage> = when (vendor) {
    DeviceVendor.XIAOMI -> listOf(
        KeepAlivePage(
            label = "小米 自启动管理",
            component = "com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity"
        )
    )
    DeviceVendor.HUAWEI -> listOf(
        KeepAlivePage(
            label = "华为 应用启动管理",
            component = "com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        ),
        KeepAlivePage(
            label = "华为 受保护应用",
            component = "com.huawei.systemmanager/com.huawei.systemmanager.optimize.process.ProtectActivity"
        )
    )
    DeviceVendor.HONOR -> listOf(
        KeepAlivePage(
            label = "荣耀 应用启动管理",
            component = "com.hihonor.systemmanager/com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        ),
        // 较老的荣耀机型仍是华为系包名。
        KeepAlivePage(
            label = "华为系 应用启动管理",
            component = "com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        )
    )
    DeviceVendor.VIVO -> listOf(
        KeepAlivePage(
            label = "vivo 自启动管理",
            component = "com.iqoo.secure/com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
        ),
        KeepAlivePage(
            label = "vivo 后台启动管理",
            component = "com.vivo.permissionmanager/com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
        )
    )
    DeviceVendor.OPPO -> listOf(
        KeepAlivePage(
            label = "OPPO 自启动管理",
            component = "com.coloros.safecenter/com.coloros.safecenter.permission.startup.StartupAppListActivity"
        ),
        KeepAlivePage(
            label = "OPPO 自启动管理（新版）",
            component = "com.oplus.safecenter/com.oplus.safecenter.permission.startup.StartupAppListActivity"
        ),
        KeepAlivePage(
            label = "OPPO 自启动管理（旧版）",
            component = "com.oppo.safe/com.oppo.safe.permission.startup.StartupAppListActivity"
        )
    )
    DeviceVendor.OTHER -> emptyList()
}

/**
 * 完整候选链：厂商私有页在前（能直达就直达），系统通用两页稳稳垫底。
 *
 * 顺序不能反：先弹系统电池优化弹窗对小米用户来说「只做了一半」——自启动与省电策略
 * 仍在另一页里；而私有页打不开时必须还有通用页兜底，不能直接静默失败。
 */
fun keepAlivePages(vendor: DeviceVendor): List<KeepAlivePage> =
    vendorPages(vendor) + listOf(
        KeepAlivePage(
            label = "电池优化白名单（系统弹窗）",
            action = ACTION_REQUEST_IGNORE_BATTERY,
            withPackageData = true
        ),
        KeepAlivePage(
            label = "电池优化列表",
            action = ACTION_BATTERY_OPT_LIST
        )
    )

/**
 * 点之前先告诉用户「这一家要开什么」。
 *
 * 只跳到页面、不说要改哪一项，用户进去只会看到一堆开关。文案按厂商直说关键词
 * （自启动 / 无限制 / 应用启动管理 / 后台高耗电），这是检测到省电策略后的那声提醒。
 */
fun keepAliveHint(vendor: DeviceVendor): String = when (vendor) {
    DeviceVendor.XIAOMI ->
        "检测到小米系系统：请在接下来的页面打开「自启动」，并把省电策略设为「无限制」。"
    DeviceVendor.HUAWEI ->
        "检测到华为系统：请在「应用启动管理」里关掉自动管理，允许自启动、关联启动和后台活动。"
    DeviceVendor.HONOR ->
        "检测到荣耀系统：请在「应用启动管理」里改为手动管理，允许自启动和后台活动。"
    DeviceVendor.VIVO ->
        "检测到 vivo 系系统：请在接下来的页面允许「自启动」，并把后台耗电设为允许。"
    DeviceVendor.OPPO ->
        "检测到 OPPO 系系统：请在接下来的页面允许「自启动」和后台运行。"
    DeviceVendor.OTHER ->
        "请把本应用加入电池优化白名单；若仍被系统停掉，再到「自启动 / 后台运行」里放行。"
}
