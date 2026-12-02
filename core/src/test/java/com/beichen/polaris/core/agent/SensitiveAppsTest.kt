package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App 级隐身的名单判定。
 *
 * 这条规则的效果是「在银行 App 里读屏会被拒」，所以两个方向都要钉：
 *  - 该拦的必须拦住（漏一个就是账单进了云端）；
 *  - 不该拦的不能拦（误杀会让「读一下微信消息」也做不了，用户会去关功能）。
 */
class SensitiveAppsTest {

    @Test
    fun `银行包名被拦`() {
        assertTrue(SensitiveApps.isSensitive("com.icbc"))
        assertTrue(SensitiveApps.isSensitive("com.chinamworld.main"))
        assertTrue(SensitiveApps.isSensitive("com.bankcomm.Bankcomm"))
        assertTrue(SensitiveApps.isSensitive("com.cmbchina.ccd.pluto.cmbActivity"))
    }

    @Test
    fun `支付与钱包被拦`() {
        assertTrue(SensitiveApps.isSensitive("com.eg.android.AlipayGphone"))
        assertTrue(SensitiveApps.isSensitive("com.unionpay"))
        assertTrue(SensitiveApps.isSensitive("com.miui.wallet"))
    }

    @Test
    fun `密码管理器被拦`() {
        assertTrue(SensitiveApps.isSensitive("com.x8bit.bitwarden"))
        assertTrue(SensitiveApps.isSensitive("com.onepassword.android"))
    }

    @Test
    fun `日常应用不被误杀`() {
        assertFalse(SensitiveApps.isSensitive("com.tencent.mm"))
        assertFalse(SensitiveApps.isSensitive("com.tencent.tmgp.sgame"))
        assertFalse(SensitiveApps.isSensitive("org.telegram.messenger"))
        assertFalse(SensitiveApps.isSensitive("com.android.settings"))
    }

    @Test
    fun `判据看的是段不是整串`() {
        // 整串包含 "bank" 但不是银行：段是 bankruptcy，不该命中
        assertFalse(SensitiveApps.isSensitive("com.example.bankruptcy"))
        // 段以 bank 开头：命中
        assertEquals("bank", SensitiveApps.matchedRule("com.bankofbeijing.mobilebank"))
    }

    @Test
    fun `包名为空时不拦`() {
        assertFalse(SensitiveApps.isSensitive(""))
        assertFalse(SensitiveApps.isSensitive("   "))
        assertNull(SensitiveApps.matchedRule(""))
    }

    @Test
    fun `大小写不影响判定`() {
        assertTrue(SensitiveApps.isSensitive("COM.ICBC.Mobile"))
    }
}
