package com.beichen.polaris.core.agent

import com.beichen.polaris.core.agent.journal.RunScope

/**
 * §11.17.5：自动起草技能的「触发采集器」——一个挂在回合事件上的 [TurnObserver]。
 *
 * ## 它从回合时间线里捡什么
 *
 * 只捡三样，全部来自已有事件（不新增协议字段、不碰 `RealAgentLoop`）：
 *
 * 1. **被手机接受的动作**（[SkillDraft.abstractStep] 非空、`!isError`、主执行线）——
 *    数够 [SkillDraft.MIN_ACCEPTED_STEPS] 步才算；只收集抽象模板，**参数值在这里根本
 *    看不到**（事件只带截断摘要，本层也不读它）。
 * 2. **这一回合是不是照着已有技能办的**：出现成功的 `use_skill` 就记一笔，不再起草
 *    （照技能办成再生成技能会无限自我繁殖）。
 * 3. **有没有被拒过确认**：`approval_denied` 出现就记一笔，不再起草（用户拒绝过，
 *    那半截路径不是「办成了的做法」）。
 *
 * ## 为什么只在主执行线（[RunScope.MAIN]）计数
 *
 * 技能脚本、子代理的调用带自己的 scope；把它们算进主线的动作清单，会把「脚本内部的
 * 几十次 http」当成用户走的步骤。只认主线，清单才对应「这次任务实际怎么走的」。
 *
 * ## 目标原话从哪来
 *
 * 回合事件**故意不带用户原文**（载荷纪律：事件会进日志）。所以由发送入口在发之前
 * 调一次 [noteGoal] 把这一刻的原话递进来，回合开始时被取走（[pendingGoal] 只留最新一句）。
 * `regenerate` 同样递一次（它重做上一轮，目标原话就是上一条用户消息）。
 *
 * 线程语义：所有入口同一把 `lock`（事件在后台协程、noteGoal 在主线程）。
 * 零 Android 依赖；测试可直接喂事件、替换 [clock]。
 */
object SkillDraftCollector : TurnObserver {

    /** 所有入口同锁（事件在后台协程、noteGoal 在主线程）。 */
    private val lock = Any()

    /** 当前时间源（草稿的创建 / 过期时刻由它算；测试替换成固定钟）。 */
    internal var clock: () -> Long = System::currentTimeMillis

    /** 已递进来、还没被下一个回合取走的目标原话。 */
    private var pendingGoal: String = ""

    /** 与 [pendingGoal] 同一次递进来的前台包名（空 = 不知道）。 */
    private var pendingPkg: String = ""

    /** 正在采集的回合 id（空 = 还没开始收）。 */
    private var turnId: String = ""

    /** 本回合取到的目标原话。 */
    private var goal: String = ""

    /** 本回合目标所在的前台包名（空 = 不知道；认领与修订版按它过滤 / 归属）。 */
    private var goalApp: String = ""

    /** 本回合已经收集到的抽象动作（封顶 24 条在 [SkillDraftBox.offer] 里做，这里照单全收）。 */
    private val steps = ArrayList<String>()

    private var followedSkill: Boolean = false

    private var denied: Boolean = false

    /**
     * 发送前记下这一刻的目标原话与前台包名（只留最新一句；回合开始时被取走）。
     *
     * 为什么不把包名作为参数一路传进 `RealAgentLoop`：事件是排障材料、载荷越少越好，
     * 且它和 `noteGoal` 是同一刻的事实，由发送入口一次递进来最不容易错位。
     */
    fun noteGoal(text: String, appPkg: String = "") = synchronized(lock) {
        pendingGoal = text
        pendingPkg = SkillDraft.cleanPkg(appPkg)
    }

    /**
     * 本轮目标原话的当前读法（给 [SkillPrompt.active] 的相关性排序当查询用）。
     *
     * 系统提示在本回合 `TurnStarted` **之前**拼装：那一刻 [pendingGoal] 已由 `noteGoal` 递进来、
     * 还没被 [begin] 取走；进了回合之后 / 回合结束后 [pendingGoal] 为空，用 [goal]。都空 = 不知道。
     */
    fun briefGoal(): String = synchronized(lock) { pendingGoal.ifBlank { goal } }

    /**
     * 清场（测试 / `AppGraph.resetAll`）：在途回合、已递未取的目标、计数全清。
     *
     * 只清内存；不碰磁盘——采集器只在回合事件上记账，`AppGraph` 的 reset 用例靠它
     * 把上一个用例的在途状态清干净。
     */
    fun reset() = synchronized(lock) {
        pendingGoal = ""
        pendingPkg = ""
        turnId = ""
        goal = ""
        goalApp = ""
        steps.clear()
        followedSkill = false
        denied = false
    }

    /**
     * 回合事件入口。只认主线（[RunScope.MAIN]）的 `TurnStarted` / `ToolCallEnded` /
     * `TurnEnded`；其余事件（请求、收口、子作用域）一律不看。
     */
    override fun onEvent(event: TurnEvent): Unit = synchronized(lock) {
        if (event.scope != RunScope.MAIN) return
        when (event) {
            is TurnEvent.TurnStarted -> begin(event.turnId)
            is TurnEvent.ToolCallEnded -> onToolEnded(event)
            is TurnEvent.TurnEnded -> finish(event)
            else -> Unit
        }
    }

    private fun begin(id: String) {
        turnId = id
        goal = pendingGoal
        goalApp = pendingPkg
        pendingGoal = ""
        pendingPkg = ""
        steps.clear()
        followedSkill = false
        denied = false
    }

    private fun onToolEnded(e: TurnEvent.ToolCallEnded) {
        if (e.turnId != turnId) return
        if (e.isError) {
            if (e.code == SkillDraft.DENIED_CODE) denied = true
            return
        }
        if (e.tool == SkillDraft.SKILL_TOOL) {
            followedSkill = true
            return
        }
        val step = SkillDraft.abstractStep(e.tool) ?: return
        steps.add(step)
    }

    private fun finish(e: TurnEvent.TurnEnded) {
        if (e.turnId != turnId) return
        // 第二格：目标命中一条活跃做法（试用中 / 常用）→ 这一回合就是「照着它办」：
        // 记一次可评价的使用（办成 / 不灵 / 不评价见 SkillPrompt.outcome），并且不再起草
        // 新草稿——否则同一条做法会自己繁殖出一张孪生草稿。
        val matched = SkillPrompt.match(SkillDraftBox.snapshot(), goal, goalApp)
        if (matched != null) {
            followedSkill = true
            val ok = SkillPrompt.outcome(e.status)
            if (ok != null) SkillDraftBox.recordUse(matched.id, ok)
            // 第五格（用中修正）：办成了但这次实际走的步骤跟技能里存的不一样（App 改版 /
            // 绕了更好的路）→ 起草一张修订版待收下；用户收下才换掉原技能的步骤。
            if (ok == true) {
                SkillPrompt.revisionSteps(matched, steps.toList())?.let { revised ->
                    SkillDraftBox.offerRevision(matched.id, revised, clock(), goalApp)
                }
            }
        }
        if (SkillDraft.shouldDraft(e.status, steps.size, followedSkill, denied) &&
            SkillDraft.usableGoal(goal)
        ) {
            val title = SkillDraft.titleOf(goal)
            if (title != null) {
                SkillDraftBox.offer(title, goal, steps.toList(), clock(), goalApp)
            }
        }
        turnId = ""
        goal = ""
        goalApp = ""
        steps.clear()
        followedSkill = false
        denied = false
    }
}
