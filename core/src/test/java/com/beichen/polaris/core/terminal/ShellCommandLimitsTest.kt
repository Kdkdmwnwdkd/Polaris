package com.beichen.polaris.core.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * shell_run 命令字节上限（总表 §11.17.7 第 4 条）。
 *
 * 钉三件事：按 UTF-8 字节算而不是字符数、边界恰好在 2048、超了拒绝且明说数字。
 */
class ShellCommandLimitsTest {

    private fun ascii(n: Int) = "a".repeat(n)

    @Test
    fun `2048 字节恰好通过 2049 字节拒绝`() {
        assertTrue(ShellCommandLimits.check(ascii(2048)).ok)
        val over = ShellCommandLimits.check(ascii(2049))
        assertFalse(over.ok)
        assertEquals(2049, over.bytes)
        assertEquals(1, over.excess)
    }

    @Test
    fun `中文按 UTF-8 字节算不是按字符数`() {
        // 一个汉字 3 字节：682 字 = 2046 字节通过；683 字 = 2049 字节拒绝。
        val ok = ShellCommandLimits.check("测".repeat(682))
        assertTrue(ok.ok)
        assertEquals(2046, ok.bytes)

        val over = ShellCommandLimits.check("测".repeat(683))
        assertFalse(over.ok)
        assertEquals(2049, over.bytes)
        assertEquals(1, over.excess)
        // 字符数只有 683，若按 length 算会被放过——这条就是钉那个错。
        assertEquals(683, "测".repeat(683).length)
    }

    @Test
    fun `四字节字符与混排也按字节算`() {
        val emoji = "😀" // UTF-8 4 字节，UTF-16 length 2
        assertEquals(2, emoji.length)
        val ok = ShellCommandLimits.check(ascii(2044) + emoji)
        assertTrue(ok.ok)
        assertEquals(2048, ok.bytes)

        val over = ShellCommandLimits.check(ascii(2045) + emoji)
        assertFalse(over.ok)
        assertEquals(2049, over.bytes)
    }

    @Test
    fun `空串在上限内且 fits 与 check 同口径`() {
        assertTrue(ShellCommandLimits.check("").ok)
        assertEquals(0, ShellCommandLimits.check("").bytes)
        assertTrue(ShellCommandLimits.fits(""))
        assertTrue(ShellCommandLimits.fits(ascii(2048)))
        assertFalse(ShellCommandLimits.fits(ascii(2049)))
    }

    @Test
    fun `拒绝文案说清字节数上限超出量并明说不截断`() {
        val msg = ShellCommandLimits.failureMessage(ShellCommandLimits.check(ascii(2058)))
        assertTrue(msg, msg.contains("2058 字节"))
        assertTrue(msg, msg.contains("2048 字节"))
        assertTrue(msg, msg.contains("超出 10 字节"))
        assertTrue(msg, msg.contains("不会截断"))
    }

    @Test
    fun `拒绝提示指向 write_file 与拆命令，并要求不要原样重试`() {
        val hint = ShellCommandLimits.FAILURE_HINT
        assertTrue(hint, hint.contains("write_file"))
        assertTrue(hint, hint.contains("拆成多条"))
        assertTrue(hint, hint.contains("不要原样重试"))
    }
}
