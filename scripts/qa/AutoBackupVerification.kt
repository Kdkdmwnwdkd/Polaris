/**
 * §11.21.8 ① 自动备份 harness（纯 JVM，不加载 Android）。
 *
 * 单测钉的是 `AutoBackup` 每条规则；这里钉两件串起来才看得见的事：
 *
 *  1. **「以为有、其实没有」的几种走法**：没选目录却显示开着、失败后永不重试、
 *     清理把用户自己的文件删掉、失败只留在内存里（重启后界面又说三天前）；
 *  2. **接线**（`AutoBackupRunner` / `BackupUseCase` / `AppScaffold` / `SettingsScreen`
 *     依赖 Android 或 Compose，编不进 kotlinc 门禁）：比如「备份内容只有一处定义」——
 *     Runner 若自己另拼一份 BackupArchive.create，自动备份恢复出来就可能少成员。
 *
 * 这组的坏法全都不报错：备份看着一直在跑，换机那天才发现最后一份是三个月前的。
 */
import com.beichen.polaris.core.backup.AutoBackup
import com.beichen.polaris.core.backup.AutoBackup.State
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

private val root = File(System.getProperty("polaris.root") ?: ".")
private val hour = 60L * 60 * 1000
private val now = 1_800_000_000_000L

private fun src(rel: String): String = File(root, rel).readText()

private fun state(
    enabled: Boolean = true,
    uri: String? = "content://tree/x",
    lastSuccessAt: Long = now - 2 * hour,
    lastAttemptAt: Long = now - 2 * hour,
    lastError: String? = null,
    lastStamp: String = "1:1:1:1:1:1",
) = State(
    enabled = enabled,
    treeUri = uri,
    lastSuccessAt = lastSuccessAt,
    lastAttemptAt = lastAttemptAt,
    lastError = lastError,
    lastStamp = lastStamp,
)

