package com.beichen.polaris.core.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * §11.17.5：技能草稿箱——人工关卡、试用期、自动退役一台状态机。
 *
 * ## 为什么记「做法」和记「事实」不是一套机制
 *
 * 事实会**变质**（换了工作还记着旧公司）——打时间戳、标失效就够。做法会**腐烂**：
 * App 改版了，「我的 → 订单 → 申请退款」这条路第二天就点不到。所以草稿不能收下就生效：
 *
 * ```
 * 起草 → 待收下（人收下 / 不要，30 天过期）→ 试用中 → 办成一次 → 常用
 *                                            ↘ 最近 3 次可评价使用里 2 次不灵 → 已停用 →（用户）恢复 → 重新计数
 * ```
 *
 * ## 四条口径（写歪了都会变成事故）
 *
 * 1. **收下不等于有用**：收下后是「试用中」，只有在其所属场景被实际采用并办成一次才转
 *    「常用」（[recordUse] 的 `success = true`）。没办成不算——它可能根本没跑通。
 * 2. **退役看最近三次、不看总数**：`uses` 只留最近 3 条；3 条里 ≥2 条失败才停用。
 *    **不够 3 条不判**——第一次没成、第二次也没成，那是没试够，不是腐烂。
 *    恢复后 `uses` 清空、重新计数（否则刚恢复下一次又立刻停用）。
 * 3. **满了不收新的**：待收下上限 [SkillDraft.MAX_DRAFTS]=20；满了新来的被拒，**不挤掉
 *    用户还没看过的那 20 张**。挤掉等于替用户做了「哪张更值得看」的决定。
 * 4. **落盘跨进程**：接了 [SkillDraftStore] 之后，每次变动整表写盘（过期待收下不单独写，
 *    读回时同一条件会丢），重启后 [attach] 认回来
 *    （过期的待收下、坏记录不复活）；没接（单测 / harness）就只在内存。写盘失败只丢这一笔，
 *    不影响内存态；[reset] 只清内存并断开落盘，不删文件。
 * 5. **总量封顶**：待收下最多 [SkillDraft.MAX_DRAFTS]=20；试用 / 常用 / 已停用会随日子累积，
 *    总量封顶 [SkillDraft.MAX_KEPT]=80（超了先丢最旧的已停用，仍超再丢最旧的，见 [capTotal]）。
 * 6. **合并只认「步骤逐条相同」**：同一步骤序列的两张（同件事换了说法、或重新起草过）才是
 *    同一个做法，留先起草那张（id 小）的标题与目标；`uses` 按（旧 → 新）拼接只留最近 3 条、
 *    `everSucceeded` 取或；两张都是待收下 → 仍待收下、过期取更晚那张；否则按同一退役口径
 *    重算（3 条里 2 败 → 已停用，曾办成 → 常用，否则试用中）。**步骤不同绝不合并**——
 *    把两件不同的事并成一件，比留两张重复更坏。
 * 7. **删除是永久的**：任何状态都能删（待收下的「不要」只是它的入口之一；试用 / 常用 /
 *    已停用删了就不再回来、也不再进提示）；合并与删除都立即整表写盘。
 * 8. **用中修正走同一道人工关**：命中技能、办成、但这次实际走的抽象步骤与技能步骤不同 →
 *    起草一张「修订版」待收下（同标题 / 同目标，`revisionOf` 指向原技能）。**收下才换**：
 *    收下修订版时只把原技能的 `steps` 换掉，原 id / 使用记录 / 状态 / 曾办成过全部保留——
 *    置信度不该因为改了一步就清零；用户不要就保持原样。同一原技能的待收下修订版只有一张，
 *    再次观察到不同步骤时原地更新步骤与过期时刻（不叠卡）。
 * 9. **App 维度**：草稿记一个 `appPkg`（起草时前台包名，拿不到就是空串 = 通用）。标题去重
 *    只在同一个 App 内判——同一句话在 A App 与 B App 是两套不同的做法，不能互相挤掉。
 * 10. **改一改只改待收下**：[revise] 只换待收下草稿的标题与步骤（模型润色的结果，用户点
 *    「用这一版」才进来），其它字段与 30 天过期时刻都不动；试用 / 常用 / 已停用不许在这里改
 *    （它们要变步骤只能等用中修正起草修订版，仍过人工关卡）。
 *
 * 线程语义：执行器在回合收尾的协程里调用（采集器），界面在同一进程里读；所有读写同锁。
 */
