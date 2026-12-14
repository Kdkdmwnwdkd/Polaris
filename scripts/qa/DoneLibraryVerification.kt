/**
 * §11.21.8 ① 判据可携带 harness（纯 JVM，不加载 Android）。
 *
 * 单测钉的是 `DoneLibrary` 每条规则；这里钉三件只有串起来才看得见的事：
 *  1. **一台学会、换台机器还能用**：记 → 落盘 → 新实例读回 → 提计划时查得到；
 *  2. **换 App 也认，但只当参考**：同一任务类在不同 App 下的文案未必一样，
 *     所以提示必须自带「不是本次判据」——少这半句，用户会以为系统已经核过了；
 *  3. **接线**（`ReceiptFacade` / `PlanTool` / `PlanCard` / `BackupUseCase` 依赖 Android
 *     或 Compose，编不进 kotlinc 门禁），以及「库里的话不许流进判定」这条边界。
 *
 * 这组的坏法都不报错：提示永远空（键选错、没人记）、把库里的句子当判据（伪造完成）、
 * 或者备份里带了成员却没恢复（用户看到「已合并 3 类」而卡片上永远没有那一行）。
 */
import com.beichen.polaris.core.BackupArchive
import com.beichen.polaris.core.BackupManifest
import com.beichen.polaris.core.agent.DoneBook
import com.beichen.polaris.core.agent.DoneLibrary
import com.beichen.polaris.core.agent.DoneNote
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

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

private val day = 24L * 60 * 60 * 1000
private val now = 1_800_000_000_000L

private val json = Json { ignoreUnknownKeys = true }

private fun tempBook(name: String): Pair<File, DoneBook> {
    val dir = java.nio.file.Files.createTempDirectory("done-$name").toFile()
    val file = File(dir, "done.json")
    return file to DoneBook(file) { now }
}

private val receiptSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/ReceiptFacade.kt").readText() }
private val planToolSrc by lazy { File("app/src/main/java/com/beichen/polaris/tools/PlanTool.kt").readText() }
private val planCardSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/PlanCard.kt").readText() }
private val planBrokerSrc by lazy { File("core/src/main/java/com/beichen/polaris/core/agent/PlanBroker.kt").readText() }
private val backupSrc by lazy { File("app/src/main/java/com/beichen/polaris/ui/BackupUseCase.kt").readText() }

