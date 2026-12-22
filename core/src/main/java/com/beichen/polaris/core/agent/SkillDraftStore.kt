package com.beichen.polaris.core.agent

import com.beichen.polaris.core.io.AtomicJsonFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 落盘的一条技能草稿（§11.17.5 第三格）。与 [SkillDraftBox.Draft] 一一对应，
 * 但字段全是原始类型：读回来时逐条校验、重新打码，不直接相信文件。
 */
@Serializable
data class SkillDraftRecord(
    val id: Long = 0L,
    val title: String = "",
    val goal: String = "",
    val steps: List<String> = emptyList(),
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    /** [SkillDraftBox.Status] 的枚举名（大写）；不认识的状态整条丢弃。 */
    val status: String = "",
    val uses: List<Boolean> = emptyList(),
    val everSucceeded: Boolean = false,
    /** 起草时前台包名（空 = 不知道 / 通用；读回时按 [SkillDraft.cleanPkg] 再校一遍）。 */
    val appPkg: String = "",
    /** 修订版指向的原技能 id（0 = 不是修订版）。 */
    val revisionOf: Long = 0L
)

/** 落盘文件的信封：`version` 对不上就当空表（不拿别家的格式当本版草稿往状态机里塞）。 */
@Serializable
data class SkillDraftFile(
    val version: Int = SkillDraftStore.VERSION,
    val drafts: List<SkillDraftRecord> = emptyList()
)

/**
 * §11.17.5 第三格：技能草稿落盘（跨进程）。
 *
 * ## 为什么必须落盘
 *
 * 前两格把「起草 → 待收下 → 收下 → 试用 → 常用 / 自动停用」和「收下的做法进提示」立起来了，
 * 但草稿只在内存里：进程被杀 / 重启后，待收下的卡没了、试用中的做法也不在提示里了——
 * 「第二十次比第一次更准」跨不过一次重启。收下的草稿是**用户点过头的做法**，丢了等于白收；
 * 已停用的也得留着，否则重启后又像新的一样重新进提示。
 *
 * ## 落盘时守住什么（读回来也守一遍）
 *
 * 1. **坏文件不挡启动**：读不出 / 版本对不上（[VERSION]）/ JSON 坏了 → 当空表，不崩。
 * 2. **坏记录逐条丢**：未知状态、id ≤ 0、标题或步骤为空（打完码仍是空）、重复 id 只留第一条。
 * 3. **过期待收下不复活**：`PENDING` 且 `now >= expiresAtMs` 的直接丢；试用 / 常用 / 已停用
 *    不看过期时刻（那只是「等人点头」的期限）。待收下的 `uses` 也清空（它还没被收下过）。
 * 4. **读回来也打码、写盘前也打码**：文件是普通存储，可能被改或来自旧版本；标题、目标、步骤
 *    进出都过一遍 [SkillDraft.scrub]（双保险，不指望草稿箱里永远干净）。
 * 5. **上限**：`uses` 只留最近 3 条；待收下最多 [SkillDraft.MAX_DRAFTS]=20（多出来的按 id 先后
 *    留早的，与「满了不收新的」同一口径）；总条数走 [SkillDraftBox.capTotal]（≤ [SkillDraft.MAX_KEPT]）。
 * 6. **原子写**：经 [AtomicJsonFile]（tmp → fsync → rename）；写失败吞掉、内存态不受影响——
 *    与 `DoneBook` 同一个取舍：存不下一张草稿，远没有「因为存草稿把对话打挂」严重。
 * 7. **版本 2 兼容版本 1**：第五格加了 `appPkg` / `revisionOf` 两个带默认值的字段。旧文件
 *    照读（app 为空 = 通用、不是修订版），不把用户上一版的草稿当坏文件丢掉；大于本版或
 *    ≤ 0 的版本号仍当空表。`revisionOf` 指向自己或 ≤0 的读回归一成 0，`appPkg` 过
 *    [SkillDraft.cleanPkg]。
 *
 * 本类**不持有草稿状态**（状态只在 [SkillDraftBox] 里）：每次读都是读文件，每次写都是整表写回，
 * 因此两个实例指向同一个文件也不会互相覆盖。
 */