object SkillDraftBox {

    /** 一张草稿的状态。 */
    enum class Status(val label: String) {
        /** 待收下：对话里递出来一张卡，等用户「收下 / 不要」。 */
        PENDING("待收下"),

        /** 试用中：用户收下了，还没在所属场景里办成过一次。 */
        TRIAL("试用中"),

        /** 常用：收下之后真的办成过一次。 */
        COMMON("常用"),

        /** 已停用：最近三次可评价使用里两次不灵（自动退役），等用户决定要不要恢复。 */
        RETIRED("已停用")
    }

    /**
     * 一张技能草稿。
     *
     * @param id 自增序号（attach 时从盘上最大 id 之后继续；界面按它定位）
     * @param title 标题（目标原话打码后截 [SkillDraft.TITLE_MAX] 字）
     * @param goal 目标原话（打码后截 [SkillDraft.GOAL_MAX] 字）
     * @param steps 抽象动作清单（不含参数值、坐标、屏幕文字；见 [SkillDraft.abstractStep]）
     * @param createdAtMs 起草时刻
     * @param expiresAtMs 过期时刻（仅对待收下有效）；`now >= expiresAtMs` 即过期
     * @param status 当前状态
     * @param uses 最近三次可评价使用（true 办成 / false 不灵），只留最近 3 条
     * @param everSucceeded 是否曾办成过（决定恢复时回到试用中还是常用）
     * @param appPkg 起草时前台 App 的包名（空串 = 不知道 / 通用；见 [SkillDraft.cleanPkg]）
     * @param revisionOf 待收下的修订版指向的原技能 id（0 = 不是修订版）
     */
    data class Draft(
        val id: Long,
        val title: String,
        val goal: String,
        val steps: List<String>,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val status: Status = Status.PENDING,
        val uses: List<Boolean> = emptyList(),
        val everSucceeded: Boolean = false,
        val appPkg: String = "",
        val revisionOf: Long = 0L
    ) {
        /** 最近窗口里失败了几次（用于卡片文案与退役判定同源）。 */
        val failures: Int get() = uses.count { !it }
    }

    /** [offer] 的四种结果：新收下了 / 已有同名 / 待收下满了 / 内容不合格。 */
    sealed interface Offer {
        /** 新起草出来一张待收下的草稿。 */
        data class Added(val draft: Draft) : Offer

        /** 同一标题的（未停用）草稿已经在了——不重复起一张。 */
        data class Duplicate(val existing: Draft) : Offer

        /** 待收下已满 [SkillDraft.MAX_DRAFTS]，不收新的。 */
        data object Full : Offer

        /** 标题空 / 步骤空 / 修订没有差异或原技能不可用：不成草稿。 */
        data object Rejected : Offer
    }

    /** [accept] / [dismiss] 的结果。 */
    sealed interface Decide {
        /** 收下了：进入试用中。 */
        data class Accepted(val draft: Draft) : Decide

        /** 用户点了「不要」：这张草稿移出列表（不留墓碑）。 */
        data class Dismissed(val draft: Draft) : Decide

        /** 已经过了 30 天（这次检查时刚发现）：移除并告知过期。 */
        data class Expired(val draft: Draft) : Decide

        /** 不是待收下的状态（已经收过 / 已停用），不能再次裁决。 */
        data class NotPending(val draft: Draft) : Decide

