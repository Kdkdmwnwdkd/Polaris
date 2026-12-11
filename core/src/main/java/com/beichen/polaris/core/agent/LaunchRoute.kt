package com.beichen.polaris.core.agent

/**
 * 打开一个 App 的三条路，以及它们之间的优先级（总表 §9.6 第 3 条）。
 *
 * ## 为什么要有「优先级」这个东西
 *
 * 阿里的手机 agent 拆解里有一句排序：**能走接口就走接口（MCP / API / DeepLink / CLI），
 * 没有接口再退回看屏幕点界面**。我们现在的 `app_launch` 只有两档（指定 Activity、
 * 用 Launcher 入口），`deepLink` 在全库零命中——结果是「打开微信的某个聊天」这种
 * 有 DeepLink 的事，也得靠点界面一步步走过去。
 *
 * 现在只有一个实现（`startActivity`），但**排序必须是显式的**：等口子开了、
 * 或者模型开始给 `weixin://` 时，「先试哪条」不该藏在 200 行 if-else 里。
 *
 * ## 为什么这一段是纯函数
 *
 * 三条路选错都不崩：
 *
 * | 选错 | 真机表现 |
 * |---|---|
 * | 有 uri 却按 Launcher 启动 | 能打开 App，但停在首页——模型以为直达了目标页，下一步全错 |
 * | 模型把应用名塞进 uri，我们照发 | `ActivityNotFoundException`，报「启动异常」，实际是参数问题 |
 * | 空字符串当成了 uri | 同上，而且这条最容易发生（模型常传 `""`） |
 *
 * 所以判断放在这里，Android 那边只负责执行。
 */
sealed interface LaunchRoute {

    /** 用 DeepLink 直达某个页面。 */
    data class DeepLink(val uri: String) : LaunchRoute

    /** 按组件名启动（模型明确给了 Activity）。 */
    data class Component(val className: String) : LaunchRoute

    /** 只能走 Launcher 入口——打开 App，但到哪一页由 App 自己决定。 */
    data class Launcher(val packageName: String) : LaunchRoute
}

object LaunchPlanner {

    /**
     * 决定这次启动走哪条路。
     *
     * 优先级：**DeepLink > 指定组件 > Launcher**。
     *
     * 为什么 uri 排在 activity 前面：uri 是「到哪一页」，activity 只是「哪个入口」。
     * 两个都给时，说明模型想直达；按 activity 启动会静默降级成「打开首页」，
     * 而调用方拿到的仍是成功——这是最难查的一种。
     *
     * @param uri 模型给的 DeepLink；空白 / 不像链接都当作没给（见 [looksLikeUri]）
     * @param activity 模型给的 Activity 全类名
     * @param packageName 已解析出的包名（DeepLink 时用来限定目标 App，避免系统弹选择器）
     */
    fun plan(uri: String?, activity: String?, packageName: String): LaunchRoute {
        val u = uri?.trim().orEmpty()
        if (looksLikeUri(u)) return LaunchRoute.DeepLink(u)

        val a = activity?.trim().orEmpty()
        if (a.isNotEmpty()) return LaunchRoute.Component(a)

        return LaunchRoute.Launcher(packageName)
    }

    /**
     * 这段字符串像不像一个能交给系统的链接。
     *
     * 只认两种：带 `://` 的（`weixin://`、`https://`、`alipays://`），
     * 和 `intent:` 开头的（`intent://…#Intent;package=…;end`）。
     *
     * 为什么不「非空就当 uri」：模型很爱把应用名原样填进第二个参数
     * （`uri = "微信"`）。照发就是 `ActivityNotFoundException`，
     * 报出来是「启动异常」，看代码的人会去查包名和权限，而真正的原因是
     * 一个本该被当成「没给」的参数。
     */
    fun looksLikeUri(s: String): Boolean =
        s.contains("://") || s.startsWith("intent:")
}
