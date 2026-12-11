package com.beichen.polaris.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份包里的坑图成员（§11.21.8）。
 *
 * 这层判据守的是「包里的东西和清单对不上」——那种坏法恢复时不会崩，只是把
 * 半截写入的记录当成完整备份灌进去，或者反过来把完整的包拒了、用户以为文件坏了。
 */
class BackupPitsTest {

    private fun manifest(pits: Int, hasPits: Boolean) = BackupManifest(
        version = BackupArchive.VERSION,
        createdAt = 1_800_000_000_000L,
        conversationCount = 0,
        memoryCount = 0,
        hasConfig = false,
        pitCount = pits,
        hasPits = hasPits
    )

    private val onePit = """[{"key":"ui_tap#确认","tool":"ui_tap","code":"timeout","sample":""}]"""

    @Test
    fun `带坑图的包往返后成员还在，条数与清单一致`() {
        val bytes = BackupArchive.create(
            manifest(1, hasPits = true), "[]", "[]", configJson = null, pitsJson = onePit
        )
        val read = BackupArchive.read(bytes)
        assertTrue(read is BackupArchive.ReadResult.Ok)
        assertEquals(
            "坑图成员要原样读回来",
            onePit,
            (read as BackupArchive.ReadResult.Ok).pitsJson
        )
    }

    @Test
    fun `老包没有坑图成员时读成 null，不是空数组`() {
        val bytes = BackupArchive.create(manifest(0, hasPits = false), "[]", "[]", configJson = null)
        val read = BackupArchive.read(bytes)
        assertTrue(read is BackupArchive.ReadResult.Ok)
        // null = 「这个包不懂坑图」，恢复时不动现有记录；空数组 = 「把用户的坑清空」。
        // 两者都合法，但语义相反——老包必须落进前者。
        assertNull((read as BackupArchive.ReadResult.Ok).pitsJson)
    }

    @Test
    fun `声明带了坑图却没有成员，拒收`() {
        val bytes = BackupArchive.create(manifest(2, hasPits = true), "[]", "[]", configJson = null)
        val read = BackupArchive.read(bytes)
        assertTrue("坏包必须拒收", read is BackupArchive.ReadResult.Invalid)
        assertTrue(
            "理由要说清是踩坑记录，不能只说「包坏了」",
            (read as BackupArchive.ReadResult.Invalid).reason.contains("踩坑")
        )
    }

    @Test
    fun `条数与清单不符，拒收`() {
        val bytes = BackupArchive.create(
            manifest(3, hasPits = true), "[]", "[]", configJson = null, pitsJson = onePit
        )
        val read = BackupArchive.read(bytes)
        assertTrue(
            "清单说 3 条、实际 1 条 —— 半截写入不能被当成完整备份",
            read is BackupArchive.ReadResult.Invalid
        )
    }
}
