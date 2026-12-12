package com.beichen.polaris.automation

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 窗口事件 → 页面类名（§11.21.2）。
 *
 * 两条规则各防一种「键在两级之间来回跳」——那种坏法会让坑永远攒不到 3 次，
 * 而且不报错、不崩溃，只是预警永远不响：
 *
 *  - 换 App 不清旧页面 → 拼出一个用户没去过的位置键（`淘宝/a:Pay/ui_tap#确认`）；
 *  - 同 App 内事件没带类名就清 → 键盘一弹，同一页的下一半记录掉回 App 级。
 */
class DeviceContextPickClassTest {

    @Test
    fun `换了 App：旧页面必须作废`() {
        assertEquals(
            "新事件带类名就用新的",
            "com.taobao.tao.TBMainActivity",
            DeviceContextStore.pickClass("com.tencent.mm", "com.taobao.taobao", "com.tencent.mm.ui.LauncherUI", "com.taobao.tao.TBMainActivity")
        )
        assertEquals(
            "新事件没带类名就留空，不能把微信的页面名挂到淘宝上",
            "",
            DeviceContextStore.pickClass("com.tencent.mm", "com.taobao.taobao", "com.tencent.mm.ui.LauncherUI", null)
        )
    }

    @Test
    fun `同一个 App：事件没带类名时保留旧页面`() {
        // 键盘弹出、Toast、系统对话框都会发 TYPE_WINDOWS_CHANGED 且 className 为空。
        assertEquals(
            "页面没变，不能清",
            "com.tencent.mm.ui.LauncherUI",
            DeviceContextStore.pickClass("com.tencent.mm", "com.tencent.mm", "com.tencent.mm.ui.LauncherUI", "")
        )
        assertEquals(
            "空白也算没带",
            "com.tencent.mm.ui.LauncherUI",
            DeviceContextStore.pickClass("com.tencent.mm", "com.tencent.mm", "com.tencent.mm.ui.LauncherUI", "   ")
        )
    }

    @Test
    fun `同一个 App：事件带了类名就换成新的`() {
        assertEquals(
            "真的换页了",
            "com.tencent.mm.plugin.wallet.PayActivity",
            DeviceContextStore.pickClass("com.tencent.mm", "com.tencent.mm", "com.tencent.mm.ui.LauncherUI", "com.tencent.mm.plugin.wallet.PayActivity")
        )
    }

    @Test
    fun `首尾空白被去掉，避免拼出一个带空格的键`() {
        assertEquals(
            "com.x.Pay",
            DeviceContextStore.pickClass("com.x", "com.x", "", "  com.x.Pay  ")
        )
        assertEquals(
            "包名两侧有空白也算同一个 App",
            "com.x.Pay",
            DeviceContextStore.pickClass(" com.x ", "com.x", "", "com.x.Pay")
        )
    }
}
