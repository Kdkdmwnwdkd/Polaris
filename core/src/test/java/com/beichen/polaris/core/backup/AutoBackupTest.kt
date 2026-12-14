package com.beichen.polaris.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * 自动备份的规则层（[AutoBackup]，总表 §11.21.8 ① 的最后一格）。
 *
 * 这一组守的全是「不报错、只是结论错了」的坏法——它们没有一条会让 App 崩，也没有一条
 * 能被「点一遍界面」发现：
 *
 *  1. **每次都写**：切十次后台，云盘里多十个一样的包；
 *  2. **固定名覆盖**：某次写到一半被杀，唯一一份备份就是坏的；
 *  3. **清理时误删**：把用户自己放进那个目录的文件删掉，是数据损坏不是清理；
 *  4. **失败静默**：用户以为一直在备份，换机时发现最后一份是三个月前的；
 *  5. **失败后不再重试**：拿「尝试」的指纹去比，一次失败就把后续全判成「没新数据」。
 */
class AutoBackupTest {

    private val now = 1_800_000_000_000L
    private val hour = 60L * 60 * 1000
    private val day = 24 * hour
    private val utc = ZoneId.of("UTC")

    private fun state(
        enabled: Boolean = true,
        uri: String? = "content://tree/backup",
        lastSuccessAt: Long = now - 2 * hour,
        lastAttemptAt: Long = now - 2 * hour,
        lastError: String? = null,
        lastStamp: String = "1:100:2:3:4:5",
        kept: Int = 1,
        lastBytes: Long = 0L,
    ) = AutoBackup.State(
        enabled = enabled,
        treeUri = uri,
        lastSuccessAt = lastSuccessAt,
        lastAttemptAt = lastAttemptAt,
        lastBytes = lastBytes,
        lastError = lastError,
        lastStamp = lastStamp,
        kept = kept,
    )

    // —— 写不写 ——

    @Test
    fun `没选目录就不写`() {
        val d = AutoBackup.decide(state(uri = null), now, "9:9:9:9:9:9")
        assertTrue("没地方写，跳过", d is AutoBackup.Decision.Skip)
        assertTrue("原因要说清是目录", (d as AutoBackup.Decision.Skip).why.contains("目录"))
    }

    @Test
    fun `关着就不写`() {
        // 只判「是 Skip」不够：指纹不同 + 间隔未到也会 Skip，于是「关掉也写」这个变异
        // 一条测试都不会红（变异门禁抓到的测试空洞）。要判原因。
        val d = AutoBackup.decide(state(enabled = false), now, "9:9:9:9:9:9")
        assertTrue("关掉就是关掉", d is AutoBackup.Decision.Skip)
        assertTrue("原因要说清是没开", (d as AutoBackup.Decision.Skip).why.contains("没开"))
    }

    @Test
    fun `手动立即备份不受开关与间隔限制`() {
        // 「立即备份一次」是用户明确要求；若还要等 6 小时窗口，按钮看着就是坏的。
        val off = state(enabled = false, lastAttemptAt = now - 1000)
        assertTrue("force 绕过开关", AutoBackup.decide(off, now, "1:100:2:3:4:5", force = true) == AutoBackup.Decision.Go)
        // 但没选目录时仍然不能写——那是物理上没有落点，不是策略问题。
        assertTrue(
            "没目录时 force 也不行",
            AutoBackup.decide(state(uri = null), now, "x", force = true) is AutoBackup.Decision.Skip
        )
    }

    @Test
    fun `没有新数据不写`() {
        // 指纹相同 + 上次成功 = 无变更。这是「云盘里全是重复包」的唯一防线。
        val d = AutoBackup.decide(state(lastStamp = "1:100:2:3:4:5"), now, "1:100:2:3:4:5")
        assertTrue("没变就不写", d is AutoBackup.Decision.Skip)
        assertTrue("原因要说清是没数据", (d as AutoBackup.Decision.Skip).why.contains("新数据"))
    }

    @Test
    fun `上次失败时数据没变也要重试`() {
        // 关键回归：若拿「尝试时」的指纹比，一次失败之后指纹已经写进去了，
        // 后续所有判定都成立「没新数据」，于是永远不重试——用户修好目录也不会恢复。
        val failed = state(
            lastError = "目录不见了",
            lastStamp = "1:100:2:3:4:5",
            lastAttemptAt = now - AutoBackup.RETRY_INTERVAL_MS - 1000,
            lastSuccessAt = now - 3 * day,
        )
        assertEquals(
            "失败后必须允许重试",
            AutoBackup.Decision.Go,
            AutoBackup.decide(failed, now, "1:100:2:3:4:5")
        )
    }

