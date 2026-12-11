package com.beichen.polaris.core.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这棵树是不是北辰自己」（总表 §7 第 4 条）。
 *
 * 两个方向都要钉：坐在对话页时必须判成自身（否则模型照着我们界面点），
 * 在别的 App 里必须放行（误判会让读屏整体不可用，用户只会觉得工具坏了）。
 */
class SelfWindowTest {

    private val own = "com.beichen.polaris"

    @Test
    fun `对话页在前台：判成自身`() {
        assertTrue(SelfWindow.isSelf("com.beichen.polaris", own))
    }

    @Test
    fun `目标应用在前台：放行`() {
        assertFalse(SelfWindow.isSelf("com.android.settings", own))
    }

    @Test
    fun `拿不到根包名：放行（不知道不当成自己）`() {
        assertFalse(SelfWindow.isSelf(null, own))
    }

    @Test
    fun `根包名是空白串：放行`() {
        assertFalse(SelfWindow.isSelf("   ", own))
    }

    @Test
    fun `自身包名未知：放行（配置缺失不误杀）`() {
        assertFalse(SelfWindow.isSelf("com.android.settings", ""))
    }

    @Test
    fun `只认完全相等：debug 后缀算不同包`() {
        assertFalse(SelfWindow.isSelf("com.beichen.polaris.debug", own))
    }

    @Test
    fun `包名大小写敏感：不算同一个`() {
        assertFalse(SelfWindow.isSelf("com.beichen.Polaris", own))
    }

    @Test
    fun `前缀相同的其他包：不算自身`() {
        assertFalse(SelfWindow.isSelf("com.beichen.polarishelper", own))
    }

    @Test
    fun `前后空白不影响判定（厂商返回带空格时）`() {
        assertTrue(SelfWindow.isSelf(" com.beichen.polaris ", own))
    }

    @Test
    fun `说明里必须讲清下一步（否则模型把空结果当成界面是空的）`() {
        val msg = SelfWindow.message()
        assertTrue("要点明是自身界面", msg.contains("北辰自己的界面"))
        assertTrue("要给出下一步", msg.contains("ui_launch"))
        assertTrue("要说明为什么没给节点", msg.contains("没有返回任何节点"))
    }

    @Test
    fun `说明里不许出现 markdown 加粗（正文会原样进模型与界面）`() {
        assertFalse(SelfWindow.message().contains("**"))
    }
}
