/**
 * R11 跨设备可携带 harness（纯 JVM，不加载 Android）。
 *
 * 单测钉的是 `PitPortability` 每个函数的边界；这里钉的是**换一台机器之后实际会发生什么**：
 * 一份真实的 `pits.json` 从一个临时目录导出、写进备份包、再从包里读出来、合进另一个
 * 临时目录的 `PitBook`，然后问那个 `PitBook`「这里要不要提醒」。
 *
 * 两条只有端到端才看得见的坏法：
 *  - **坐标键混进去**：另一台机器上 `#@500,1200` 指的是别的东西。页面照开、预警照弹，
 *    只是提示的位置不存在——比不带过去更坏。
 *  - **合并写成覆盖**：用户换机后本机攒的坑全没了，而界面一切正常。
 */
import com.beichen.polaris.core.BackupArchive
import com.beichen.polaris.core.BackupManifest
import com.beichen.polaris.core.pit.Pit
import com.beichen.polaris.core.pit.PitBook
import com.beichen.polaris.core.pit.PitPortability
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private const val NOW = 1_800_000_000_000L
private const val DAY = 86_400_000L

private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

private fun tmpDir(tag: String): File =
    File.createTempFile("pitport-$tag", "").let { f ->
        f.delete()
        f.mkdirs()
        f
    }

private fun book(dir: File, at: Long = NOW) = PitBook(File(dir, "pits.json")) { at }

private fun manifest(pits: Int, hasPits: Boolean) = BackupManifest(
    version = BackupArchive.VERSION,
    createdAt = NOW,
    conversationCount = 0,
    memoryCount = 0,
    hasConfig = false,
    pitCount = pits,
    hasPits = hasPits
)

