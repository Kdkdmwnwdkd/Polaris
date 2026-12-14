/**
 * §11.21.8 未做项 ① 偏好可携带 harness（纯 JVM，不加载 Android）。
 *
 * 单测钉的是 `PreferencePortability` 每条规则；这里钉的是**换一台机器之后实际会发生什么**：
 * 一份真实的 `preferences.json` 写进备份包、从包里读出来、落到另一个「本机」状态上，
 * 并且读源码钉住接线（`BackupUseCase` 依赖 Android，编不进 kotlinc 门禁）。
 *
 * 三类只有端到端才看得见的坏法：
 *  - **空串档位进包**：`approvalTier()` 读不到时是空串，落进包里再被 normalize，
 *    就变成「用户明确选了智能审核」——老机器上他从没设过的那个选择被凭空造出来；
 *  - **老包把开关全关掉**：把「没记」当成 false；
 *  - **更宽的档位被静默采纳**：新机上以后少问很多次，不报错、不弹窗。
 */
import com.beichen.polaris.core.BackupArchive
import com.beichen.polaris.core.BackupManifest
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.settings.PreferencePortability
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

private val json = Json { ignoreUnknownKeys = true }

private val useCaseSrc by lazy {
    File("app/src/main/java/com/beichen/polaris/ui/BackupUseCase.kt").readText()
}

private fun manifest(hasPrefs: Boolean) = BackupManifest(
    version = BackupArchive.VERSION,
    createdAt = NOW,
    conversationCount = 0,
    memoryCount = 0,
    hasConfig = false,
    hasPreferences = hasPrefs
)

private fun local(
    planMode: Boolean = false,
    notify: Boolean = false,
    autoResume: Boolean = true,
    tier: String = ApprovalTier.STANDARD,
) = PreferencePortability.Local(planMode, notify, autoResume, tier)

