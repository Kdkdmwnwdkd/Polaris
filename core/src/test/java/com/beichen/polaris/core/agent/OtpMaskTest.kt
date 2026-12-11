package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OtpMask] 的判据（总表 §7 第 6 条）。
 *
 * 两组方向相反的错，都要守住：
 * - **漏打**：验证码原样进了历史，落盘后随导出外流——隐私事故；
 * - **错杀**：把快递单号打成圆点，模型答不出「刚才那条说了什么」——功能事故。
 *
 * 只有第一组会被人当成事故，所以第二组的用例写得更细：错杀的代价是隐性的
 * （用户以为模型笨），没人会去查。
 */
class OtpMaskTest {

    private fun masked(raw: String): String = OtpMask.apply(raw).text

    // ---- 该打：关键词锚 ---------------------------------------------------

    @Test
    fun `O1 中文验证码带关键词`() {
        assertEquals("您的验证码是 ••••••，5 分钟内有效", masked("您的验证码是 123456，5 分钟内有效"))
    }

    @Test
    fun `O2 英文 OTP`() {
        val out = masked("Your verification code is 987654. Do not share it.")
        assertFalse("英文关键词也要生效", out.contains("987654"))
        assertTrue(out.contains("••••••"))
    }

    @Test
    fun `O3 大写与混合大小写都要认`() {
        // 通知正文大小写不可控；关键词匹配前统一小写，这里钉住「不区分大小写」。
        assertFalse(masked("OTP: 445566").contains("445566"))
        assertFalse(masked("Passcode 778899").contains("778899"))
    }

    @Test
    fun `O4 同一句里有两处验证码都打`() {
        val out = masked("校验码 1122 或 3344 均可，任选一个")
        assertFalse(out.contains("1122"))
        assertFalse(out.contains("3344"))
        assertEquals(2, OtpMask.apply("校验码 1122 或 3344 均可，任选一个").masked)
    }

    @Test
    fun `O5 位数不同都保留位数信息`() {
        // 保留位数是刻意的：模型能说「6 位验证码」，用户自己一看就知道是不是那条。
        assertEquals("验证码 ••••", masked("验证码 1234"))
        assertEquals("验证码 ••••••••", masked("验证码 12345678"))
    }

    // ---- 该打：整条即码 ---------------------------------------------------

    @Test
    fun `O6 只有码和落款`() {
        assertEquals("【某某银行】••••••", masked("【某某银行】123456"))
        assertEquals("••••", masked("1234"))
    }

    @Test
    fun `O7 码加角括号落款与标点`() {
        assertEquals("[PayPal] ••••••", masked("[PayPal] 556677"))
    }

    // ---- 不该打：错杀就是功能事故 -----------------------------------------

    @Test
    fun `O8 快递单号不打`() {
        assertEquals("您的快递 1234 已到驿站，请及时取件", masked("您的快递 1234 已到驿站，请及时取件"))
    }

    @Test
    fun `O9 关键词在另一句时，本句数字不打`() {
        // 窗口按长度算会把快递单号圈进来；按短句断就各归各的。
        assertEquals(
            "验证码已发送，您的快递 8899 到了",
            masked("验证码已发送，您的快递 8899 到了")
        )
    }

    @Test
    fun `O10 年份形的正文不打，但年份形的验证码必须打`() {
        // 两条锚自己就能区分：「2026 年放假安排」句内有汉字、整条不是码。
        assertEquals("2026 年放假安排已发布", masked("2026 年放假安排已发布"))
        assertEquals("今天是 2026-12-07", masked("今天是 2026-12-07"))
        // 反过来：早前有一条 `^(19|20)\d{2}$` 的年份排除，会让这条**漏打**。
        // 4 位验证码恰好形如年份的情况很常见，漏打的代价是一次性凭据落进历史。
        assertEquals("验证码 ••••", masked("验证码 2026"))
    }

    @Test
    fun `O11 手机号整段不打，也不会被截出 8 位`() {
        val raw = "快递员电话 13812345678，请保持畅通"
        assertEquals(raw, masked(raw))
    }

    @Test
    fun `O12 金额与比分不打`() {
        assertEquals("您的余额 1234 元", masked("您的余额 1234 元"))
        assertEquals("比分 3 比 2", masked("比分 3 比 2"))
    }

    // ---- 边界 -------------------------------------------------------------

    @Test
    fun `O13 空串与无数字原样返回`() {
        assertEquals("", masked(""))
        assertEquals("今天天气不错", masked("今天天气不错"))
        assertEquals(0, OtpMask.apply("今天天气不错").masked)
    }

    @Test
    fun `O14 幂等：对已打码文本再打一次不变`() {
        val once = OtpMask.apply("验证码 123456")
        val twice = OtpMask.apply(once.text)
        assertEquals(once.text, twice.text)
        assertEquals("圆点不是数字，不该再次命中", 0, twice.masked)
    }

    @Test
    fun `O15 打码有上限，不会把长文里的数字全吃掉`() {
        // 10 处各自带关键词；上限 8 处，后两处保留原文。
        val raw = (1..10).joinToString("，") { "验证码 10000$it" }
        val r = OtpMask.apply(raw)
        assertEquals(OtpMask.MAX_MASKS, r.masked)
        assertTrue("超限的那处保留原文", r.text.contains("1000010"))
    }

    @Test
    fun `O16 打码字符不是 Markdown 强调符`() {
        // `*` 会被渲染成斜体，消息里出现「••••••」才不会被吃掉。
        assertEquals('•', OtpMask.MASK_CHAR)
    }
}
