package com.beichen.polaris.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 调试通道命令生成的判据（总表 §5.2 第二块）。
 *
 * 这一组守的是「工具不再自己拼命令」之后最容易坏的地方：
 * **把命令拼错，但错得不明显**。`input tap 100 200` 少一个空格、`%s` 没转义、
 * 中文照样发出去——三种错在真机上都不报错，只表现为「点了没反应」。
 */
class ShellCommandTest {

    // ---------- 坐标类 ----------

    @Test
    fun `S1 点击命令含两个坐标且顺序为 x-y`() {
        assertEquals("input tap 540 1200", ShellCommand.of(HandAction.Tap(540, 1200)))
    }

    @Test
    fun `S2 长按用同点滑动表达，时长跟着走`() {
        val cmd = ShellCommand.of(HandAction.LongPress(300, 800, durationMs = 600))
        assertEquals("input swipe 300 800 300 800 600", cmd)
    }

    @Test
    fun `S3 长按时长不是写死的 600`() {
        // 写死会让「长按 2 秒」在真机上仍只有 0.6 秒，而调用方以为它按了 2 秒。
        val cmd = ShellCommand.of(HandAction.LongPress(10, 20, durationMs = 2000))
        assertTrue("时长必须来自动作本身：$cmd", cmd!!.endsWith(" 2000"))
    }

    @Test
    fun `S4 滑动命令含四个坐标与时长`() {
        assertEquals(
            "input swipe 100 900 100 200 300",
            ShellCommand.of(HandAction.Swipe(100, 900, 100, 200, 300))
        )
    }

    // ---------- 文本类 ----------

    @Test
    fun `S5 ASCII 文本加单引号并保留原样`() {
        assertEquals("input text 'hello'", ShellCommand.of(HandAction.TypeText("hello")))
    }

    @Test
    fun `S6 空格转 %s`() {
        assertEquals("input text 'hello%sworld'", ShellCommand.of(HandAction.TypeText("hello world")))
    }

    @Test
    fun `S7 中文不给命令`() {
        // 关键一条：不是"转义一下再发"，是**根本不发**。系统会静默丢弃。
        assertNull(ShellCommand.of(HandAction.TypeText("你好")))
    }

    @Test
    fun `S8 换行不给命令`() {
        assertNull(ShellCommand.of(HandAction.TypeText("a\nb")))
    }

    @Test
    fun `S9 emoji 不给命令`() {
        assertNull(ShellCommand.of(HandAction.TypeText("ok👍")))
    }

    @Test
    fun `S10 单引号按 shell 规则闭合转义`() {
        assertEquals("input text 'it'\\''s'", ShellCommand.of(HandAction.TypeText("it's")))
    }

    @Test
    fun `S11 反斜杠先翻倍，不会被二次转义`() {
        assertEquals("input text 'a\\\\b'", ShellCommand.of(HandAction.TypeText("a\\b")))
    }

    @Test
    fun `S12 空串仍给命令`() {
        // 空串属于参数校验，不属于通道能力：这里放行，送出去也不产生副作用。
        // 若在这里返回 null，会退化成「输入失败」，把「你没给文本」说成「通道坏了」。
        assertEquals("input text ''", ShellCommand.of(HandAction.TypeText("")))
    }

    // ---------- 系统键 ----------

    @Test
    fun `S13 home back recent 三个键都有码`() {
        assertEquals("input keyevent KEYCODE_HOME", ShellCommand.of(HandAction.Key("home")))
        assertEquals("input keyevent KEYCODE_BACK", ShellCommand.of(HandAction.Key("back")))
        assertEquals("input keyevent KEYCODE_APP_SWITCH", ShellCommand.of(HandAction.Key("recent")))
    }

    @Test
    fun `S14 键名大小写与别名都收敛`() {
        assertEquals("input keyevent KEYCODE_HOME", ShellCommand.of(HandAction.Key("HOME")))
        assertEquals("input keyevent KEYCODE_APP_SWITCH", ShellCommand.of(HandAction.Key("overview")))
        assertEquals("input keyevent KEYCODE_APP_SWITCH", ShellCommand.of(HandAction.Key("recents")))
    }

    @Test
    fun `S15 未知键返回 null，不猜一个默认键`() {
        // 猜默认键最坏的情况是「模型想返回，结果按了 home」——动作发生了，但没有回执能解释它。
        assertNull(ShellCommand.of(HandAction.Key("volume_up")))
        assertNull(ShellCommand.keyCodeFor(""))
    }

    // ---------- 读界面类 ----------

    @Test
    fun `S16 读树与按节点点没有命令`() {
        assertNull(ShellCommand.of(HandAction.ReadTree))
        assertNull(ShellCommand.of(HandAction.TapNode("登录")))
    }

    // ---------- 稳定性 ----------

    @Test
    fun `S17 同一动作连调两次结果逐字相同`() {
        // 命令生成不得依赖任何外部状态（时间、随机、设备）；否则回放与重试会对不上。
        val a = HandAction.Swipe(1, 2, 3, 4, 250)
        assertEquals(ShellCommand.of(a), ShellCommand.of(a))
    }
}
