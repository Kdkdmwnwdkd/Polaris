package com.beichen.polaris.automation

import com.beichen.polaris.automation.UiScreenText.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 审批日志里的「前台」那一格：包名从哪来、怎么显示。
 *
 * 这条链的原状是真机上只写 `前台=?`：MEIZU 20 的无障碍树常年为空，
 * `rootInActiveWindow` 是 null，而当时唯一的包名来源就是它。于是「这一步
 * 是不是在银行 App 里点的」永远查不到，App 级隐身也无从谈起。
 *
 * 这里钉两件事：
 *  - 取包名的优先级（树根 > 窗口事件记录），两边都空才写 `?`；
 *  - 显示格式（应用名(包名)），因为日志是给用户看的第一手证据。
 */
class UiScreenTextPkgTest {

    @Test
    fun `树根有包名时优先用它`() {
        assertEquals(
            "com.tencent.mm",
            UiScreenText.pickPkg("com.tencent.mm", "com.android.launcher")
        )
    }

    @Test
    fun `树根为空时回落到窗口事件记录`() {
        assertEquals(
            "com.tencent.mm",
            UiScreenText.pickPkg(null, "com.tencent.mm")
        )
        assertEquals(
            "com.tencent.mm",
            UiScreenText.pickPkg("   ", "com.tencent.mm")
        )
    }

    @Test
    fun `两边都没有时不编造包名`() {
        assertEquals("", UiScreenText.pickPkg(null, null))
        assertEquals("", UiScreenText.pickPkg("", ""))
    }

    @Test
    fun `日志里同时给应用名与包名`() {
        val snap = Snapshot("转账", "com.tencent.mm", fromCache = true, ageMs = 1200L, pkgLabel = "微信")
        assertEquals("微信(com.tencent.mm)", snap.describeForeground())
    }

    @Test
    fun `查不到应用名时只写包名`() {
        val snap = Snapshot("转账", "com.example.bank", fromCache = false, ageMs = 0L)
        assertEquals("com.example.bank", snap.describeForeground())
    }

    @Test
    fun `完全没有包名时写问号而不是空`() {
        val snap = Snapshot("", "", fromCache = false, ageMs = 0L)
        assertEquals("?", snap.describeForeground())
    }
}
