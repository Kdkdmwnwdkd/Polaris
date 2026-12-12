package com.beichen.polaris.core.pit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 页面段（[PitPage]）的判据（§11.21.2）。
 *
 * 这一层的坏法全是「不报错、只是分错组」：
 *  - 把 `MainActivity` 当页面 → 用户以为按页面分了，其实还是 App 级（错误的分组比不分更误导）；
 *  - 把 `ConfirmDialog` 当页面 → 一个 App 的几十个弹窗各占一个坑；
 *  - 把 `FrameLayout` 当页面 → 整屏共用一个假页面段；
 *  - 认了脏值（换行 / 斜杠 / 截断的日志行）→ 键被撑坏，写进去查不出来。
 *
 * 没有一条能让编译失败或崩溃，所以只能靠这里钉住。
 */
class PitPageTest {

    @Test
    fun `真页面：取末段、去后缀、保留大小写`() {
        assertEquals("a:Pay", PitPage.of("com.tencent.mm.plugin.wallet.PayActivity"))
        assertEquals("a:ChattingUI", PitPage.of("com.tencent.mm.ui.ChattingUI"))
        // 后缀去掉是为了让简名与全名归一：`Pay` 与 `PayActivity` 是同一页。
        assertEquals(PitPage.of("com.x.Pay"), PitPage.of("com.x.PayActivity"))
        // 保留原始大小写：`Pay` 在键里一眼能认，`pay` 只能猜。
        assertTrue("不能悄悄小写", PitPage.of("com.x.PayActivity") == "a:Pay")
    }

    @Test
    fun `空与脏值一律当没有`() {
        assertEquals("", PitPage.of(null))
        assertEquals("", PitPage.of(""))
        assertEquals("", PitPage.of("   "))
        assertEquals("换行注入", "", PitPage.of("com.x" + Char(10) + "ui_tap#确认"))
        assertEquals("斜杠", "", PitPage.of("com/x/PayActivity"))
        assertEquals("空白", "", PitPage.of("com.x. PayActivity"))
        assertEquals("超长", "", PitPage.of("com.x." + "A".repeat(PitPage.MAX_PAGE * 6)))
        assertEquals("单个字母太短", "", PitPage.of("com.x.A"))
    }

    @Test
    fun `主容器不当页面：MainActivity 退回 App 级`() {
        // 它们不区分页面，却会造出用户看不懂的假分组（「TBMain」页）。
        assertEquals("", PitPage.of("com.taobao.tao.TBMainActivity"))
        assertEquals("", PitPage.of("MainActivity"))
        assertEquals("", PitPage.of("com.x.BaseActivity"))
        assertEquals("", PitPage.of("com.x.ui.LauncherActivity"))
        assertEquals("", PitPage.of("com.x.HomeActivity"))
    }

    @Test
    fun `对话框整类不当页面`() {
        // `ConfirmDialog` 去后缀会剩下 `Confirm`，看起来像页面名，其实是弹窗类名。
        assertEquals("", PitPage.of("com.x.ui.ConfirmDialog"))
        assertEquals("", PitPage.of("com.x.ui.PayDialogFragment"))
        assertEquals("", PitPage.of("android.app.Dialog"))
    }

    @Test
    fun `容器与控件不当页面`() {
        assertEquals("", PitPage.of("android.widget.FrameLayout"))
        assertEquals("", PitPage.of("android.widget.LinearLayout"))
        assertEquals("", PitPage.of("androidx.recyclerview.widget.RecyclerView"))
        // 白名单而不是「view 结尾」：`Review` 是真实页面名，不能被误杀。
        assertEquals("a:Review", PitPage.of("com.x.ReviewActivity"))
    }

    @Test
    fun `内部类只看外层`() {
        // 内部类名往往是实现细节（`$1` / `$ComposeView`），换实现就变。
        assertEquals("a:ChattingUI", PitPage.of("com.x.ui.ChattingUI\$1"))
        assertEquals("a:ChattingUI", PitPage.of("com.x.ui.ChattingUI\$ComposeView"))
    }

    @Test
    fun `裸类名可用：部分 ROM 的窗口事件只给简名`() {
        assertEquals("a:ChattingUI", PitPage.of("ChattingUI"))
        // 裸的通用名同样要拒。
        assertEquals("", PitPage.of("MainActivity"))
        assertEquals("", PitPage.of("View"))
    }

    @Test
    fun `长度上限：截断而不是整段塞进键`() {
        val long = "com.x." + "VeryLongPageName".repeat(4) + "Activity"
        val page = PitPage.of(long)
        assertTrue("必须有页面段", page.isNotEmpty())
        assertEquals(PitPage.PREFIX.length + PitPage.MAX_PAGE, page.length)
    }

    @Test
    fun `isPage 只认带前缀的非空段`() {
        assertTrue(PitPage.isPage("a:Pay"))
        assertFalse("包名不是页面段", PitPage.isPage("com.tencent.mm"))
        assertFalse("空页面段不算", PitPage.isPage("a:"))
        assertFalse("锚点不是页面段", PitPage.isPage("ui_tap#确认"))
    }
}
