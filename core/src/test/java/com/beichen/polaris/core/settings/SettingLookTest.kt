package com.beichen.polaris.core.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 外观三项的撤销判定（§11.21.3 未做项 ⑥，2026-12-13）。
 *
 * 前一轮把「设置类改动的撤销」做在 `ConfigStore` 那六项上，外观被留了下来：
 * 它活在独立的 `AppearanceState` 单例里，写入口不在同一个地方。可用户不关心存储
 * 在哪——在设置页点错一个颜色，一样想撤。
 *
 * 这一组守的坏法全是「不报错、只是撤不对」：
 *
 *  - 把 `#ffffff` 与 `#FFFFFF` 当成两个值 → 用户只是重新粘了一遍，界面却弹「可撤销」；
 *  - 把认不出的明暗值原样留着 → 撤销写回后 `ThemeMode.valueOf` 抛异常，外观崩掉；
 *  - 把「默认色」（null）描述成 `#null` → 气泡上出现一行像是坏掉的文案；
 *  - 8 位 ARGB 被当成合法值 → 写回的值与现值永不相等，撤销点了没反应。
 */
class SettingLookTest {

    @Test
    fun `主题改动可以撤，文案说清回到哪个模式`() {
        val r = SettingUndo.plan(
            SettingId.THEME_MODE,
            SettingValue.Theme("SYSTEM"),
            SettingValue.Theme("DARK")
        ) as SettingRevert.Allow
        assertEquals("把「明暗模式」调回「跟随系统」", r.label)
        assertEquals("撤的是改动前的值", SettingValue.Theme("SYSTEM"), r.value)
    }

    @Test
    fun `主题大小写不同不算改动`() {
        assertEquals(
            SettingRevert.Unchanged,
            SettingUndo.plan(SettingId.THEME_MODE, SettingValue.Theme("dark"), SettingValue.Theme("DARK"))
        )
    }

    @Test
    fun `认不出的主题归一为跟随系统，不许当成一次真实改动`() {
        assertEquals(
            "坏值兜底后与 SYSTEM 是同一个值，不能因此给撤销按钮",
            SettingRevert.Unchanged,
            SettingUndo.plan(SettingId.THEME_MODE, SettingValue.Theme("AUTO"), SettingValue.Theme("SYSTEM"))
        )
        assertEquals("SYSTEM", SettingUndo.themeMode(null))
        assertEquals("SYSTEM", SettingUndo.themeMode("  "))
    }

    @Test
    fun `明暗模式的中文名`() {
        assertEquals("跟随系统", SettingUndo.themeName("system"))
        assertEquals("浅色", SettingUndo.themeName("LIGHT"))
        assertEquals("深色", SettingUndo.themeName("DARK"))
        assertEquals("认不出的值按跟随系统说", "跟随系统", SettingUndo.themeName("MAGIC"))
    }

    @Test
    fun `强调色可以撤，文案给出回哪个色号`() {
        val r = SettingUndo.plan(
            SettingId.ACCENT,
            SettingValue.Accent("#1a73e8"),
            SettingValue.Accent("#e8710a")
        ) as SettingRevert.Allow
        assertEquals("色号统一成大写", "把「强调色」调回 #1A73E8", r.label)
        assertEquals(SettingValue.Accent("#1a73e8"), r.value)
    }

    @Test
    fun `强调色大小写与井号不同不算改动`() {
        assertEquals(
            SettingRevert.Unchanged,
            SettingUndo.plan(SettingId.ACCENT, SettingValue.Accent("1a73e8"), SettingValue.Accent("#1A73E8"))
        )
    }

    @Test
    fun `非法色号按默认色处理，不冒出一个撤销按钮`() {
        assertEquals(
            "两个坏值都等于「没有自定义色」，不能给撤销",
            SettingRevert.Unchanged,
            SettingUndo.plan(SettingId.ACCENT, SettingValue.Accent("红色"), SettingValue.Accent(null))
        )
        assertNull("8 位 ARGB 不认：写入时已压成 6 位，认了会让撤销永远比对不上", SettingUndo.accentHex("#801A73E8"))
        assertNull(SettingUndo.accentHex("#12345"))
        assertNull(SettingUndo.accentHex(""))
    }

    @Test
    fun `调回默认色的文案不许出现 null`() {
        val r = SettingUndo.plan(
            SettingId.ACCENT,
            SettingValue.Accent(null),
            SettingValue.Accent("#1A73E8")
        ) as SettingRevert.Allow
        assertEquals("把「强调色」调回默认色", r.label)
        assertFalse("文案里不能露出 null", "null" in r.label)
    }

    @Test
    fun `动态取色是普通开关，文案说打开还是关闭`() {
        val on = SettingUndo.plan(
            SettingId.DYNAMIC_COLOR,
            SettingValue.Flag(false),
            SettingValue.Flag(true)
        ) as SettingRevert.Allow
        assertEquals("关闭「动态取色」", on.label)
    }

    @Test
    fun `外观没有宽严之分，任何方向都能撤`() {
        // 审批档位才有「撤销会放宽权限」这一说。外观若被误判成 TIER，
        // 这里会拿到 Refuse，用户会发现「换个颜色不能撤」。
        listOf(
            SettingUndo.plan(SettingId.THEME_MODE, SettingValue.Theme("DARK"), SettingValue.Theme("LIGHT")),
            SettingUndo.plan(SettingId.ACCENT, SettingValue.Accent("#FFFFFF"), SettingValue.Accent("#000000")),
            SettingUndo.plan(SettingId.DYNAMIC_COLOR, SettingValue.Flag(true), SettingValue.Flag(false))
        ).forEach { assertTrue("外观改动一律 Allow，实际 $it", it is SettingRevert.Allow) }
    }

    @Test
    fun `失败文案说得出现在是什么颜色`() {
        assertEquals("深色", SettingUndoBook().describe(SettingValue.Theme("DARK")))
        assertEquals("默认色", SettingUndoBook().describe(SettingValue.Accent(null)))
        assertEquals("#1A73E8", SettingUndoBook().describe(SettingValue.Accent("#1a73e8")))
    }

    @Test
    fun `端到端：改完主题按撤销，写回的是旧模式`() {
        val b = SettingUndoBook()
        var theme = "DARK"
        var applied: SettingValue? = null
        b.offer(
            SettingId.THEME_MODE,
            "把「明暗模式」调回「跟随系统」",
            SettingValue.Theme("SYSTEM"),
            SettingValue.Theme("DARK"),
            1_000L
        )
        val r = b.take(
            nowMs = 2_000L,
            read = { SettingValue.Theme(theme) },
            apply = { _, v ->
                applied = v
                theme = (v as SettingValue.Theme).mode
                true
            }
        )
        assertTrue("应撤销成功，实际 $r", r is SettingUndoBook.Take.Undone)
        assertEquals(SettingValue.Theme("SYSTEM"), applied)
        assertEquals("SYSTEM", theme)
    }
}
