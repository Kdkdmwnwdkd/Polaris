package com.beichen.polaris.ui

import android.app.Application
import com.beichen.polaris.core.settings.SettingId
import com.beichen.polaris.core.settings.SettingUndo
import com.beichen.polaris.core.settings.SettingValue

/**
 * 外观三项的读写端口（§11.21.3 未做项 ⑥）。
 *
 * 为什么单独一个文件：`SettingsFacade` 与 `SettingUndo` 都是纯 JVM 可测的，
 * 而这里的实现必须碰 `AppearanceState`（Compose 单例，写方法要 `Context`）。
 * 把 Android 依赖关在这一个函数里，`SettingsFacade` 就能继续在单测里跑。
 *
 * ## 为什么写入要再归一一次明暗模式
 *
 * 撤销写回的值来自 15 秒前的内存快照，正常都是 `SYSTEM/LIGHT/DARK` 三个名字。
 * 但手改过备份、或从旧版本带过来的值可能不是——`ThemeMode.valueOf` 遇到认不出的
 * 字符串会抛异常，而异常逃出去就是**外观设置崩了**，比「回到跟随系统」严重得多。
 * 归一后再 `valueOf`，坏值退到 SYSTEM。
 */
internal fun appearanceLookPort(app: Application): LookPort = object : LookPort {

    override fun read(id: SettingId): SettingValue? = when (id) {
        SettingId.THEME_MODE -> SettingValue.Theme(AppearanceState.themeMode.name)
        SettingId.ACCENT -> SettingValue.Accent(AppearanceState.accentHex)
        SettingId.DYNAMIC_COLOR -> SettingValue.Flag(AppearanceState.dynamicColor)
        else -> null
    }

    override fun write(v: SettingValue): Boolean = when (v) {
        is SettingValue.Theme -> {
            val mode = runCatching { ThemeMode.valueOf(SettingUndo.themeMode(v.mode)) }.getOrNull()
            if (mode == null) {
                false
            } else {
                AppearanceState.setThemeMode(app, mode)
                true
            }
        }
        is SettingValue.Accent -> {
            // 传原始串：单例内部会解析成 Color 再 `toHexString()`，非法值落成 null（默认色）。
            AppearanceState.setAccent(app, v.hex)
            true
        }
        // 只可能是「动态取色」：applyRaw 只在 kind == LOOK 时调到这里。
        is SettingValue.Flag -> {
            AppearanceState.setDynamicColor(app, v.on)
            true
        }
        else -> false
    }
}
