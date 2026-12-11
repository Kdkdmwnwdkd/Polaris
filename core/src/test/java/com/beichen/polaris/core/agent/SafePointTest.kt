package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 停止之后的「能不能直接接手」（总表 §11.21.7 后半）。
 *
 * 判据钉的不是措辞好不好，而是四类会直接让用户判断错的分法：
 *  1. 只读的 `ui_*` 不许被当成「撤不回来的碰屏」——那样用户会白紧张；
 *  2. 文件写失败不许说「半截」——原子写失败意味着文件没被碰过；
 *  3. 被中断的写不许在这里再说一遍——停止摘要已经说过「不确定」；
 *  4. `shell_run` 报错必须算「半截」——它的 `>` 可能已经写了前半段，而且没有备份可退。
 */
class SafePointTest {

    private fun write(path: String = "a.txt", ok: Boolean = true, halted: Boolean = false) =
        SafePoint.Act("write_file", readOnly = false, ok = ok, halted = halted, target = path)

    private fun tap(ok: Boolean = true, halted: Boolean = false) =
        SafePoint.Act("ui_tap", readOnly = false, ok = ok, halted = halted)

    private fun shell(ok: Boolean = true, halted: Boolean = false) =
        SafePoint.Act("shell_run", readOnly = false, ok = ok, halted = halted)

    // —— 什么都不该说 ——

    @Test
    fun `一步没跑什么都不说`() {
        assertNull(SafePoint.line(emptyList()))
    }

    @Test
    fun `只读不动什么都不说`() {
        val acts = listOf(
            SafePoint.Act("ui_tree", readOnly = true, ok = true),
            SafePoint.Act("read_file", readOnly = true, ok = true),
        )
        assertNull(SafePoint.line(acts))
    }

    /**
     * 判定顺序的守门用例：`ui_tree` 既以 `ui_` 开头、又是只读。
     * 先把前缀判掉，「撤不回来」就会挂到一个只读工具上——用户按这句话去找备份，
     * 什么也找不到，从此这句提示就废了。
     */
    @Test
    fun `只读的 ui 工具不算碰屏`() {
        assertEquals(SafePoint.Kind.READ, SafePoint.kindOf("ui_tree", readOnly = true))
        assertEquals(SafePoint.Kind.READ, SafePoint.kindOf("ui_screenshot", readOnly = true))
        // 拿不到定义时按写算（与 StopSummary 同向）：在「可能危险」和「可能白紧张」之间选前者。
        assertEquals(SafePoint.Kind.SCREEN, SafePoint.kindOf("ui_tree", readOnly = null))
    }

    // —— 文件写 ——

    @Test
    fun `写完的文件能退`() {
        val line = SafePoint.line(listOf(write("notes/a.txt")))!!
        assertTrue(line, line.contains("停得干净"))
        assertTrue(line, line.contains("notes/a.txt"))
        assertTrue(line, line.contains("编辑器 → 自动备份"))
    }

    @Test
    fun `多个文件去重并列出来`() {
        val line = SafePoint.line(listOf(write("a.txt"), write("b.txt"), write("a.txt")))!!
        assertEquals(1, Regex("a\\.txt").findAll(line).count())
        assertTrue(line, line.contains("b.txt"))
    }

    @Test
    fun `路径太长只留末两段`() {
        val deep = "projects/2026/very/deep/folder/notes.txt"
        val line = SafePoint.line(listOf(write(deep)))!!
        assertTrue(line, line.contains("…/folder/notes.txt"))
        assertFalse(line, line.contains("projects/2026"))
    }

    /** 原子写失败 = 目标文件没被碰过。说「半截」会让用户去核对一个没发生的问题。 */
    @Test
    fun `文件写失败不算半截`() {
        val v = SafePoint.judge(listOf(write(ok = false)))
        assertTrue(v.half.isEmpty())
        assertTrue(v.retreat.isEmpty())
        assertTrue(v.empty)
    }

    /** 被中断的文件写：停止摘要已经说了「不确定」，这里再加一句就是同一件事说两遍。 */
    @Test
    fun `被中断的文件写不重复报`() {
        assertNull(SafePoint.line(listOf(write(halted = true))))
    }

    /** 工具名是 `write_file` 时，即便 readOnly 传了 false 也按文件写算（两个条件不冲突）。 */
    @Test
    fun `文件写按工具名归类`() {
        assertEquals(SafePoint.Kind.FILE, SafePoint.kindOf("edit_file", readOnly = false))
        assertEquals(SafePoint.Kind.FILE, SafePoint.kindOf("write_file", readOnly = null))
    }

    // —— 碰屏 ——

    @Test
    fun `点完的碰屏干净但撤不回来`() {
        val line = SafePoint.line(listOf(tap(), tap()))!!
        assertTrue(line, line.contains("停得干净"))
        assertTrue(line, line.contains("2 步撤不回来"))
        // 干净的碰屏不产生「半截」——点了就是点了，页面状态是完整的。
        assertFalse(line, line.contains("半截"))
    }

    @Test
    fun `碰屏被中断不在这里重复报`() {
        assertNull(SafePoint.line(listOf(tap(halted = true))))
    }

    // —— 其他写 ——

    /** 命令跑完了，状态完整，但没有备份可退。并进「干净」而不提，用户会去编辑器找备份。 */
    @Test
    fun `shell 成功算没有回头路`() {
        val line = SafePoint.line(listOf(shell()))!!
        assertTrue(line, line.contains("没有回头路"))
        assertTrue(line, line.contains("1 步"))
        assertFalse(line, line.contains("自动备份"))
    }

    /** `shell_run > file` 报错时，文件可能是半截的——而它没有备份可退。这条必须单独说。 */
    @Test
    fun `shell 报错算停在半截`() {
        val line = SafePoint.line(listOf(shell(ok = false)))!!
        assertTrue(line, line.contains("停在半截"))
        assertTrue(line, line.contains("shell_run"))
        assertTrue(line, line.contains("建议先确认"))
    }

    @Test
    fun `shell 被中断不在这里重复报`() {
        assertNull(SafePoint.line(listOf(shell(halted = true))))
    }

    @Test
    fun `拿不到定义按其他写处理`() {
        val act = SafePoint.Act("mcp__x__do", readOnly = null, ok = true)
        val line = SafePoint.line(listOf(act))!!
        assertTrue(line, line.contains("没有回头路"))
    }

    // —— 混合 ——

    @Test
    fun `文件与碰屏分两句说清`() {
        val line = SafePoint.line(listOf(write("a.txt"), tap()))!!
        assertTrue(line, line.contains("a.txt"))
        assertTrue(line, line.contains("1 步撤不回来"))
        assertTrue(line, line.contains("；"))
    }

    /** 一处半截不许把「别的文件已经写完整、还能退」一起吞掉。 */
    @Test
    fun `半截时仍报可退的文件`() {
        val line = SafePoint.line(listOf(write("a.txt"), shell(ok = false)))!!
        assertTrue(line, line.contains("停在半截"))
        assertTrue(line, line.contains("a.txt"))
        assertTrue(line, line.contains("编辑器 → 自动备份"))
    }
}
