package com.beichen.polaris.core.effects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这个应用占着什么系统角色」（§11.21.4 ①）。
 *
 * 判据的重点不是「解析得对不对」——那是显然的；重点是**三条会安静出错的规则**：
 *
 *  - 包名前缀不能当相等（`com.foo` vs `com.foobar`）；
 *  - `null` / `No activity found` 不能被当成一个包名；
 *  - 查不到时不能给出「未发现风险」这样的假承诺。
 */
class SystemRoleTest {

    @Test
    fun `默认输入法：组件串只取包名`() {
        assertEquals("com.baidu.input", SystemRole.inputMethodOf("com.baidu.input/.ImeService"))
        assertEquals("com.baidu.input", SystemRole.inputMethodOf("com.baidu.input"))
        assertEquals("包名两侧空白要吃掉", "com.baidu.input", SystemRole.inputMethodOf("  com.baidu.input/.ImeService  "))
    }

    @Test
    fun `默认输入法：null 与空值不是包名`() {
        assertEquals("", SystemRole.inputMethodOf(""))
        assertEquals("", SystemRole.inputMethodOf("null"))
        assertEquals("", SystemRole.inputMethodOf("   "))
        assertEquals("", SystemRole.inputMethodOf("com baidu input"))
    }

    @Test
    fun `默认桌面：两行输出取组件那一行，不把 priority 行当包名`() {
        val out = "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n" +
            "com.miui.home/.launcher.Launcher"
        assertEquals("com.miui.home", SystemRole.homeOf(out))
    }

    @Test
    fun `默认桌面：没有默认桌面时不说任何包`() {
        assertEquals("", SystemRole.homeOf("No activity found"))
        assertEquals("", SystemRole.homeOf(""))
        assertEquals(
            "输出里只有一个不带斜杠的词时不认",
            "",
            SystemRole.homeOf("priority=0 specificIndex=-1 isDefault=true")
        )
    }

    @Test
    fun `默认桌面：多个 resolver 取第一个（系统实际用的那个）`() {
        val out = "com.miui.home/.launcher.Launcher\ncom.other.home/.Home"
        assertEquals("com.miui.home", SystemRole.homeOf(out))
    }

    @Test
    fun `无障碍：冒号分隔的组件列表逐个取包名`() {
        val out = "com.foo/.Svc:com.bar/.Svc2:com.foo/.Other"
        assertEquals(listOf("com.foo", "com.bar"), SystemRole.accessibilityOf(out))
    }

    @Test
    fun `无障碍：null 与空值都是没启用`() {
        assertEquals(emptyList<String>(), SystemRole.accessibilityOf("null"))
        assertEquals(emptyList<String>(), SystemRole.accessibilityOf(""))
        assertEquals("多余冒号不产生空包", emptyList<String>(), SystemRole.accessibilityOf("::"))
    }

    @Test
    fun `三种角色都能认出来`() {
        val roles = SystemRole.rolesOf(
            "com.sogou.input",
            "com.sogou.input/.Ime",
            "com.sogou.input/.Home",
            "com.sogou.input/.A11y"
        )
        assertEquals(
            setOf(SystemRole.Role.INPUT_METHOD, SystemRole.Role.HOME, SystemRole.Role.SCREEN_READER),
            roles
        )
    }

    @Test
    fun `包名必须完整相等：com foo 不能认成 com foobar 的系统角色`() {
        // 前缀匹配是最容易写、也最难在真机上发现的那种错：卸「小 A」时弹「它是你当前的桌面」，
        // 而那个桌面是「小 AB」——用户会以为应用名显示错了。
        val roles = SystemRole.rolesOf(
            "com.foo",
            "com.foobar.input/.Ime",
            "com.foobar.home/.Home",
            "com.foobar.a11y/.Svc"
        )
        assertEquals("一个都不该命中", emptySet<SystemRole.Role>(), roles)
    }

    @Test
    fun `一个都不占时返回空集合`() {
        assertEquals(
            emptySet<SystemRole.Role>(),
            SystemRole.rolesOf("com.x", "com.input/.Ime", "com.home/.Home", "com.a11y/.Svc")
        )
    }

    @Test
    fun `目标包名不合法时直接返回空：不拿脏值去比`() {
        assertEquals(emptySet<SystemRole.Role>(), SystemRole.rolesOf("", "com.a/.Ime", "", ""))
        assertEquals(emptySet<SystemRole.Role>(), SystemRole.rolesOf("com.a b", "com.a b/.Ime", "", ""))
    }

    @Test
    fun `提示文案：输入法说清下一步`() {
        val s = SystemRole.warning("com.sogou.input", setOf(SystemRole.Role.INPUT_METHOD), "搜狗输入法")
        assertTrue("要说明是默认输入法，实际：$s", "默认输入法" in s)
        assertTrue("要说明后果，实际：$s", "无法输入文字" in s)
        assertTrue("要给下一步，实际：$s", "先装好另一个输入法" in s)
        assertTrue("要带应用名，实际：$s", "「搜狗输入法」" in s)
        assertTrue("要以警示符号开头，实际：$s", s.startsWith("⚠ "))
    }

    @Test
    fun `提示文案：桌面与无障碍各有各的说法`() {
        val home = SystemRole.warning("com.miui.home", setOf(SystemRole.Role.HOME), "系统桌面")
        assertTrue(home.contains("桌面可能空白"))
        val a11y = SystemRole.warning("com.x", setOf(SystemRole.Role.SCREEN_READER), "某服务")
        assertTrue("无障碍不能说成读屏一个词就完了，实际：$a11y", "自动化与读屏" in a11y)
    }

    @Test
    fun `提示文案：多个角色用分号连起来，不换行`() {
        val s = SystemRole.warning(
            "com.x",
            setOf(SystemRole.Role.INPUT_METHOD, SystemRole.Role.HOME),
            "某应用"
        )
        assertEquals("两句话用分号连接", 1, s.count { it == '；' })
        assertFalse("不能换行——审批卡的标题行只给一行", s.contains('\n'))
    }

    @Test
    fun `提示文案：没有角色就是空串，不是「未发现风险」`() {
        assertEquals("", SystemRole.warning("com.x", emptySet(), "某应用"))
        // 这条不是措辞洁癖：「未发现风险」会让用户以为查过了，而实际可能是查询失败。
    }

    @Test
    fun `提示文案：应用名查不到时用包名`() {
        val s = SystemRole.warning("com.x.input", setOf(SystemRole.Role.INPUT_METHOD))
        assertTrue("包名要出现，否则用户对不上号，实际：$s", "com.x.input" in s)
        assertFalse("不能出现空的引号，实际：$s", "「」" in s)
    }
}