    @Test
    fun `失败后重试窗口是三十分钟不是六小时`() {
        // 失败往往因为目录被删、授权丢了——用户很可能马上就修。若沿用 6 小时窗口，
        // 他修好之后半天看不到恢复，只会认为这功能坏了。
        val base = state(lastError = "目录不见了", lastStamp = "1:1:1:1:1:1")
        assertEquals(
            "过了重试窗口就该再试",
            AutoBackup.Decision.Go,
            AutoBackup.decide(base.copy(lastAttemptAt = now - AutoBackup.RETRY_INTERVAL_MS - 1000), now, "1:1:1:1:1:1")
        )
        assertTrue(
            "但没到窗口不能一直试（目录真的坏了会每次切后台失败一遍）",
            AutoBackup.decide(base.copy(lastAttemptAt = now - AutoBackup.RETRY_INTERVAL_MS + 60_000), now, "1:1:1:1:1:1")
                is AutoBackup.Decision.Skip
        )
    }

    @Test
    fun `失败后重试太早不写`() {
        val failed = state(lastError = "空间不足", lastAttemptAt = now - 60_000)
        val d = AutoBackup.decide(failed, now, "1:100:2:3:4:5")
        assertTrue("刚失败过，别立刻再来", d is AutoBackup.Decision.Skip)
    }

    @Test
    fun `成功之后六小时内不重复写`() {
        val s = state(lastAttemptAt = now - 2 * hour)
        assertTrue(
            "切后台太频繁，必须有这道闸",
            AutoBackup.decide(s, now, "9:9:9:9:9:9") is AutoBackup.Decision.Skip
        )
        assertTrue(
            "过了窗口就该写",
            AutoBackup.decide(s.copy(lastAttemptAt = now - 7 * hour), now, "9:9:9:9:9:9") == AutoBackup.Decision.Go
        )
    }

    @Test
    fun `指纹能感知改内容与删会话`() {
        val a = AutoBackup.stamp(3, 1000, 5, 2, 7, 1)
        val b = AutoBackup.stamp(3, 1001, 5, 2, 7, 1) // 改了一条
        val c = AutoBackup.stamp(2, 1000, 5, 2, 7, 1) // 删了一条旧会话
        assertFalse("改内容要变", a == b)
        assertFalse("删会话要变（时间之和会变出别的值）", a == c)
    }

    // —— 文件名与清理 ——

    @Test
    fun `文件名带时间戳且能解析回来`() {
        val at = 1_700_000_000_000L
        val name = AutoBackup.name(at, utc)
        assertTrue("必须是自己的前缀", name.startsWith(AutoBackup.PREFIX))
        assertTrue("必须是 zip", name.endsWith(".zip"))
        assertTrue("要认得出是自己的", AutoBackup.isOurs(name))
        // 同一天不同分钟必须不同名——固定名覆盖是这一格最贵的错。
        assertFalse(
            "不同时刻不能同名",
            name == AutoBackup.name(at + 60_000, utc)
        )
        assertTrue("解析出的时间误差不超过一分钟", kotlin.math.abs(AutoBackup.timeOf(name)!! - at) < 60_000)
    }

    @Test
    fun `不认别人的文件名`() {
        assertFalse("用户手动导出的那个包不是我们的", AutoBackup.isOurs("beichen-backup.zip"))
        assertFalse("同前缀但格式不对也不认", AutoBackup.isOurs("beichen-auto-2026.zip"))
        assertEquals("不认识的解析不出时间", null, AutoBackup.timeOf("我的资料.zip"))
    }

    @Test
    fun `清理只删自己写的文件`() {
        val files = listOf(
            AutoBackup.File("我的重要资料.zip", 1, now),
            AutoBackup.File("beichen-backup.zip", 1, now),
            AutoBackup.File("beichen-auto-20261210-0300.zip", 1, now),
            AutoBackup.File("beichen-auto-20261211-0300.zip", 1, now),
        )
        val del = AutoBackup.toDelete(files, max = 1)
        assertEquals(
            "只删自己那份旧的，用户的东西一根手指都不碰",
            listOf("beichen-auto-20261210-0300.zip"),
            del
        )
    }

