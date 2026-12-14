package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 判据库的人话版（[DoneDigest]，总表 §11.21.8 未做项 ③ 的界面）。
 *
 * 这一组守的是「看起来对、其实读反了」的那类错：
 *  1. **次数是核对过几次，不是错过几次**——说反了，用户会把最可信的经验当成最坑的地方；
 *  2. **过期记录要留在列表里并标明不再提示**——直接消失，用户会以为记录丢了；
 *  3. **未来时间不能显示成「明天」**——另一台机器时钟快几天是常态。
 */
class DoneDigestTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private fun note(task: String, vararg lines: String, hits: Int = 1, at: Long = now) =
        DoneNote(task = task, lines = lines.toList(), hits = hits, lastAt = at)

    // —— 判据翻人话 ——

    @Test
    fun `三种写法都翻成人话`() {
        assertEquals(
            listOf(
                "屏幕上出现「退款成功」",
                "屏幕上不出现「请输入支付密码」",
                "「write_file」这一回合成功"
            ),
            DoneDigest.describe(listOf("出现：退款成功", "不出现：请输入支付密码", "工具成功：write_file"))
        )
    }

    @Test
    fun `认不出写法的那句原样包起来`() {
        // 自由文本没法自动核，但它是用户自己写的，原样显示比翻译成一句我们编的话更诚实。
        assertEquals(listOf("「页面跳回来就行」"), DoneDigest.describe(listOf("页面跳回来就行")))
    }

    @Test
    fun `空行丢掉`() {
        // 空行只可能来自损坏的文件：显示出来是一行没有主语的点。
        assertEquals(listOf("屏幕上出现「退款成功」"), DoneDigest.describe(listOf("", "  ", "出现：退款成功")))
    }

    // —— 整库翻成界面形态 ——

    @Test
    fun `最近核过的排前面`() {
        val got = DoneDigest.digest(
            listOf(
                note("refund", "出现：退款成功", at = now - 3 * day),
                note("pay", "出现：支付成功", at = now - day)
            ),
            now
        )
        assertEquals(listOf("pay", "refund"), got.map { it.id })
    }

    @Test
    fun `不依赖输入顺序`() {
        val a = note("refund", "出现：退款成功", at = now - 3 * day)
        val b = note("pay", "出现：支付成功", at = now - day)
        val d = note("delete", "出现：已删除", at = now - 2 * day)
        assertEquals(
            DoneDigest.digest(listOf(a, b, d), now).map { it.id },
            DoneDigest.digest(listOf(d, a, b), now).map { it.id }
        )
    }

    @Test
    fun `未知任务类与空记录都不显示`() {
        // 备份包是外部输入：脏 id 与没有判据的记录显示出来是一张没有主语的空卡片。
        val got = DoneDigest.digest(
            listOf(
                note("unknown_task", "出现：X"),
                note("refund"),
                note("refund", "出现：退款成功")
            ),
            now
        )
        assertEquals(listOf("refund"), got.map { it.id })
    }

    @Test
    fun `未来时间夹到现在`() {
        // 另一台机器时钟快五天：不夹的话这一页会写「-5 天前」或者「明天」。
        val got = DoneDigest.digest(listOf(note("refund", "出现：退款成功", at = now + 5 * day)), now)
        assertEquals(now, got.single().lastAt)
        assertEquals("刚刚", got.single().age)
    }

    @Test
    fun `过期记录仍显示，但标成不再提示`() {
        // 直接消失的话，用户下次遇到同类任务会问「我明明记过，怎么不提醒」。
        val got = DoneDigest.digest(
            listOf(note("refund", "出现：退款成功", at = now - (DoneLibrary.KEEP_DAYS + 1) * day)),
            now
        )
        assertEquals(1, got.size)
        assertFalse("过期的不该再进计划卡片", got.single().fresh)
    }

    @Test
    fun `期内的记录标成还在提示`() {
        val got = DoneDigest.digest(listOf(note("refund", "出现：退款成功", at = now - day)), now)
        assertTrue("一天前核过的当然还算新鲜", got.single().fresh)
    }

    @Test
    fun `次数为零或负数按一次算`() {
        // 损坏文件里可能是 0：界面上写「核对过 0 次」等于说这条不可信，正好说反。
        val got = DoneDigest.digest(listOf(note("refund", "出现：退款成功", hits = 0)), now)
        assertEquals(1, got.single().hits)
    }

    // —— 措辞 ——

    @Test
    fun `次数文案自己也夹零`() {
        // digest 已经把 0 夹成 1，但 hitsText 是公开函数，单独传 0 也得说「1 次」：
        // 两处都夹是有意的——调用方漏掉一处，另一处还能兜住。
        // 这条测试是变异门禁逼出来的：DU2 把这里的夹零去掉，一条都没红。
        assertEquals("核对过 1 次", DoneDigest.hitsText(0))
        assertEquals("核对过 1 次", DoneDigest.hitsText(-3))
    }

    @Test
    fun `次数说的是核对过，不是错过`() {
        val text = DoneDigest.hitsText(5)
        assertTrue("说成「错过」意思正好反了：这数越大说明这条越稳", text.contains("核对过"))
        assertTrue("要带具体的次数", text.contains("5"))
        assertFalse("不能说成出错", text.contains("错过"))
    }

    @Test
    fun `过期说明要带多久以前`() {
        val text = DoneDigest.staleText("6 个月前")
        assertTrue("用户要知道这条有多旧", text.contains("6 个月前"))
        assertTrue("必须说清不再提示，否则他以为还会提醒", text.contains("不再提示"))
    }

    @Test
    fun `汇总说几类和最近一次`() {
        val tasks = DoneDigest.digest(
            listOf(
                note("refund", "出现：退款成功", at = now - 3 * day),
                note("pay", "出现：支付成功", at = now - day)
            ),
            now
        )
        val text = DoneDigest.summary(tasks, now)
        assertTrue("要说几类", text.contains("2 类"))
        assertTrue("要带最近一次，用户才知道它还新不新", text.contains("1 天前"))
    }

    @Test
    fun `空库的汇总是空串`() {
        // 空态由界面自己写（要说清门槛），这里不能先拼出「0 类任务」那种看着像故障的句子。
        assertEquals("", DoneDigest.summary(emptyList(), now))
    }
}
