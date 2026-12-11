package com.beichen.polaris.automation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 输入法浮窗不得被记成「前台应用」。
 *
 * 输入法会发与普通应用一样的窗口事件。不过滤时，审批日志里「在微信转账页点的」
 * 会写成「前台=搜狗输入法」——有值却错，排查的人会以为用户点的时候已经切走了。
 * 这比原来的 `前台=?` 更糟：未知至少诚实地表示未知。
 */
class DeviceContextStoreImeTest {

    @Test
    fun `输入法包名被识别`() {
        assertTrue(DeviceContextStore.isImeWindow("com.sohu.inputmethod.sogou", null))
        assertTrue(DeviceContextStore.isImeWindow("com.google.android.inputmethod.latin", null))
    }

    @Test
    fun `输入法类名被识别`() {
        // 百度输入法的包名不带 inputmethod，只能靠类名拦
        assertTrue(DeviceContextStore.isImeWindow("com.baidu.input", "com.baidu.input.ImeService"))
        assertTrue(DeviceContextStore.isImeWindow("com.example.any", "android.inputmethodservice.SoftInputWindow"))
    }

    @Test
    fun `普通应用不会被误杀`() {
        assertFalse(DeviceContextStore.isImeWindow("com.tencent.mm", "com.tencent.mm.ui.LauncherUI"))
        assertFalse(DeviceContextStore.isImeWindow("com.eg.android.AlipayGphone", null))
    }
}
