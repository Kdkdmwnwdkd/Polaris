package com.beichen.polaris.core.effects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.4 未做项 ③：命令的「读哪儿」与「丢什么」合成一次查询（[CommandReview]）。
 *
 * 守的坏法全是「不报错、用户只看到一半」：
 *  - 读相册而弹窗的命令，卡片不解释为什么问；
 *  - 混合命令（读相册 + 删目录）只说删目录，用户以为批准的是删除；
 *  - 普通写命令的文案被顺手改掉（已有卡片与日志断言全部漂移）；
 *  - `echo hi > /sdcard/a` 把写目标当成读路径，说成「会读取 /sdcard」。
 */
class CommandReviewTest {

    @Test
    fun `只读命令读相册：没有后果但要说读哪儿，也要弹窗`() {
        val r = CommandReview.of("cat /sdcard/DCIM/a.jpg")
        assertTrue("只读敏感目录也要问", r.needsDialog)
        assertEquals("读的是相册目录", "/sdcard/DCIM", r.readRoot)
        assertTrue("只读命令没有后果", r.effects.isEmpty())
        val note = CommandReview.note(r)!!
        assertTrue("要说读哪个目录：$note", note.contains("/sdcard/DCIM"))
        assertTrue("要解释为什么问（不在工作区）：$note", note.contains("不在应用的工作区里"))
        assertFalse("只读别写成会改东西：$note", note.contains("执行后会"))
    }

    @Test
    fun `混合命令：后果在前，读边界在后，两句都要有`() {
        val r = CommandReview.of("cat /sdcard/DCIM/a.jpg && rm -rf /sdcard/DCIM")
        assertEquals("/sdcard/DCIM", r.readRoot)
        assertTrue("后果要命中", r.effects.isNotEmpty())
        val note = CommandReview.note(r)!!
        val effectAt = note.indexOf("执行后会：")
        val readAt = note.indexOf("会读取 /sdcard/DCIM")
        assertTrue("后果句要在：$note", effectAt >= 0)
        assertTrue("读边界句要在：$note", readAt >= 0)
        assertTrue("后果排在读边界前面：$note", effectAt < readAt)
        assertTrue("删目录要说清不可恢复：$note", note.contains("删掉的整棵目录不可恢复"))
    }

    @Test
    fun `普通写命令不加工文案，与后果表逐字相同`() {
        val r = CommandReview.of("rm -rf build")
        assertEquals("没读边界", null, r.readRoot)
        assertEquals(
            "没有读边界时不改写旧文案",
            CommandEffects.note(CommandEffects.of("rm -rf build")),
            CommandReview.note(r)
        )
    }

    @Test
    fun `普通只读命令不弹窗也不产生提示行`() {
        val r = CommandReview.of("ls -la")
        assertFalse("ls 不该问", r.needsDialog)
        assertEquals(null, r.readRoot)
        assertNull("没内容就不占一行", CommandReview.note(r))
    }

    @Test
    fun `只读调用没有后果，但读的目录仍要说`() {
        // 用一条「既有后果又读相册」的命令验证 readOnly 参数真的传进了 CommandEffects：
        // 只拿 cat 试不出来（它本来就没有后果），变异会活下来。
        val r = CommandReview.of("cat /sdcard/DCIM/a.jpg && rm -rf /sdcard/DCIM", readOnly = true)
        assertTrue("只读调用无后果", r.effects.isEmpty())
        assertEquals("读边界独立于副作用标记", "/sdcard/DCIM", r.readRoot)
        val note = CommandReview.note(r)!!
        assertTrue("仍要说读了哪儿", note.contains("/sdcard/DCIM"))
        assertFalse("不许说执行后会：$note", note.contains("执行后会"))
    }

    @Test
    fun `cd 之后的相对路径按新目录算读边界`() {
        val r = CommandReview.of("cd /sdcard/DCIM && cat a.jpg")
        assertEquals("/sdcard/DCIM", r.readRoot)
        assertTrue(r.needsDialog)
        assertTrue("文案带目录", CommandReview.note(r)!!.contains("/sdcard/DCIM"))
    }

    @Test
    fun `写进受保护目录不算读，别把覆盖说成读取`() {
        val r = CommandReview.of("echo hi > /sdcard/notes.txt")
        assertEquals("重定向目标不是读", null, r.readRoot)
        val note = CommandReview.note(r)!!
        assertTrue("覆盖要报：$note", note.contains("执行后会："))
        assertFalse("不许混进读取句：$note", note.contains("会读取"))
    }

    @Test
    fun `空命令不产生空提示行但仍然要问`() {
        val r = CommandReview.of("")
        assertTrue("空命令交给工具报错，但不静默放行", r.needsDialog)
        assertNull(CommandReview.note(r))
    }

    @Test
    fun `只读命令读系统信息不触发读边界也不问`() {
        val r = CommandReview.of("getprop ro.product.model")
        assertFalse(r.needsDialog)
        assertEquals(null, r.readRoot)
        assertNull(CommandReview.note(r))
    }
}