        /** 找不到这个 id（重启过、已过期被清、已不要）。 */
        data object Missing : Decide
    }

    /** [revise]（模型润色 /「改一改」用这一版）的结果：六种结果分开说，不假装改过。 */
    sealed interface Revise {
        /** 已改：只换了标题与步骤，其它字段不变。 */
        data class Revised(val draft: Draft) : Revise

        /** 清理后的标题与步骤和现在完全一致：没有改动，不写盘。 */
        data class Unchanged(val draft: Draft) : Revise

        /** 到点时刚发现已过期：移除并告知。 */
        data class Expired(val draft: Draft) : Revise

        /** 不是待收下（已收下 / 已停用）：活跃做法不能在这里改，走「用中修正」。 */
        data class NotPending(val draft: Draft) : Revise

        /** 标题或步骤空 / 清理后为空：不成。 */
        data object Invalid : Revise

        /** 找不到这个 id。 */
        data object Missing : Revise
    }

    /** [merge] 的结果：合并成一张 / 步骤不同不能合并 / 同一个 id / 找不到。 */
    sealed interface Merge {
        /** 合并成功：保留 [kept]（id 较小那张的位置、标题与目标），[dropped] 被移出列表。 */
        data class Merged(val kept: Draft, val dropped: Draft) : Merge

        /** 步骤不一样——不是同一个做法，不能合并（两张都原样留着）。 */
        data class NotSame(val a: Draft, val b: Draft) : Merge

        /** 同一个 id，没什么可合并的。 */
        data object Same : Merge

        /** 找不到其中一张（已删 / 已过期被清）。 */
        data object Missing : Merge
    }

    private val lock = Any()

    private var nextId: Long = 1L

    private val items = ArrayList<Draft>()

    /** 落盘出口；null = 只在内存（单测 / harness / 还没接线的进程）。 */
    private var store: SkillDraftStore? = null

    private val _drafts = MutableStateFlow<List<Draft>>(emptyList())

    /** 界面观察的草稿列表（含试用中 / 常用 / 已停用；待收下到期由 [sweep] 移除）。 */
    val drafts: StateFlow<List<Draft>> = _drafts.asStateFlow()

    /** 列表有变动才重发（避免每次读都触发重组）。调用方必须持锁。 */
    private fun publish() {
        _drafts.value = items.toList()
    }

    /**
     * 接到磁盘：读盘并替换内存表，返回认回的张数（过期待收下 / 坏记录已被
     * [SkillDraftStore.load] 丢掉）。
     *
     * 同一个 store 实例重复调幂等（不重新读盘）；换成另一个实例（新 ViewModel 指同一个
     * 文件）则读盘替换——每次变动都是同步整表写盘，盘上就是最新的，内存里没有未落盘的。
     * `nextId` 取「盘上最大 id + 1」与现有 nextId 的较大者，不会退回去撞旧 id。
     */
    fun attach(store: SkillDraftStore, nowMs: Long): Int = synchronized(lock) {
        if (this.store === store) return items.size
        val loaded = store.load(nowMs)
        items.clear()
        items.addAll(loaded)
        nextId = maxOf(nextId, (loaded.maxOfOrNull { it.id } ?: 0L) + 1)
        this.store = store
        publish()
        items.size
    }

    /** 有变动就整表写盘；没接盘 / 写失败都不影响内存态。调用方必须持锁。 */
    private fun saveLocked() {
        val s = store ?: return
        s.save(items.toList())
    }

