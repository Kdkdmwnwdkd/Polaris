package com.beichen.polaris.core.pit

import com.beichen.polaris.core.FailureGuard
import com.beichen.polaris.core.GuardVerdict
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 位置键落到坑图上之后的行为（[PitSite] × [PitBook] × [FailureGuard]）。
 *
 * 与 `PitSiteTest` 的分工：那边守「键怎么算」，这边守「算出来的键有没有被用上」。
 * 后者更容易坏——`site` 传空、忘了透传、`changedCallHint` 仍按指纹查，
 * 三种改法都不报错、不崩溃，只是让坑图重新变回「看着能用、一条不响」。
 */
class PitBookSiteTest {

    private fun tmp(): File = Files.createTempDirectory("pit-site").toFile()

    private fun tap(x: Int) = buildJsonObject {
        put("text", "确认")
        put("x", x)
        put("y", 1200)
    }

    @Test
    fun `同一按钮换坐标：指纹不同，坑图仍累加`() {
        val dir = tmp()
        val book = PitBook(File(dir, "pits.json"))
        val guard = FailureGuard(book)
        val site = PitSite.of("ui_tap", tap(540))

        repeat(3) { i ->
            val fp = guard.fingerprint("ui_tap", tap(540 + i))
            guard.onExecuted(
                fp, failed = true, tool = "ui_tap",
                code = "click_not_found", sample = "确认", site = site
            )
        }

        assertEquals("应是同一条坑", 1, book.size())
        assertEquals("三次都该累加", 3, book.snapshot().first().hits)
        assertTrue("这才是预警能响的前提", book.warnFor(site) != null)
        dir.deleteRecursively()
    }

    @Test
    fun `拦截文案按位置键取历史次数，不是按本轮指纹`() {
        val dir = tmp()
        val book = PitBook(File(dir, "pits.json"))
        val guard = FailureGuard(book)
        val site = PitSite.of("ui_tap", tap(540))

        // 历史上这个位置在别的坐标错过 5 次
        repeat(5) { i ->
            guard.onExecuted(
                "old-$i", failed = true, tool = "ui_tap",
                code = "click_not_found", sample = "确认", site = site
            )
        }
        // 本轮同一指纹错 2 次 → 触发熔断
        repeat(2) {
            guard.onExecuted(
                "cur", failed = true, tool = "ui_tap",
                code = "click_not_found", sample = "确认", site = site
            )
        }

        val verdict = guard.check("cur", duplicateInBatch = false, site = site)
        assertTrue("应被拦下", verdict is GuardVerdict.Blocked)
        val hint = (verdict as GuardVerdict.Blocked).hint
        assertTrue(
            "文案该说「这个位置历史累计 7 次」，实际：$hint",
            hint.contains("历史累计失败 7 次")
        )
        dir.deleteRecursively()
    }

    @Test
    fun `不传位置键时退回指纹记——存量调用点行为不变`() {
        val dir = tmp()
        val book = PitBook(File(dir, "pits.json"))
        val guard = FailureGuard(book)
        guard.onExecuted("fp-only", failed = true, tool = "ui_tap", code = "c", sample = "s")
        assertEquals("按指纹记也是一条", 1, book.size())
        assertTrue("键就是指纹", book.snapshot().first().key == "fp-only")
        dir.deleteRecursively()
    }
}
