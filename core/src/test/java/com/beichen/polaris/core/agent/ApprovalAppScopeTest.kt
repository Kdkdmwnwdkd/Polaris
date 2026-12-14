package com.beichen.polaris.core.agent

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「本次会话不再询问界面点击与输入」必须**绑在当前 App 上**。
 *
 * 修前授权键只有组名 `ui_action`：用户在某购物 App 里勾过一次「不再询问」，
 * 切到银行/支付 App 后同一组仍然免问——用户同意的是「这个应用里的这类操作」，
 * 不是「以后所有应用的点击都不问」。DSH-Go 的「本轮允许」粒度是「同一 App × 同类动作」。
 *
 * 这里只测纯函数；接线（ChatViewModel 真的传入当前前台包名）由 R08 harness 的源码断言钉。
 */
class ApprovalAppScopeTest {

    private val empty = JsonObject(emptyMap())

    private fun tap() = ApprovalScope.of("ui_tap", empty)

    @Test
    fun `界面点击按当前应用绑定键`() {
        val g = ApprovalScope.scopeToApp(tap(), "com.tencent.mm", "微信")
        assertEquals("ui_action@com.tencent.mm", g.key)
        assertTrue("绑定后仍可被「本次会话不再询问」记住", g.memorizable)
        assertTrue("文案要说清是哪个应用：${g.label}", g.label.startsWith("「微信」里的"))
        assertEquals("本次会话不再询问「微信」里的界面点击与输入", g.memoLabel)
    }

    @Test
    fun `同一个应用里再次点击命中会话白名单`() {
        val g = ApprovalScope.scopeToApp(tap(), "com.tencent.mm", "微信")
        assertTrue(ApprovalScope.allows(g, setOf(g.key)))
    }

    @Test
    fun `换一个应用不命中`() {
        val wechat = ApprovalScope.scopeToApp(tap(), "com.tencent.mm", "微信")
        val taobao = ApprovalScope.scopeToApp(tap(), "com.taobao.taobao", "淘宝")
        assertFalse(
            "在微信点过允许，不该让淘宝也免问",
            ApprovalScope.allows(taobao, setOf(wechat.key))
        )
        assertFalse(
            "反过来同样不成立",
            ApprovalScope.allows(wechat, setOf(taobao.key))
        )
    }

    @Test
    fun `读屏与截图也按应用分开`() {
        val readA = ApprovalScope.scopeToApp(ApprovalScope.of("ui_tree", empty), "com.a.app", "A")
        val readB = ApprovalScope.scopeToApp(ApprovalScope.of("ui_tree", empty), "com.b.app", "B")
        assertEquals("ui_read@com.a.app", readA.key)
        assertFalse(ApprovalScope.allows(readB, setOf(readA.key)))

        val shotA = ApprovalScope.scopeToApp(ApprovalScope.of("ui_screenshot", empty), "com.a.app", "A")
        val shotB = ApprovalScope.scopeToApp(ApprovalScope.of("ui_screenshot", empty), "com.b.app", "B")
        assertEquals("ui_screenshot@com.a.app", shotA.key)
        assertFalse(ApprovalScope.allows(shotB, setOf(shotA.key)))
    }

    @Test
    fun `没有包名时退回旧键`() {
        val g = ApprovalScope.scopeToApp(tap(), "", "微信")
        assertEquals(ApprovalGrouping.GROUP_UI_ACTION, g.key)
        assertEquals(ApprovalGrouping.GROUP_UI_ACTION, ApprovalScope.scopeToApp(tap(), "   ", "").key)
    }

    @Test
    fun `脏包名不绑定`() {
        val dirty = listOf(
            "com.tencent.mm/a:Pay",
            "微信 钱包",
            "android",
            "a." + "b".repeat(200),
            "com.tencent.mm extra",
        )
        dirty.forEach { pkg ->
            assertEquals(
                "脏包名不该进白名单键：$pkg",
                ApprovalGrouping.GROUP_UI_ACTION,
                ApprovalScope.scopeToApp(tap(), pkg, "微信").key
            )
        }
    }

    @Test
    fun `包名首尾空白归一`() {
        assertEquals(
            "ui_action@com.tencent.mm",
            ApprovalScope.scopeToApp(tap(), "  com.tencent.mm  ", "微信").key
        )
    }

    @Test
    fun `应用名缺省时用包名`() {
        val g = ApprovalScope.scopeToApp(tap(), "com.tencent.mm", "")
        assertTrue("没有应用名时至少把包名写进文案：${g.label}", g.label.startsWith("「com.tencent.mm」里的"))
    }

    @Test
    fun `非界面组不受应用影响`() {
        val shell = ApprovalScope.of("shell_run", empty)
        val scoped = ApprovalScope.scopeToApp(shell, "com.tencent.mm", "微信")
        assertEquals("shell 的范围是命令不是应用", shell.key, scoped.key)
        assertEquals(shell.label, scoped.label)

        val write = ApprovalScope.of("write_file", empty)
        assertEquals(write.key, ApprovalScope.scopeToApp(write, "com.tencent.mm", "微信").key)
    }

    @Test
    fun `不可记忆档原样返回`() {
        val unmem = ApprovalGrant(
            key = ApprovalGrouping.GROUP_UI_ACTION,
            label = "界面点击与输入",
            memorizable = false
        )
        val out = ApprovalScope.scopeToApp(unmem, "com.tencent.mm", "微信")
        assertEquals("不可记忆档不该被改键", unmem.key, out.key)
        assertEquals("不可记忆档不该被改文案", unmem.label, out.label)
        assertFalse(out.memorizable)
    }

    @Test
    fun `高危界面档不会因绑定变成可记忆`() {
        val danger = ApprovalScope.of("ui_tap", empty, dangerousUi = true)
        assertFalse(danger.memorizable)
        val out = ApprovalScope.scopeToApp(danger, "com.tencent.mm", "微信")
        assertEquals(ApprovalGrouping.GROUP_UI_DESTRUCTIVE, out.key)
        assertFalse(out.memorizable)
    }

    @Test
    fun `已绑定的键不会二次拼接`() {
        val once = ApprovalScope.scopeToApp(tap(), "com.tencent.mm", "微信")
        val twice = ApprovalScope.scopeToApp(once, "com.other.app", "另一个")
        assertEquals(once.key, twice.key)
    }
}