    /**
     * 总条数封顶：超 [SkillDraft.MAX_KEPT]=80 时先丢最旧的已停用（已证明会腐烂、只等用户
     * 恢复，价值最低），仍超再丢最旧的那几张。返回按 id 升序的列表；没超返回原样。
     * 每次新起草之后与读盘时共用这一条（同一口径，不各写一套）。
     */
    fun capTotal(drafts: List<Draft>): List<Draft> {
        if (drafts.size <= SkillDraft.MAX_KEPT) return drafts
        val keep = drafts.toMutableList()
        for (d in drafts.filter { it.status == Status.RETIRED }.sortedBy { it.id }) {
            if (keep.size <= SkillDraft.MAX_KEPT) break
            keep.remove(d)
        }
        if (keep.size > SkillDraft.MAX_KEPT) {
            val drop = keep.sortedBy { it.id }.take(keep.size - SkillDraft.MAX_KEPT).toSet()
            keep.removeAll(drop)
        }
        return keep.sortedBy { it.id }
    }

    /** 把过期的待收下草稿移除；返回移除了几条。调用方必须持锁。 */
    private fun sweepLocked(nowMs: Long): Int {
        val before = items.size
        items.removeAll { it.status == Status.PENDING && nowMs >= it.expiresAtMs }
        val removed = before - items.size
        if (removed > 0) publish()
        return removed
    }

    /**
     * 起草一张待收下的草稿。
     *
     * 这里**强制**再打一次码（标题、目标、每条步骤都过 [SkillDraft.scrub]）——不靠调用方
     * 自觉：「忘了打码」的表现是原文被存进草稿箱并出现在卡片上，不报错。
     */
    fun offer(
        title: String,
        goal: String,
        steps: List<String>,
        nowMs: Long,
        appPkg: String = ""
    ): Offer = synchronized(lock) {
        val t = SkillDraft.scrub(title, SkillDraft.TITLE_MAX)
        val cleanSteps = steps.map { SkillDraft.scrub(it, SkillDraft.STEP_MAX) }.filter { it.isNotEmpty() }
        val pkg = SkillDraft.cleanPkg(appPkg)
        if (t.isEmpty() || cleanSteps.isEmpty()) return Offer.Rejected
        if (sweepLocked(nowMs) > 0) saveLocked()
        items.firstOrNull { it.status != Status.RETIRED && it.title == t && it.appPkg == pkg }?.let {
            return Offer.Duplicate(it)
        }
        if (items.count { it.status == Status.PENDING } >= SkillDraft.MAX_DRAFTS) return Offer.Full
        val d = Draft(
            id = nextId++,
            title = t,
            goal = SkillDraft.scrub(goal, SkillDraft.GOAL_MAX),
            steps = cleanSteps.take(SkillDraft.MAX_STEPS),
            createdAtMs = nowMs,
            expiresAtMs = nowMs + SkillDraft.TTL_MS,
            appPkg = pkg
        )
        items.add(d)
        val kept = capTotal(items)
        if (kept.size != items.size) {
            items.clear()
            items.addAll(kept)
        }
        publish()
        saveLocked()
        Offer.Added(d)
    }