class SkillDraftStore(private val file: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /**
     * 读出能用的草稿（按 id 升序）。
     *
     * @param nowMs 当前时刻：过期的待收下用它判掉
     */
    fun load(nowMs: Long): List<SkillDraftBox.Draft> {
        val parsed = runCatching {
            if (!file.isFile) null else json.decodeFromString<SkillDraftFile>(file.readText())
        }.getOrNull() ?: return emptyList()
        if (parsed.version !in MIN_VERSION..VERSION) return emptyList()

        val seen = HashSet<Long>()
        val valid = ArrayList<SkillDraftBox.Draft>()
        for (r in parsed.drafts) {
            val status = SkillDraftBox.Status.entries.firstOrNull { it.name == r.status } ?: continue
            if (r.id <= 0L) continue
            if (!seen.add(r.id)) continue
            val title = SkillDraft.scrub(r.title, SkillDraft.TITLE_MAX)
            val steps = r.steps
                .map { SkillDraft.scrub(it, SkillDraft.STEP_MAX) }
                .filter { it.isNotEmpty() }
                .take(SkillDraft.MAX_STEPS)
            if (title.isEmpty() || steps.isEmpty()) continue
            if (status == SkillDraftBox.Status.PENDING && nowMs >= r.expiresAtMs) continue
            val pending = status == SkillDraftBox.Status.PENDING
            valid.add(
                SkillDraftBox.Draft(
                    id = r.id,
                    title = title,
                    goal = SkillDraft.scrub(r.goal, SkillDraft.GOAL_MAX),
                    steps = steps,
                    createdAtMs = r.createdAtMs,
                    expiresAtMs = r.expiresAtMs,
                    status = status,
                    uses = if (pending) emptyList() else r.uses.takeLast(3),
                    everSucceeded = if (pending) false else r.everSucceeded,
                    appPkg = SkillDraft.cleanPkg(r.appPkg),
                    revisionOf = if (r.revisionOf > 0L && r.revisionOf != r.id) r.revisionOf else 0L
                )
            )
        }

        // 待收下上限 20：按 id 先后留早的（与「满了不收新的、不挤旧卡」同一口径）
        var pendingLeft = SkillDraft.MAX_DRAFTS
        val bounded = valid.sortedBy { it.id }.filter { d ->
            if (d.status != SkillDraftBox.Status.PENDING) {
                true
            } else {
                val ok = pendingLeft > 0
                if (ok) pendingLeft--
                ok
            }
        }
        return SkillDraftBox.capTotal(bounded)
    }

    /** 整表写回。写前再打一遍码、截到上限；写失败只丢这一次（下次变动会重试）。 */
    fun save(drafts: List<SkillDraftBox.Draft>) {
        val payload = runCatching {
            json.encodeToString(
                SkillDraftFile(
                    version = VERSION,
                    drafts = drafts.map { d ->
                        SkillDraftRecord(
                            id = d.id,
                            title = SkillDraft.scrub(d.title, SkillDraft.TITLE_MAX),
                            goal = SkillDraft.scrub(d.goal, SkillDraft.GOAL_MAX),
                            steps = d.steps
                                .map { SkillDraft.scrub(it, SkillDraft.STEP_MAX) }
                                .filter { it.isNotEmpty() }
                                .take(SkillDraft.MAX_STEPS),
                            createdAtMs = d.createdAtMs,
                            expiresAtMs = d.expiresAtMs,
                            status = d.status.name,
                            uses = d.uses.takeLast(3),
                            everSucceeded = d.everSucceeded,
                            appPkg = SkillDraft.cleanPkg(d.appPkg),
                            revisionOf = if (d.revisionOf > 0L && d.revisionOf != d.id) d.revisionOf else 0L
                        )
                    }
                )
            )
        }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }

    companion object {
        /** 本版文件格式（2：加了 appPkg / revisionOf）。将来改结构就加一。 */
        const val VERSION: Int = 2

        /** 能读的最旧格式（1：无 appPkg / revisionOf，按默认值读）；更老 / 更高都当空表。 */
        const val MIN_VERSION: Int = 1
    }
}
