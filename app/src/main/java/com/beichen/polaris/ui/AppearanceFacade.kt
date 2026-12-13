package com.beichen.polaris.ui

import com.beichen.polaris.core.ConfigStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 聊天外观域（hotfix32 / 3.1 第三批拆分，自 ChatViewModel 原地搬出）。
 *
 * 为什么能独立成块：背景图只做「一个 SAF URI + 一个浓度，落 ConfigStore」，
 * 不读会话、不碰渲染——设置页写、对话页读，两侧都只经 StateFlow。
 *
 * 位图不落 App 存储，只存 SAF URI（原实现注释的约束原样保留）；
 * 浓度 clamp 在 ConfigStore 内，这里只透传。
 *
 * 2026-12-13（§11.21.3 ⑤）：背景写入改为经 [BackgroundPort]，供设置撤销的「写回」
 * 复用同一扇门。可读性校验放在这里，因为只有这一层够得着 `ContentResolver`；
 * `SettingsFacade` / `SettingUndo` 都不碰 Android。
 */
internal class AppearanceFacade(
    private val configStore: ConfigStore,
    /**
     * 「这个 URI 现在还读得到吗」。
     *
     * 默认恒真只用于未接线的单测；生产由 VM 传 `ContentResolver.openInputStream` 探测。
     * 不探测就写回旧图，结果是「撤销成功」+ 白背景——这一项最贵的错。
     */
    private val readable: (String) -> Boolean = { true },
) : BackgroundPort {

    // 真机反馈「我可以用我照片的壁纸当成壁纸」——动态取色只染控件色，
    // 这里给的是照片本体当对话页背景。
    private val _chatBackgroundUri = MutableStateFlow(configStore.chatBackgroundUri())
    val chatBackgroundUri: StateFlow<String?> = _chatBackgroundUri.asStateFlow()

    private val _chatBackgroundAlpha = MutableStateFlow(configStore.chatBackgroundAlpha())
    val chatBackgroundAlpha: StateFlow<Float> = _chatBackgroundAlpha.asStateFlow()

    override fun read(): String? = _chatBackgroundUri.value

    /**
     * 设置/清除背景图（uri = SAF content:// 字符串；null = 清除）。
     *
     * 非 null 时**先验可读再落盘**：写进去之后才发现读不到，屏幕上已经是白的了。
     * 返回 false 由调用方（撤销气泡）翻译成「原来那张可能已被删除或权限被收回」。
     */
    override fun write(uri: String?): Boolean {
        if (uri != null && !runCatching { readable(uri) }.getOrDefault(false)) return false
        configStore.setChatBackgroundUri(uri)
        _chatBackgroundUri.value = configStore.chatBackgroundUri()
        return true
    }

    /** 调背景图浓度（clamp 在 ConfigStore 内，这里只透传）。 */
    fun setChatBackgroundAlpha(alpha: Float) {
        configStore.setChatBackgroundAlpha(alpha)
        _chatBackgroundAlpha.value = configStore.chatBackgroundAlpha()
    }
}
