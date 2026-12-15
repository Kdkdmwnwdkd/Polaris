package com.beichen.polaris.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份包里的自定义动作后果成员（§11.21.4 ④）。
 *
 * 与坑图 / 判据库同一套契约：声明带了就必须有该成员且条数相符，老包没有该成员
 * 就读成 null（恢复时不动现有规则），而不是空数组（那会被当成「把用户规则清空」）。
 */
class BackupDependencyTest {

    private fun manifest(count: Int, has: Boolean) = BackupManifest(
        version = BackupArchive.VERSION,
        createdAt = 1_800_000_000_000L,
        conversationCount = 0,
        memoryCount = 0,
        hasConfig = false,
        dependencyCount = count,
        hasDependencies = has
    )

    private val oneRule = """[{"action":"卸载微信","effects":["小程序登录态没了"]}]"""

    @Test
    fun `带动作后果的包往返后成员还在，条数与清单一致`() {
        val bytes = BackupArchive.create(
            manifest(1, has = true), "[]", "[]", configJson = null, dependenciesJson = oneRule
        )
        val read = BackupArchive.read(bytes)
        assertTrue(read is BackupArchive.ReadResult.Ok)
        assertEquals(oneRule, (read as BackupArchive.ReadResult.Ok).dependenciesJson)
    }

    @Test
    fun `老包没有动作后果成员时读成 null，不是空数组`() {
        val bytes = BackupArchive.create(manifest(0, has = false), "[]", "[]", configJson = null)
        val read = BackupArchive.read(bytes)
        assertTrue(read is BackupArchive.ReadResult.Ok)
        assertNull((read as BackupArchive.ReadResult.Ok).dependenciesJson)
    }

    @Test
    fun `声明带了动作后果却没有成员或条数不符，拒收`() {
        val missing = BackupArchive.read(
            BackupArchive.create(manifest(2, has = true), "[]", "[]", configJson = null)
        )
        assertTrue(missing is BackupArchive.ReadResult.Invalid)
        assertTrue((missing as BackupArchive.ReadResult.Invalid).reason.contains("动作后果"))

        val mismatch = BackupArchive.read(
            BackupArchive.create(
                manifest(3, has = true), "[]", "[]", configJson = null, dependenciesJson = oneRule
            )
        )
        assertTrue(mismatch is BackupArchive.ReadResult.Invalid)
    }
}