fun main() {
    println("== 偏好跨设备：端到端 ==")

    check("P-01 新包往返：四项都能从包里读回来并落到「另一台机器」") {
        val carried = PreferencePortability.Carried(
            planMode = true,
            completionNotify = true,
            autoResume = false,
            approvalTier = ApprovalTier.STRICT
        )
        val bytes = BackupArchive.create(
            manifest(hasPrefs = true), "[]", "[]", configJson = null,
            preferencesJson = json.encodeToString(carried)
        )
        val read = BackupArchive.read(bytes)
        assertTrue("包必须读得回来", read is BackupArchive.ReadResult.Ok)
        read as BackupArchive.ReadResult.Ok
        val back = json.decodeFromString<PreferencePortability.Carried>(read.preferencesJson!!)
        assertEquals("计划模式", true, back.planMode)
        assertEquals("完成提醒", true, back.completionNotify)
        assertEquals("自动续跑", false, back.autoResume)
        assertEquals("档位", ApprovalTier.STRICT, back.approvalTier)

        val r = PreferencePortability.resume(back, local())
        assertEquals("计划模式要写", true, r.planMode)
        assertEquals("完成提醒要写", true, r.completionNotify)
        assertEquals("自动续跑要写", false, r.autoResume)
        assertEquals("档位要写（更严）", ApprovalTier.STRICT, r.approvalTier)
        assertEquals("四项都算采纳", 4, r.applied)
    }

    check("P-02 老备份件（hasPreferences=false，没有成员）→ 一项不动") {
        val bytes = BackupArchive.create(manifest(hasPrefs = false), "[]", "[]", configJson = null)
        val read = BackupArchive.read(bytes)
        assertTrue("老包要能读", read is BackupArchive.ReadResult.Ok)
        read as BackupArchive.ReadResult.Ok
        assertEquals("老包没有偏好成员", null, read.preferencesJson)
        val r = PreferencePortability.resume(null, local(planMode = true, notify = true))
        assertTrue("一项都不许写", !r.anyChange)
        assertEquals("也不许报「带了 0 项」", null, r.note())
    }

    check("P-03 声明带却没成员 → 拒收（防止半截写入被当成完整备份）") {
        val bytes = BackupArchive.create(manifest(hasPrefs = true), "[]", "[]", configJson = null)
        val read = BackupArchive.read(bytes)
        assertTrue("必须拒收", read is BackupArchive.ReadResult.Invalid)
        val reason = (read as BackupArchive.ReadResult.Invalid).reason
        assertTrue("理由要指向偏好：$reason", "偏好" in reason)
    }

    check("P-04 包里只记一项时，其余三项保持本机") {
        val carried = PreferencePortability.Carried(planMode = true)
        val r = PreferencePortability.resume(carried, local(notify = true, autoResume = true))
        assertEquals("计划模式", true, r.planMode)
        assertEquals("提醒不许被关", null, r.completionNotify)
        assertEquals("续跑不许被关", null, r.autoResume)
        assertEquals("只算一项", 1, r.applied)
    }

    check("P-05 更宽的档位按住，且回执说清是哪一档") {
        val carried = PreferencePortability.Carried(approvalTier = ApprovalTier.AUTO)
        val r = PreferencePortability.resume(carried, local(tier = ApprovalTier.STANDARD))
        assertEquals("不许写更宽的档", null, r.approvalTier)
        val note = r.note().orEmpty()
        assertTrue("要说保持本机哪一档：$note", "保持本机的「智能审核」" in note)
        assertTrue("要说备份里想要哪一档：$note", "更宽松的「完全放权」" in note)
    }

    check("P-06 空串档位不进包（读源码）") {
        // approvalTier() 读不到时返回空串。空串写进包，恢复侧 normalize("") 会退成 STANDARD，
        // 等于替用户「明确选了一次智能审核」——他从没做过这个选择。
        assertTrue(
            "导出时档位必须 ifBlank { null }",
            useCaseSrc.contains("config.approvalTier().ifBlank { null }")
        )
    }

    println("== 接线（读源码钉住，Android 层编不进 kotlinc）==")

    check("W-01 导出必须声明 hasPreferences 并把偏好成员交给 create") {
        assertTrue("manifest 要挂挡", useCaseSrc.contains("hasPreferences = true"))
        assertTrue("成员要进包", useCaseSrc.contains("json.encodeToString(prefs)"))
        assertTrue("偏好对象要真的从 ConfigStore 读", useCaseSrc.contains("PreferencePortability.Carried("))
    }

    check("W-02 恢复必须走 resume，且逐项落（不许无条件写）") {
        assertTrue("必须经纯函数判决", useCaseSrc.contains("PreferencePortability.resume("))
        for (field in listOf("planMode", "completionNotify", "autoResume", "approvalTier")) {
            assertTrue(
                "$field 必须 ?.let 才写——无条件写会把「没记」变成「写成 null/false」",
                useCaseSrc.contains("r.$field?.let")
            )
        }
        // 无条件写的特征：setApprovalTier 出现在 ?.let 之外
        val setTierCount = Regex("""config\.setApprovalTier\(""").findAll(useCaseSrc).count()
        assertEquals("档位写入只允许一处（在 ?.let 里）", 1, setTierCount)
    }

    check("W-03 恢复回执必须带上「做了什么、没做什么」") {
        assertTrue("回执要拼上 note()", useCaseSrc.contains("prefNote"))
        assertTrue("note 为空时不许留一个空的分号", useCaseSrc.contains("if (prefNote != null)"))
    }

    check("W-04 导出文案必须说明「哪些属于这台设备，不随包走」") {
        assertTrue("要用统一的那句", useCaseSrc.contains("PreferencePortability.EXCLUDED_NOTE"))
        assertTrue("要带背景图", "背景图" in PreferencePortability.EXCLUDED_NOTE)
        assertTrue("要带 SSH", "SSH" in PreferencePortability.EXCLUDED_NOTE)
        assertTrue("要带 API Key", "API Key" in PreferencePortability.EXCLUDED_NOTE)
    }

    check("W-06 恢复后要重读设置页的开关（不然同屏还是旧值）") {
        // 四项偏好在 SettingsFacade 里是启动时读一次的 StateFlow。恢复写的是 ConfigStore，
        // 不重读就会出现「回执说带了 3 项、同一屏的开关还是旧的」——而用户正是拿这屏判断成败。
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        val facade = File("app/src/main/java/com/beichen/polaris/ui/SettingsFacade.kt").readText()
        val body = vm.substringAfter("private fun onBackupRestored").substringBefore("private fun reloadPrompts")
        assertTrue("必须在 onBackupRestored 里调", body.contains("settingsFacade.reloadPreferences()"))
        assertTrue("方法要真的从盘重读", facade.contains("_planMode.value = configStore.isPlanModeEnabled()"))
        assertTrue("档位重读要归一", facade.contains("_approvalTier.value = ApprovalTier.normalize(configStore.approvalTier())"))
    }

    check("W-05 恢复发生在 UI 重载之前（与坑图、提示词同一段）") {
        // 不钉顺序的工具会「恢复完界面还是旧的」，看起来像没恢复成功。
        val restoredAt = useCaseSrc.indexOf("onRestored(prompts.list())")
        val prefAt = useCaseSrc.indexOf("PreferencePortability.resume(")
        assertTrue("两处都得在", restoredAt > 0 && prefAt > 0)
        assertTrue("偏好要先落，再通知 UI 重载", prefAt < restoredAt)
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