    @Test
    fun `清理至少留一份`() {
        val files = (1..5).map {
            AutoBackup.File("beichen-auto-2026120$it-0300.zip", 1, now)
        }
        // max = 0 是配置写错/未来调用方传错，绝不能变成「删光」。
        val del = AutoBackup.toDelete(files, max = 0)
        assertEquals("留最新那一份", 4, del.size)
        assertFalse("最新的不许删", "beichen-auto-20261205-0300.zip" in del)
    }

    @Test
    fun `按文件名里的时间排而不是修改时间`() {
        // 云盘客户端会把同步下来的文件 mtime 改成同步时刻；
        // 按 mtime 排会把刚写的那份当成最旧的删掉，留下更早的。
        val files = listOf(
            AutoBackup.File("beichen-auto-20261210-0300.zip", 1, modifiedAt = now), // 旧文件、新 mtime
            AutoBackup.File("beichen-auto-20261212-0300.zip", 1, modifiedAt = 0),   // 新文件、旧 mtime
        )
        assertEquals(
            "留下的是文件名里更新的那份",
            listOf("beichen-auto-20261210-0300.zip"),
            AutoBackup.toDelete(files, max = 1)
        )
    }

    @Test
    fun `只有一份时不删`() {
        val files = listOf(AutoBackup.File("beichen-auto-20261210-0300.zip", 1, now))
        assertTrue("没什么可删的", AutoBackup.toDelete(files, max = 5).isEmpty())
    }

    // —— 说人话 ——

    @Test
    fun `多久以前的分档`() {
        assertEquals("刚刚", AutoBackup.ageText(0))
        assertEquals("刚刚", AutoBackup.ageText(-5_000))
        assertEquals("3 分钟前", AutoBackup.ageText(3 * 60_000L))
        assertEquals("5 小时前", AutoBackup.ageText(5 * hour))
        assertEquals("9 天前", AutoBackup.ageText(9 * day))
    }

    @Test
    fun `四态各有各的下一步`() {
        assertEquals("关着：不会自动备份", AutoBackup.summary(state(enabled = false), now))
        assertTrue(
            "没选目录要说不等于没开",
            AutoBackup.summary(state(uri = null), now).contains("等于没开")
        )
        val never = AutoBackup.summary(
            state(lastSuccessAt = 0, lastError = "目录不见了（被删除），重新选一个目录"),
            now
        )
        assertTrue("没成功过要把原因带出来", never.contains("还没成功过") && never.contains("重新选"))
        val healthy = AutoBackup.summary(state(lastBytes = 4_200_000, kept = 3), now)
        assertTrue("正常的要说多久以前", healthy.contains("2 小时前"))
        assertTrue("带体积", healthy.contains("MB"))
        assertTrue("带保留份数", healthy.contains("保留 3 份"))
    }

    @Test
    fun `太久没成功要说重话`() {
        val s = state(lastSuccessAt = now - (AutoBackup.STALE_DAYS + 2) * day)
        assertTrue("要标出来", AutoBackup.stale(s, now))
        assertTrue("要劝用户去检查目录", AutoBackup.summary(s, now).contains("太久了"))
        assertFalse("刚成功过不算", AutoBackup.stale(state(lastSuccessAt = now - hour), now))
        assertFalse("从没成功过不算「太久没成功」——那是另一种状态", AutoBackup.stale(state(lastSuccessAt = 0), now))
    }

    @Test
    fun `失败原因分类给的是下一步`() {
        assertEquals(AutoBackup.Failure.NO_PERMISSION, AutoBackup.classify(SecurityException("x")))
        assertEquals(AutoBackup.Failure.ROOT_GONE, AutoBackup.classify(java.io.FileNotFoundException("x")))
        assertEquals(AutoBackup.Failure.NO_SPACE, AutoBackup.classify(RuntimeException("write failed: ENOSPC")))
        assertEquals(AutoBackup.Failure.UNKNOWN, AutoBackup.classify(RuntimeException("怪错")))
        assertTrue(
            "权限的说法要指到「重新选目录」",
            AutoBackup.failureText(AutoBackup.Failure.NO_PERMISSION).contains("重新选")
        )
        assertTrue(
            "空间不足的说法不能也叫用户重选目录",
            AutoBackup.failureText(AutoBackup.Failure.NO_SPACE).contains("空间")
        )
    }
}