fun main() {
    println("[A] 走到「写」这一步的条件")

    check("A-01 没选目录时不写，并说明原因是目录") {
        val d = AutoBackup.decide(state(uri = null), now, "9:9:9:9:9:9")
        assertTrue("必须是跳过", d is AutoBackup.Decision.Skip)
        assertTrue("原因里要有「目录」", (d as AutoBackup.Decision.Skip).why.contains("目录"))
    }

    check("A-02 数据没变就不写（切十次后台不该多十份）") {
        val d = AutoBackup.decide(state(lastStamp = "1:1:1:1:1:1"), now, "1:1:1:1:1:1")
        assertTrue("必须是跳过", d is AutoBackup.Decision.Skip)
        assertTrue("原因里要有「新数据」", (d as AutoBackup.Decision.Skip).why.contains("新数据"))
    }

    check("A-03 上次失败、数据没变，也必须重试") {
        // 关键回归：若拿「尝试时」的指纹判，一次失败就把后续全判成「没新数据」，
        // 用户修好目录也永远不恢复——而界面只会一直显示上次失败。
        val failed = state(
            lastError = "目录不见了",
            lastStamp = "1:1:1:1:1:1",
            lastAttemptAt = now - AutoBackup.RETRY_INTERVAL_MS - 1000,
            lastSuccessAt = now - 3 * 24 * hour,
        )
        assertEquals("失败后必须允许重试", AutoBackup.Decision.Go, AutoBackup.decide(failed, now, "1:1:1:1:1:1"))
    }

    check("A-04 刚失败过不立刻重来（否则目录真的坏了会每次切后台都失败）") {
        val failed = state(lastError = "空间不足", lastAttemptAt = now - 60_000)
        assertTrue("要跳过", AutoBackup.decide(failed, now, "9:9:9:9:9:9") is AutoBackup.Decision.Skip)
    }

    check("A-05 手动「立即备份」绕过开关与间隔，但不能绕「没目录」") {
        val off = state(enabled = false, lastAttemptAt = now)
        assertEquals("force 绕过开关", AutoBackup.Decision.Go, AutoBackup.decide(off, now, "x", force = true))
        assertTrue(
            "没目录时 force 也不行——那是没有落点，不是策略",
            AutoBackup.decide(state(uri = null), now, "x", force = true) is AutoBackup.Decision.Skip
        )
    }

    println("[B] 文件名与清理")

    check("B-01 文件名带时间戳，不同时刻不同名") {
        val a = AutoBackup.name(now)
        val b = AutoBackup.name(now + 60_000)
        assertTrue("必须是自己的前缀", a.startsWith(AutoBackup.PREFIX))
        assertTrue("不同分钟必须不同名（否则会覆盖唯一一份）", a != b)
        assertTrue("要能认回来", AutoBackup.isOurs(a))
    }

    check("B-02 清理只删自己命名规则内的文件") {
        val files = listOf(
            AutoBackup.File("发票.zip", 1, now),
            AutoBackup.File("beichen-backup.zip", 1, now),
            AutoBackup.File("beichen-auto-20261210-0300.zip", 1, now),
            AutoBackup.File("beichen-auto-20261212-0300.zip", 1, now),
        )
        assertEquals(
            "只删自己那份旧的",
            listOf("beichen-auto-20261210-0300.zip"),
            AutoBackup.toDelete(files, max = 1)
        )
    }

    check("B-03 保留份数写错（0）也不能删光") {
        val files = (1..4).map { AutoBackup.File("beichen-auto-2026120$it-0300.zip", 1, now) }
        val del = AutoBackup.toDelete(files, max = 0)
        assertEquals("留最新一份", 3, del.size)
        assertTrue("最新的不许删", "beichen-auto-20261204-0300.zip" !in del)
    }

    check("B-04 按文件名里的时间排，不看修改时间") {
        // 云盘同步会把 mtime 改成同步时刻；按 mtime 排会删掉刚写的那份。
        val files = listOf(
            AutoBackup.File("beichen-auto-20261210-0300.zip", 1, now),
            AutoBackup.File("beichen-auto-20261212-0300.zip", 1, 0),
        )
        assertEquals(
            "留下文件名里更新的那份",
            listOf("beichen-auto-20261210-0300.zip"),
            AutoBackup.toDelete(files, max = 1)
        )
    }

    println("[C] 说给用户听")

    check("C-01 四态各有各的下一步") {
        assertEquals("关着要说清不会备份", "关着：不会自动备份", AutoBackup.summary(state(enabled = false), now))
        assertTrue("没目录要说不等于没开", AutoBackup.summary(state(uri = null), now).contains("等于没开"))
        assertTrue(
            "从没成功过要把原因带出来",
            AutoBackup.summary(state(lastSuccessAt = 0, lastError = "没有写入权限，重新选一个目录"), now)
                .contains("重新选")
        )
        assertTrue("正常时带多久以前", AutoBackup.summary(state(), now).contains("小时前"))
    }

    check("C-02 太久没成功要说重话并指向目录") {
        val s = state(lastSuccessAt = now - (AutoBackup.STALE_DAYS + 1) * 24 * hour)
        assertTrue("要标记 stale", AutoBackup.stale(s, now))
        assertTrue("文案要劝去检查", AutoBackup.summary(s, now).contains("太久了"))
    }

    check("C-03 失败分类给的是下一步，不是一句「失败」") {
        assertEquals("权限问题", AutoBackup.Failure.NO_PERMISSION, AutoBackup.classify(SecurityException("x")))
        assertEquals("目录没了", AutoBackup.Failure.ROOT_GONE, AutoBackup.classify(java.io.FileNotFoundException("x")))
        assertEquals("空间不足", AutoBackup.Failure.NO_SPACE, AutoBackup.classify(RuntimeException("ENOSPC")))
        assertTrue(
            "权限问题要指到重新选目录",
            AutoBackup.failureText(AutoBackup.Failure.NO_PERMISSION).contains("重新选")
        )
        assertTrue(
            "空间问题不能也叫用户重选目录",
            !AutoBackup.failureText(AutoBackup.Failure.NO_SPACE).contains("重新选")
        )
    }

    println("[D] 接线（Android/Compose 层，读源码钉住）")

    check("D-01 先记「试过了」再写（写入过程被杀不会变成每次重来）") {
        val s = src("app/src/main/java/com/beichen/polaris/backup/AutoBackupRunner.kt")
        val attempt = s.indexOf("lastAttemptAt = now")
        val compose = s.indexOf("AutoBackupSource.compose?.invoke()")
        assertTrue("两处都要有", attempt > 0 && compose > 0)
        assertTrue("尝试必须记在组装之前", attempt < compose)
    }

    check("D-02 失败要落盘，不能只留内存") {
        val s = src("app/src/main/java/com/beichen/polaris/backup/AutoBackupRunner.kt")
        // 取最后一个 catch：文件里前面还有 runSafely 的兜底分支，substringAfter 会拿到那个，
        // 于是明明写对了也判红——检测器要先认准位置。
        val catchBlock = s.substringAfterLast("} catch (t: Throwable) {").take(400)
        assertTrue("失败分支要写 lastError", catchBlock.contains("lastError = text"))
        assertTrue("要真的存下去", catchBlock.contains("AutoBackupStore.save"))
    }

    check("D-03 写之前查持久授权（重装/云盘卸载后不能假装成功）") {
        val s = src("app/src/main/java/com/beichen/polaris/backup/AutoBackupRunner.kt")
        assertTrue("要有权限检查", s.contains("hasWritePermission"))
        assertTrue("检查要基于持久授权", s.contains("persistedUriPermissions"))
        assertTrue("没有就抛", s.contains("throw SecurityException"))
    }

    check("D-04 备份内容只有一处定义：Runner 不许自己拼包") {
        val s = src("app/src/main/java/com/beichen/polaris/backup/AutoBackupRunner.kt")
        assertTrue("要复用外面给的整包", s.contains("AutoBackupSource.compose"))
        assertTrue("不许自己组包（两份组装迟早不一致）", !s.contains("BackupArchive.create"))
    }

    check("D-05 启动时装钩子，且挂在「切后台」") {
        // 装在 BootSequence 而不是 Application：后者有 70 行上限（守卫 A4），
        // 那条守卫就是防止 onCreate 越堆越胖——不该为了一个新钩子把它放宽。
        val boot = src("app/src/main/java/com/beichen/polaris/startup/BootSequence.kt")
        assertTrue("启动步骤里要装", boot.contains("Step.AUTO_BACKUP -> AutoBackupRunner.install(app)"))
        val runner = src("app/src/main/java/com/beichen/polaris/backup/AutoBackupRunner.kt")
        assertTrue("要挂后台钩子", runner.contains("AppBackgroundHooks.register"))
    }

    check("D-06 关掉开关不删目录里的文件（那是用户的）") {
        val s = src("app/src/main/java/com/beichen/polaris/backup/AutoBackupRunner.kt")
        val fn = s.substringAfter("fun setEnabled").take(220)
        assertTrue("只改 enabled", fn.contains("copy(enabled = enabled)"))
        assertTrue("不许顺手删文件", !fn.contains("deleteDocument"))
    }

    check("D-07 设置页有入口、路由有分支") {
        val settings = src("app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt")
        assertTrue("设置里要有这一行", settings.contains("title = \"自动备份\""))
        val dest = src("app/src/main/java/com/beichen/polaris/ui/AppDest.kt")
        assertTrue("要有路由", dest.contains("AUTO_BACKUP("))
        val scaffold = src("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
        assertTrue("要有渲染分支", scaffold.contains("AppDest.AUTO_BACKUP -> AutoBackupScreen()"))
    }

    check("D-08 页面要说清「不联网」与「不含 API Key」") {
        val s = src("app/src/main/java/com/beichen/polaris/ui/AutoBackupScreen.kt")
        assertTrue("要说清同步不是我们做的", s.contains("北辰不联网"))
        assertTrue("要说清保留份数", s.contains("AutoBackup.MAX_KEEP"))
        assertTrue("要说清不含 API Key", s.contains("不含 API Key"))
        assertTrue("要说清关掉不等于删", s.contains("不会删掉目录里已有的备份"))
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