fun main() {
    println("=== §11.21.8 ① 判据可携带 ===")

    // ---- 端到端：记 → 落盘 → 查 ----

    check("L-01 做成一单退款，下次退另一单时卡片上就有提示") {
        val (_, book) = tempBook("roundtrip")
        book.remember(DoneLibrary.tasks("帮我把这单退款"), listOf("出现：订单 20261127001 已退款"))
        val hint = book.hint(DoneLibrary.tasks("再帮我退掉一单"))
        assertTrue("要查得到：$hint", hint != null)
        assertTrue("必须自带「不是本次判据」", hint!!.contains("不是本次判据"))
        assertTrue("要说清是退款这类事", hint.contains("退款"))
        assertTrue("订单号必须被抹掉：$hint", !hint.contains("20261127001"))
    }

    check("L-02 换个 App 做同一类事，仍然认得（提示语不同就只是参考）") {
        val (_, book) = tempBook("crossapp")
        book.remember(DoneLibrary.tasks("在微信里退款"), listOf("出现：退款成功"))
        assertTrue("淘宝退款也该命中同一任务类", book.hint(DoneLibrary.tasks("在淘宝退款")) != null)
    }

    check("L-03 不同任务类不互相串") {
        val (_, book) = tempBook("nocross")
        book.remember(DoneLibrary.tasks("帮我退款"), listOf("出现：退款成功"))
        assertEquals("没做过卸载，不能拿退款的提示顶上", null, book.hint(DoneLibrary.tasks("帮我卸载这个应用")))
    }

    check("L-04 落盘后新实例读得回来（换台机器/重启进程）") {
        val (file, book) = tempBook("persist")
        book.remember(DoneLibrary.tasks("帮我退款"), listOf("出现：退款成功"))
        val again = DoneBook(file) { now }
        assertEquals("磁盘上有 1 类", 1, again.size())
        assertTrue("读回来还能提示", again.hint(DoneLibrary.tasks("退款")) != null)
    }

    check("L-05 备份合并：次数相加，判据跟新的一边") {
        val (_, book) = tempBook("merge")
        book.remember(DoneLibrary.tasks("退款"), listOf("出现：本机句子"))
        val merged = book.mergeAll(
            listOf(DoneNote("refund", listOf("出现：对方句子"), hits = 1, lastAt = now + 1000))
        )
        assertEquals("两台各一次，合起来两次", 2, merged[0].hits)
        assertEquals("判据跟时间更新的那一边", listOf("出现：对方句子"), merged[0].lines)
    }

    check("L-06 太长不提示：半年前的句子可能已经改了") {
        val (_, book) = tempBook("stale")
        book.remember(DoneLibrary.tasks("退款"), listOf("出现：退款成功"), at = now - (DoneLibrary.KEEP_DAYS + 1) * day)
        assertEquals("过期的记录还留着，但不再提示", 1, book.size())
        assertEquals("不许拿旧句子当依据", null, book.hint(DoneLibrary.tasks("退款")))
    }

    // ---- 备份包往返 ----

    check("L-07 备份包里带着判据库，读回来条数对得上") {
        val notes = listOf(DoneNote("refund", listOf("出现：退款成功"), hits = 2, lastAt = now))
        val manifest = BackupManifest(
            version = BackupArchive.VERSION, createdAt = now,
            conversationCount = 0, memoryCount = 0, hasConfig = false,
            criteriaCount = notes.size, hasCriteria = true
        )
        val bytes = BackupArchive.create(
            manifest, "[]", "[]", configJson = null, criteriaJson = json.encodeToString(notes)
        )
        val read = BackupArchive.read(bytes)
        assertTrue("必须是合法包：$read", read is BackupArchive.ReadResult.Ok)
        val ok = read as BackupArchive.ReadResult.Ok
        assertEquals("判据成员要在包里", notes, json.decodeFromString<List<DoneNote>>(ok.criteriaJson!!))
        assertTrue("清单要声明带判据", ok.manifest.hasCriteria)
    }

    check("L-08 声明带判据却没有成员：拒收（不静默当成零条）") {
        val manifest = BackupManifest(
            version = BackupArchive.VERSION, createdAt = now,
            conversationCount = 0, memoryCount = 0, hasConfig = false,
            criteriaCount = 1, hasCriteria = true
        )
        val bytes = BackupArchive.create(manifest, "[]", "[]", configJson = null)
        val read = BackupArchive.read(bytes)
        assertTrue("缺成员必须拒收：$read", read is BackupArchive.ReadResult.Invalid)
    }

    check("L-09 条数与清单不符：拒收（包被截断过）") {
        val manifest = BackupManifest(
            version = BackupArchive.VERSION, createdAt = now,
            conversationCount = 0, memoryCount = 0, hasConfig = false,
            criteriaCount = 3, hasCriteria = true
        )
        val one = listOf(DoneNote("refund", listOf("出现：退款成功"), hits = 1, lastAt = now))
        val bytes = BackupArchive.create(
            manifest, "[]", "[]", configJson = null, criteriaJson = json.encodeToString(one)
        )
        assertTrue("条数对不上必须拒收", BackupArchive.read(bytes) is BackupArchive.ReadResult.Invalid)
    }

    // ---- 接线：Android 层只能读源码 ----

    check("L-10 只有「全部核过」的回合才记（没过、没法核都不记）") {
        val body = receiptSrc.substringAfter("val report = DoneCriteria.judge").substringBefore("_notice.value")
        assertTrue("要判「有没有判据」", body.contains("report.total > 0"))
        assertTrue("要判「是不是全过」", body.contains("report.met == report.total"))
        assertTrue("记录要交给库", body.contains("rememberDone("))
        assertTrue("记录失败不能把回合打挂", body.contains("runCatching"))
    }

    check("L-11 提计划时把提示交给卡片，且不塞进工具结果（模型不许照抄）") {
        assertTrue("要算提示", planToolSrc.contains("suggest("))
        assertTrue("要交给 propose", planToolSrc.contains("timeoutSec, hint"))
        val approved = planToolSrc.substringAfter("is PlanBroker.Decision.Approved ->").take(600)
        assertTrue("批准回执里不许出现库里的句子：$approved", !approved.contains("hint"))
    }

    check("L-12 提示与「做完的标准」在卡片上是两块，不许并成一块") {
        assertTrue("要有历史提示块", planCardSrc.contains("PlanHistoryBlock(plan.hint)"))
        assertTrue("要独立成一个 Composable", planCardSrc.contains("internal fun PlanHistoryBlock"))
        val expectBlock = planCardSrc.substringAfter("internal fun PlanExpectBlock").take(200)
        assertTrue("判据块里不许塞提示", !expectBlock.contains("hint"))
    }

    check("L-13 计划只把提示当展示字段，没有别处消费它") {
        assertTrue("字段要带注释说清只提示", planBrokerSrc.contains("只提示，不参与判定"))
        assertTrue("propose 要能接", planBrokerSrc.contains("hint: String? = null"))
        // 判据来源只能有一处：propose 的 expect。hint 若被拼进 expect，就成了「拿上一次当这一次」。
        assertTrue("hint 不许拼进 expect", !planBrokerSrc.contains("expect = expect + hint"))
    }

    check("L-14 备份导出与恢复都接上了判据库") {
        assertTrue("导出要打标", backupSrc.contains("hasCriteria = true"))
        assertTrue("导出要带条数", backupSrc.contains("criteriaCount = doneNotes.size"))
        assertTrue("恢复必须合并（覆盖会把本机这份抹掉）", backupSrc.contains("mergeAll(incoming)"))
        assertTrue("回执要说「已合并」", backupSrc.contains("类任务的判据（已合并）"))
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