    /**
     * 用中修正：为一张活跃技能（试用中 / 常用）起草「修订版」待收下（口径见类注释第 8 条）。
     *
     * 返回 [Offer.Rejected]：原技能不存在 / 不是活跃状态 / 新步骤为空 / 与当前步骤完全相同
     * （没有差异就不打扰用户）。同一原技能已有待收下的修订版时：步骤一样返回
     * [Offer.Duplicate]；步骤又变了则**原地更新**那张的步骤与过期时刻再返回 [Offer.Added]
     * ——同一原技能只挂一张修订卡，不叠一摞。待收下满 20 张返回 [Offer.Full]。
     */
    fun offerRevision(
        replacesId: Long,
        steps: List<String>,
        nowMs: Long,
        appPkg: String = ""
    ): Offer = synchronized(lock) {
        val cleanSteps = steps.map { SkillDraft.scrub(it, SkillDraft.STEP_MAX) }
            .filter { it.isNotEmpty() }
            .take(SkillDraft.MAX_STEPS)
        if (cleanSteps.isEmpty()) return Offer.Rejected
        val old = items.firstOrNull { it.id == replacesId } ?: return Offer.Rejected
        if (old.status != Status.TRIAL && old.status != Status.COMMON) return Offer.Rejected
        if (cleanSteps == old.steps) return Offer.Rejected
        if (sweepLocked(nowMs) > 0) saveLocked()
        val existingIdx = items.indexOfFirst {
            it.revisionOf == replacesId && it.status == Status.PENDING
        }
        if (existingIdx >= 0) {
            val existing = items[existingIdx]
            if (existing.steps == cleanSteps) return Offer.Duplicate(existing)
            val updated = existing.copy(
                title = old.title,
                goal = old.goal,
                steps = cleanSteps,
                createdAtMs = nowMs,
                expiresAtMs = nowMs + SkillDraft.TTL_MS,
                appPkg = old.appPkg.ifEmpty { SkillDraft.cleanPkg(appPkg) }
            )
            items[existingIdx] = updated
            publish()
            saveLocked()
            return Offer.Added(updated)
        }
        if (items.count { it.status == Status.PENDING } >= SkillDraft.MAX_DRAFTS) return Offer.Full
        val d = Draft(
            id = nextId++,
            title = old.title,
            goal = old.goal,
            steps = cleanSteps,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + SkillDraft.TTL_MS,
            appPkg = old.appPkg.ifEmpty { SkillDraft.cleanPkg(appPkg) },
            revisionOf = replacesId
        )
        items.add(d)
        val kept = capTotal(items)
        if (kept.size != items.size) {
            items.clear()
            items.addAll(kept)
        }
        publish()
        saveLocked()
        Offer.Added(d)
    }

