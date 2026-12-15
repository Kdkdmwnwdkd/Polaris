package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.7 尚未做项：`shell_run` 的写目标识别。
 *
 * 停止之后要说清「哪里能直接接手」——而 `shell_run` 在注册表里恒为写，
 * 不分命令内容就会把 `ls` 说成「没有回头路」、把 `ls` 的报错说成「可能停在半截」，
 * 也会把 `echo x > a.txt` 的落点藏在一句笼统的「另有 1 步」里。
 *
 * 三条口径：
 *  1. 只读判定与审批层同一把尺子（不弹窗 = 没改东西），不自造第二套规则；
 *  2. 只点名 `>` / `>>` 重定向且解析得了的目标；引号里的 `>`、`2>&1`、`$OUT` 都不算；
 *  3. 解析不了就退回笼统说法——点名一个没碰过的文件比不点名更坏。
 */
class ShellWriteTargetTest {

    // —— 只读判定 ——

    @Test
    fun `常规只读命令认作只读`() {
        assertTrue(ShellCommandRules.isReadOnlyCommand("ls -la"))
        assertTrue(ShellCommandRules.isReadOnlyCommand("cat notes.txt"))
        assertTrue(ShellCommandRules.isReadOnlyCommand("cat a.txt | grep todo"))
        assertTrue(ShellCommandRules.isReadOnlyCommand("find . -name '*.kt'"))
    }

    @Test
    fun `带重定向或命令替换不算只读`() {
        assertFalse(ShellCommandRules.isReadOnlyCommand("echo hi > a.txt"))
        assertFalse(ShellCommandRules.isReadOnlyCommand("echo hi >> a.txt"))
        assertFalse(ShellCommandRules.isReadOnlyCommand("echo \$(rm x)"))
        assertFalse(ShellCommandRules.isReadOnlyCommand("find . -delete"))
        assertFalse(ShellCommandRules.isReadOnlyCommand("ls &"))
    }

    @Test
    fun `空命令与要审批的日常命令按写算`() {
        assertFalse(ShellCommandRules.isReadOnlyCommand(""))
        assertFalse(ShellCommandRules.isReadOnlyCommand("   "))
        // 审批层会问的命令，停止摘要也不许说成只读——宁可多提示一次核对。
        assertFalse(ShellCommandRules.isReadOnlyCommand("git status"))
        assertFalse(ShellCommandRules.isReadOnlyCommand("rm a.txt"))
    }

    // —— 写目标解析 ——

    @Test
    fun `单个与追加重定向`() {
        assertEquals(listOf("notes/a.txt"), ShellCommandRules.writeTargets("echo hi > notes/a.txt"))
        assertEquals(listOf("notes/a.txt"), ShellCommandRules.writeTargets("echo hi >> notes/a.txt"))
        assertEquals(listOf("a.txt"), ShellCommandRules.writeTargets("printf x>a.txt"))
    }

    @Test
    fun `多个重定向与带引号路径`() {
        assertEquals(
            listOf("out.txt", "err.log"),
            ShellCommandRules.writeTargets("run > out.txt 2> err.log"),
        )
        assertEquals(
            listOf("my notes.txt"),
            ShellCommandRules.writeTargets("echo hi > \"my notes.txt\""),
        )
        assertEquals(listOf("out.txt"), ShellCommandRules.writeTargets("run 1>out.txt"))
        assertEquals(listOf("all.log"), ShellCommandRules.writeTargets("run &>all.log"))
        assertEquals(listOf("a.txt"), ShellCommandRules.writeTargets("run >| a.txt"))
    }

    @Test
    fun `输入重定向不是写目标`() {
        assertEquals(listOf("out.txt"), ShellCommandRules.writeTargets("cat < in.txt > out.txt"))
    }

    @Test
    fun `引号与转义里的尖括号不是重定向`() {
        assertTrue(ShellCommandRules.writeTargets("echo \"a > b\"").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("echo 'a > b'").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("echo a\\>b").isEmpty())
    }

    @Test
    fun `文件描述符复制不算写文件`() {
        assertTrue(ShellCommandRules.writeTargets("run 2>&1").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("run >&2").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("run 2>&1 > out.txt").containsExactly("out.txt"))
        assertTrue(ShellCommandRules.writeTargets("run >&-").isEmpty())
    }

    @Test
    fun `展开不了的目标不点名`() {
        assertTrue(ShellCommandRules.writeTargets("echo hi > \$OUT").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("echo hi > *.log").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("echo hi > ~/a.txt").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("echo hi > \$(pwd)/a.txt").isEmpty())
    }

    @Test
    fun `重复目标去重保序`() {
        assertEquals(
            listOf("a.txt", "b.txt"),
            ShellCommandRules.writeTargets("run > a.txt > b.txt >> a.txt"),
        )
        assertTrue(ShellCommandRules.writeTargets("ls -la").isEmpty())
        assertTrue(ShellCommandRules.writeTargets("").isEmpty())
    }

    // —— 接进 SafePoint ——

    private fun shell(command: String, ok: Boolean = true) =
        SafePoint.Act("shell_run", readOnly = false, ok = ok, command = command)

    @Test
    fun `只读 shell 成功与报错都不出声`() {
        assertEquals(SafePoint.Kind.READ, SafePoint.kindOf("shell_run", readOnly = false, command = "ls -la"))
        assertNull(SafePoint.line(listOf(shell("ls -la"))))
        // 只读命令报错不会留下半截文件，不能报「建议先确认」。
        assertNull(SafePoint.line(listOf(shell("ls /nope", ok = false))))
    }

    @Test
    fun `拿不到定义时即便命令看着只读也按写算`() {
        assertEquals(SafePoint.Kind.OTHER, SafePoint.kindOf("shell_run", readOnly = null, command = "ls -la"))
    }

    @Test
    fun `带重定向的 shell 成功说出写到哪个文件`() {
        val line = SafePoint.line(listOf(shell("echo hi > notes/a.txt")))!!
        assertTrue(line, line.contains("停得干净"))
        assertTrue(line, line.contains("notes/a.txt"))
        assertTrue(line, line.contains("没有备份"))
        assertFalse(line, line.contains("自动备份"))
    }

    @Test
    fun `带重定向的 shell 报错点名哪个文件可能半截`() {
        val line = SafePoint.line(listOf(shell("echo hi > notes/a.txt", ok = false)))!!
        assertTrue(line, line.contains("停在半截"))
        assertTrue(line, line.contains("notes/a.txt"))
        assertTrue(line, line.contains("shell_run"))
    }

    @Test
    fun `认不出写目标的 shell 退回笼统说法`() {
        val ok = SafePoint.line(listOf(shell("rm a.txt")))!!
        assertTrue(ok, ok.contains("没有回头路"))
        assertFalse(ok, ok.contains("写到了"))
        val bad = SafePoint.line(listOf(shell("rm a.txt", ok = false)))!!
        assertTrue(bad, bad.contains("报错可能留下半截"))
    }

    private fun <T> List<T>.containsExactly(vararg expected: T) = this == expected.toList()
}