fun main() {
    println("=== 跨设备：坑图可携带（§11.21.8） ===")

    check("端到端：A 机的坑经备份包到 B 机，坐标没过去、文案过去了") {
        val a = tmpDir("a")
        val source = book(a)
        source.record("ui_tap", "com.tencent.mm/ui_tap#确认", "click_not_found", "确认", at = NOW - DAY)
        source.record("ui_tap", "com.tencent.mm/ui_tap#确认", "click_not_found", "确认", at = NOW - 3_600_000)
        source.record("ui_tap", "com.tencent.mm/ui_tap#@500,1200", "click_not_found", "", at = NOW)

        val carried = PitPortability.portable(source.snapshot(), NOW)
        assertEquals("只带得走文案那条", 1, carried.items.size)
        assertEquals("坐标那条要报出来", 1, carried.dropped)

        val bytes = BackupArchive.create(
            manifest(carried.items.size, hasPits = true),
            conversationsJson = "[]",
            memoriesJson = "[]",
            configJson = null,
            pitsJson = json.encodeToString(carried.items)
        )
        val read = BackupArchive.read(bytes)
        assertTrue("备份包要能读回来", read is BackupArchive.ReadResult.Ok)
        val pitsJson = (read as BackupArchive.ReadResult.Ok).pitsJson
        assertTrue("坑图成员必须在包里", pitsJson != null)

        val b = tmpDir("b")
        val target = book(b)
        val incoming = json.decodeFromString<List<Pit>>(pitsJson!!)
        val merged = target.mergeAll(incoming, NOW)
        assertEquals("B 机新学到一条", 1, merged.added)
        assertTrue("B 机的坑图里不许有坐标键", target.snapshot().none { it.key.endsWith("@500,1200") })
        assertEquals("次数原样带过来", 2, target.snapshot().first().hits)
        a.deleteRecursively()
        b.deleteRecursively()
    }

    check("两台各错 2 次与 1 次，合起来正好到提醒门槛：B 机从此会预警") {
        val dir = tmpDir("warn")
        val b = book(dir)
        b.record("ui_tap", "com.tencent.mm/ui_tap#确认", "click_not_found", "确认", at = NOW - DAY)
        b.record("ui_tap", "com.tencent.mm/ui_tap#确认", "click_not_found", "确认", at = NOW - 2 * DAY)
        assertTrue("B 机自己两次还不够", b.warnFor("com.tencent.mm/ui_tap#确认") == null)

        val merged = b.mergeAll(
            listOf(
                Pit(
                    key = "com.tencent.mm/ui_tap#确认", tool = "ui_tap", code = "click_not_found",
                    sample = "确认", hits = 1, firstAt = NOW - 5 * DAY, lastAt = NOW - 5 * DAY
                )
            ),
            NOW
        )
        assertEquals("次数相加到 3", 3, merged.items.first().hits)
        assertTrue(
            "到了门槛就该提醒——取较大值会让它永远差一口气",
            b.warnFor("com.tencent.mm/ui_tap#确认") != null
        )
        dir.deleteRecursively()
    }

    check("合并是加不是覆盖：本机原有的坑一条不少") {
        val dir = tmpDir("keep")
        val b = book(dir)
        b.record("ui_tap", "ui_tap#甲", "timeout", "甲", at = NOW - DAY)
        b.record("ui_tap", "ui_tap#乙", "timeout", "乙", at = NOW - DAY)
        val merged = b.mergeAll(
            listOf(Pit("ui_tap#甲", "ui_tap", "click_not_found", "甲", hits = 1, firstAt = NOW, lastAt = NOW)),
            NOW
        )
        assertEquals("乙没被导入碰到，要留着", 2, b.size())
        assertEquals("乙算保留不算丢失", 1, merged.keptLocal)
        dir.deleteRecursively()
    }

    check("另一台机器时钟快 3 天：导入后「上次」不许出现在未来") {
        val dir = tmpDir("future")
        val b = book(dir)
        b.mergeAll(
            listOf(
                Pit(
                    key = "ui_tap#确认", tool = "ui_tap", code = "timeout", sample = "",
                    hits = 1, firstAt = NOW + 3 * DAY, lastAt = NOW + 3 * DAY
                )
            ),
            NOW
        )
        val p = b.snapshot().first()
        assertEquals("lastAt 夹到现在", NOW, p.lastAt)
        assertEquals("firstAt 不许晚于 lastAt", NOW, p.firstAt)
        dir.deleteRecursively()
    }

    check("导入方的坐标条目即便本机没有同键，也不许写进本机") {
        val dir = tmpDir("coord")
        val b = book(dir)
        val merged = b.mergeAll(
            listOf(
                Pit("com.x/ui_tap#@900,300", "ui_tap", "click_not_found", "", hits = 5, firstAt = NOW, lastAt = NOW)
            ),
            NOW
        )
        assertEquals("一条都不该进", 0, b.size())
        assertEquals("也不该报「新增」", 0, merged.added)
        dir.deleteRecursively()
    }

    check("备份包：老包没有坑图成员 → Ok 且 pitsJson 为 null（恢复时不动现有记录）") {
        val bytes = BackupArchive.create(
            manifest(0, hasPits = false), "[]", "[]", configJson = null
        )
        val read = BackupArchive.read(bytes)
        assertTrue("老包要能读回来", read is BackupArchive.ReadResult.Ok)
        assertTrue("老包读出来必须是 null，不是空数组", (read as BackupArchive.ReadResult.Ok).pitsJson == null)
    }

    check("备份包：声明带了坑图却没有成员 → 拒收") {
        val bytes = BackupArchive.create(
            manifest(2, hasPits = true), "[]", "[]", configJson = null
        )
        val read = BackupArchive.read(bytes)
        assertTrue("坏包必须拒收", read is BackupArchive.ReadResult.Invalid)
        // 断言整句而不是「包含踩坑」：理由要能让人照着修，不是只让人知道「坏了」。
        assertEquals(
            "拒收理由是给人看的，要说到具体是哪一项",
            "缺少踩坑记录",
            (read as BackupArchive.ReadResult.Invalid).reason
        )
    }

    check("备份包：条数与清单不符 → 拒收（防止半截写入被当成完整备份）") {
        val bytes = BackupArchive.create(
            manifest(3, hasPits = true), "[]", "[]", configJson = null,
            pitsJson = """[{"key":"ui_tap#确认","tool":"ui_tap","code":"timeout","sample":""}]"""
        )
        val read = BackupArchive.read(bytes)
        assertTrue("条数不符必须拒收", read is BackupArchive.ReadResult.Invalid)
    }

    check("导出侧走的是 portable()，不是把 snapshot 原样打包") {
        val src = File("app/src/main/java/com/beichen/polaris/ui/BackupUseCase.kt").readText()
        assertTrue(
            "导出必须经 PitPortability.portable 过滤——直接把 snapshot 编进包里，坐标会跟着换机",
            "PitPortability.portable(" in src
        )
        assertTrue(
            "恢复必须 mergeAll——clear 之后灌入等于覆盖，本机攒的坑全没了",
            "mergeAll(" in src && "pits.clear" !in src
        )
    }

    check("备份页文案说明了「只带走的条数」与「合并」") {
        val src = File("app/src/main/java/com/beichen/polaris/ui/BackupUseCase.kt").readText()
        assertTrue("导出结果要报条数", "条踩坑记录" in src)
        assertTrue("恢复结果要说明是合并", "已合并" in src)
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