    /** 收下：待收下 → 试用中。过期 / 非待收下 / 不存在分别说清。 */
    fun accept(id: Long, nowMs: Long): Decide = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return Decide.Missing
        val d = items[i]
        if (d.status != Status.PENDING) return Decide.NotPending(d)
        if (nowMs >= d.expiresAtMs) {
            items.removeAt(i)
            publish()
            saveLocked()
            return Decide.Expired(d)
        }
        // 用中修正（类注释第 8 条）：收下修订版 = 把原技能的标题与步骤换掉，原 id / 记录 / 状态留着
        // （标题也换：修订版卡可能被「改一改」改过标题，用户点「用这一版」+「收下」就是认可它）。
        // 原技能已经不在（被删 / 被并掉）时，修订版自己直接进试用中，不再挂着已不存在的指针。
        if (d.revisionOf > 0L) {
            val oldIdx = items.indexOfFirst { it.id == d.revisionOf && it.id != d.id }
            if (oldIdx >= 0) {
                val updated = items[oldIdx].copy(title = d.title, steps = d.steps)
                items[oldIdx] = updated
                items.removeAt(i)
                publish()
                saveLocked()
                return Decide.Accepted(updated)
            }
            val promoted = d.copy(status = Status.TRIAL, revisionOf = 0L)
            items[i] = promoted
            publish()
            saveLocked()
            return Decide.Accepted(promoted)
        }
        val u = d.copy(status = Status.TRIAL)
        items[i] = u
        publish()
        saveLocked()
        Decide.Accepted(u)
    }

    /** 不要：这张待收下的草稿移出列表（不留墓碑；同标题之后仍可重新起草）。 */
    fun dismiss(id: Long, nowMs: Long): Decide = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return Decide.Missing
        val d = items[i]
        if (d.status != Status.PENDING) return Decide.NotPending(d)
        items.removeAt(i)
        if (nowMs >= d.expiresAtMs) {
            publish()
            saveLocked()
            return Decide.Expired(d)
        }
        publish()
        saveLocked()
        Decide.Dismissed(d)
    }

    /**
     * 改一改（§11.17.5 第七格）：只换一张**待收下**草稿的标题与步骤。
     *
     * 入口是界面上的「用这一版」（模型润色的提案得用户点了才进来），所以这里不关心模型；
     * 校验与 [offer] 同一口径：标题 / 步骤先 [SkillDraft.scrub]，去空、去重、步骤封顶
     * [SkillDraft.MAX_STEPS]。**其它字段全不动**：id、目标、起草时刻、过期时刻（30 天窗口
     * 不因改字续期）、状态（仍是待收下）、使用记录、App 归属、修订指针。
     *
     * 为什么只许改待收下：试用 / 常用已经进了系统提示、在真实使用里算账；在那里直接改步骤
     * 等于绕过人工关卡与「用中修正」的修订版流程。它们要变步骤只能等用中修正起草修订版。
     */
    fun revise(id: Long, title: String, steps: List<String>, nowMs: Long): Revise = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return Revise.Missing
        val d = items[i]
        if (d.status != Status.PENDING) return Revise.NotPending(d)
        val cleanTitle = SkillDraft.scrub(title, SkillDraft.TITLE_MAX)
        val cleanSteps = steps.map { SkillDraft.scrub(it, SkillDraft.STEP_MAX) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(SkillDraft.MAX_STEPS)
        if (cleanTitle.isEmpty() || cleanSteps.isEmpty()) return Revise.Invalid
        if (nowMs >= d.expiresAtMs) {
            items.removeAt(i)
            publish()
            saveLocked()
            return Revise.Expired(d)
        }
        if (d.title == cleanTitle && d.steps == cleanSteps) return Revise.Unchanged(d)
        val u = d.copy(title = cleanTitle, steps = cleanSteps)
        items[i] = u
        publish()
        saveLocked()
        Revise.Revised(u)
    }

    /**
     * 记一次可评价的使用（收下之后的试用 / 常用才记）。
     *
     * 口径见类注释：只留最近 3 条；试用中办成一次 → 常用；3 条里 ≥2 条失败 → 停用。
     * 待收下的（还没收）、已停用的（要用户恢复）不记，返回 null。
     */
    fun recordUse(id: Long, success: Boolean): Draft? = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return null
        val d = items[i]
        if (d.status != Status.TRIAL && d.status != Status.COMMON) return null
        val uses = (d.uses + success).takeLast(3)
        val evolved = d.copy(
            uses = uses,
            everSucceeded = d.everSucceeded || success,
            status = when {
                uses.size >= 3 && uses.count { !it } >= 2 -> Status.RETIRED
                success -> Status.COMMON
                else -> d.status
            }
        )
        items[i] = evolved
        publish()
        saveLocked()
        evolved
    }

    /**
     * 恢复一张已停用的草稿：`uses` 清空重新计数；曾办成过的回「常用」，没办成过的回「试用中」。
     * 不是已停用的返回 null（不需要 / 不能恢复）。
     */
    fun restore(id: Long): Draft? = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return null
        val d = items[i]
        if (d.status != Status.RETIRED) return null
        val back = d.copy(
            status = if (d.everSucceeded) Status.COMMON else Status.TRIAL,
            uses = emptyList()
        )
        items[i] = back
        publish()
        saveLocked()
        back
    }

    /**
     * 合并两张**步骤逐条相同**的草稿：保留 id 较小（先起草）那张的位置、标题与目标，
     * 把被并那张的使用记录与「曾办成过」并过来，被并那张移出列表。
     *
     * 步骤不同返回 [Merge.NotSame]（两张都不动）——「退款」与「付款」前几步可能长得一样，
     * 绝不能按相似度合并。合并后状态按同一退役口径重算（见类注释第 6 条）。
     */
    fun merge(aId: Long, bId: Long): Merge = synchronized(lock) {
        val a = items.firstOrNull { it.id == aId } ?: return Merge.Missing
        val b = items.firstOrNull { it.id == bId } ?: return Merge.Missing
        if (a.id == b.id) return Merge.Same
        if (a.steps != b.steps) return Merge.NotSame(a, b)
        val old = if (a.id < b.id) a else b
        val new = if (a.id < b.id) b else a
        val merged = combine(old, new)
        val i = items.indexOfFirst { it.id == old.id }
        items[i] = merged
        items.removeAll { it.id == new.id }
        publish()
        saveLocked()
        Merge.Merged(merged, new)
    }

    /**
     * 合并的纯计算：使用记录按（旧 → 新）拼接留最近 3 条、「曾办成过」取或、时间取并集；
     * 状态：两张都是待收下 → 仍待收下；否则 3 条里 2 败 → 已停用，曾办成 → 常用，否则试用中。
     */
    private fun combine(old: Draft, new: Draft): Draft {
        val uses = (old.uses + new.uses).takeLast(3)
        val ever = old.everSucceeded || new.everSucceeded
        val status = when {
            old.status == Status.PENDING && new.status == Status.PENDING -> Status.PENDING
            uses.size >= 3 && uses.count { !it } >= 2 -> Status.RETIRED
            ever -> Status.COMMON
            else -> Status.TRIAL
        }
        return old.copy(
            createdAtMs = minOf(old.createdAtMs, new.createdAtMs),
            expiresAtMs = maxOf(old.expiresAtMs, new.expiresAtMs),
            status = status,
            uses = uses,
            everSucceeded = ever
        )
    }

    private fun duplicateGroupsLocked(): List<List<Draft>> =
        items.groupBy { it.steps }
            .values
            .filter { it.size > 1 }
            .map { it.sortedBy { d -> d.id } }
            .sortedBy { it.first().id }

    /** 当前可合并的重复组：步骤逐条完全相同的草稿，组内按 id 升序、组间按组首 id 升序。 */
    fun duplicateGroups(): List<List<Draft>> = synchronized(lock) { duplicateGroupsLocked() }

    /**
     * 把所有重复组各合并成一张（每组保留最早起草的那张），先扫掉过期的待收下；
     * 返回减少的张数。没有重复返回 0（不写盘）。
     */
    fun mergeDuplicates(nowMs: Long): Int = synchronized(lock) {
        sweepLocked(nowMs)
        var dropped = 0
        for (group in duplicateGroupsLocked()) {
            val keep = group.first()
            for (d in group.drop(1)) {
                if (merge(keep.id, d.id) is Merge.Merged) dropped++
            }
        }
        dropped
    }

    /**
     * 永久删除一张草稿（任何状态都能删）：待收下等同「不要」，试用 / 常用 / 已停用删了
     * 不再回来、也不再进提示。找不到返回 false。
     */
    fun delete(id: Long): Boolean = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return false
        items.removeAt(i)
        publish()
        saveLocked()
        true
    }

    /**
     * 扫一遍：把过期的待收下移除；返回移除了几条。界面每次进入 / 定时调一次。
     *
     * 这里**不单独写盘**：读回时 [SkillDraftStore.load] 用同一条件丢过期的待收下，下一次
     * 任何变动又会整表写回——为一笔反正读不回来的清除多写一次盘没有意义。
     */
    fun sweep(nowMs: Long): Int = synchronized(lock) { sweepLocked(nowMs) }

    /** 当前全部草稿的只读快照（按起草先后）。 */
    fun snapshot(): List<Draft> = synchronized(lock) { items.toList() }

    /** 按 id 取一张（不存在返回 null）。 */
    fun find(id: Long): Draft? = synchronized(lock) { items.firstOrNull { it.id == id } }

    /**
     * 清场（测试 / `AppGraph.resetAll`）：列表清空、id 回到 1，并**断开落盘**。
     *
     * 只清内存、不碰磁盘文件（重新 [attach] 会把盘上的认回来）——`AppGraph` 的 reset 用例
     * 靠它把上一个用例的草稿与 id 清干净，又不会替用户删数据。
     */
    fun reset() = synchronized(lock) {
        items.clear()
        nextId = 1L
        store = null
        publish()
    }
}
