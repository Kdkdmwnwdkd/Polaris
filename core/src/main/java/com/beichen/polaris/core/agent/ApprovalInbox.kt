package com.beichen.polaris.core.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 审批待办箱（总表 §11.17.8 (2)）：把「错过的确认」从一条日志变成一列能处理的待办。
 *
 * ## 补的是什么
 *
 * Coomi 的工单看板把审批从「弹窗」变成「待办列表」。我们抽的是那半件不绑多角色的事：
 * 审批卡 30 秒没人回应时，此前只有两条痕迹——日志里一行、`NotDone` 里一条只读记录
 * （「上次这里没人回应」）。用户回来后**不知道刚才问了什么、也没法让它再做**，
 * 只能自己重新说一遍。这里把每一次「无人回应」落成一张待办：
 *
 * | 待办上的选择 | 发生什么 |
 * |---|---|
 * | 让它重试（[Action.ALLOW]） | 回到原对话发一句「刚才那条确认我同意了…请重新执行」，模型重走一遍——**仍会再弹确认卡** |
 * | 不用了（[Action.DENY]） | 只把这一条收口；不写白名单、不记「以后别问」 |
 *
 * ## 五条口径（写歪了都会变成事故）
 *
 * 1. **10 分钟过期**（[TTL_MS]）：一小时前的确认现在点「允许」，金额、页面、上下文全变了；
 *    过期就是过期，不可补批（区别于「弹窗 30 秒」——那时用户只是没看手机，不是离开了一小时）。
 * 2. **只能允许一次 / 拒绝，不能学「以后别问」**：审批记忆必须当场作（`ApprovalScope` 的
 *    白名单来自用户看到那张卡时的判断）；从过期待办里追认一条长期豁免，等于替用户同意
 *    他当时没看到的东西。
 * 3. **同一件事重复没人理只留一条**：`toolName + 摘要` 完全相同且仍待处理时合并，
 *    `repeats + 1`、时限从最近一次重新算（否则第三次没人理反而比第一次先过期）。
 * 4. **两个上限**：同时最多 [MAX_OPEN] 条待办（满了先让最老的过期），已处理的只留最近
 *    [MAX_DONE] 条——待办箱自己不能变成内存泄漏（同 MemoryGuard 的纪律）。
 * 5. **只在内存里**：不落盘、不进备份；进程被杀就没了（待办绑着当时的对话与界面状态，
 *    重启后补做只会对着另一屏点下去）。
 *
 * 线程语义：执行器在审批挂起处调用（后台协程），界面在页面上读；所有读写同锁。
 */
object ApprovalInbox {

    /** 待办时限：10 分钟。过了就不能再补批。 */
    const val TTL_MS: Long = 10 * 60_000L

    /** 同时最多待办条数：满了先进一条就让最老的过期。 */
    const val MAX_OPEN: Int = 20

    /** 已处理的只留最近这么多条（按处理先后丢最老的）。 */
    const val MAX_DONE: Int = 20

    /** 摘要上限（字符）：卡片正文可能带多行提示，进待办只留能认出是哪件事的部分。 */
    const val MAX_SUMMARY: Int = 300

    /** 一条待办的状态。 */
    enum class Status(val label: String) {
        PENDING("待处理"),
        ALLOWED("已允许"),
        DENIED("已拒绝"),
        EXPIRED("已过期")
    }

    /** 用户对待办能做的两个决定。刻意没有「以后都不问」。 */
    enum class Action(val label: String) {
        ALLOW("让它重试"),
        DENY("不用了")
    }

    /**
     * 一张待办。
     *
     * @param id 自增序号（只在本次进程内唯一；界面回调按它定位）
     * @param toolName 工具名（`ui_tap`、`shell_run`…）
     * @param summary 卡片上给用户看的那段正文（去换行、截到 [MAX_SUMMARY]）
     * @param conversationId 当时所在的对话（空 = 未知；重试时回到它）
     * @param createdAtMs 第一次无人回应的时刻
     * @param expiresAtMs 过期时刻；`now >= expiresAtMs` 即过期
     * @param repeats 同一件事累计无人回应的次数（首次为 1）
     * @param status 当前状态
     * @param decidedAtMs 用户裁决的时刻（未裁决为 0）
     */
    data class Ticket(
        val id: Long,
        val toolName: String,
        val summary: String,
        val conversationId: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val repeats: Int = 1,
        val status: Status = Status.PENDING,
        val decidedAtMs: Long = 0L
    )

    /** [take] 的五种结果：两种是刚裁决成功，三种是「没批成」的不同原因。 */
    sealed interface Take {
        /** 刚点了「让它重试」。 */
        data class Allowed(val ticket: Ticket) : Take

        /** 刚点了「不用了」。 */
        data class Denied(val ticket: Ticket) : Take

        /** 已经过期（含本次扫描刚把它置为过期的）。 */
        data class Expired(val ticket: Ticket) : Take

        /** 之前已经裁决过（不能改判）。 */
        data class AlreadyDecided(val ticket: Ticket) : Take

        /** 根本没有这个 id（重启过、已被淘汰）。 */
        data object Missing : Take
    }

    private val lock = Any()

    private var nextId: Long = 1L

    private val items = ArrayList<Ticket>()

    private val _open = MutableStateFlow<List<Ticket>>(emptyList())

    /** 界面观察的待处理列表（按入队先后，先进先出）。每次变动后更新。 */
    val open: StateFlow<List<Ticket>> = _open.asStateFlow()

    /** 把到点的待处理项置为过期；有变化才重发列表。调用方必须持锁。 */
    private fun sweep(nowMs: Long) {
        var changed = false
        for (i in items.indices) {
            val t = items[i]
            if (t.status == Status.PENDING && nowMs >= t.expiresAtMs) {
                items[i] = t.copy(status = Status.EXPIRED)
                changed = true
            }
        }
        if (changed) publish()
    }

    /** 重新生成待处理快照。调用方必须持锁。 */
    private fun publish() {
        _open.value = items.filter { it.status == Status.PENDING }
    }

    /** 只保留最近 [MAX_DONE] 条已处理；待处理一条不动。调用方必须持锁。 */
    private fun trimDone() {
        var done = items.count { it.status != Status.PENDING }
        if (done <= MAX_DONE) return
        val drop = HashSet<Int>()
        for (i in items.indices) {
            if (done <= MAX_DONE) break
            if (items[i].status != Status.PENDING) {
                drop.add(i)
                done--
            }
        }
        val kept = ArrayList<Ticket>(items.size - drop.size)
        for (i in items.indices) {
            if (i !in drop) kept.add(items[i])
        }
        items.clear()
        items.addAll(kept)
    }

    /**
     * 记一次「无人回应」的审批。
     *
     * 同一工具 + 同一摘要仍在待处理：合并为一条，`repeats + 1`，过期时刻从 [nowMs] 重新算；
     * 否则新开一条，必要时让最老的待处理先过期以守住 [MAX_OPEN]。
     */
    fun miss(
        toolName: String,
        summary: String,
        conversationId: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): Ticket = synchronized(lock) {
        sweep(nowMs)
        val clean = summary.trim().replace('\n', ' ').take(MAX_SUMMARY)
        val same = items.firstOrNull {
            it.status == Status.PENDING && it.toolName == toolName && it.summary == clean
        }
        if (same != null) {
            val next = same.copy(repeats = same.repeats + 1, expiresAtMs = nowMs + TTL_MS)
            items[items.indexOf(same)] = next
            publish()
            return next
        }
        if (items.count { it.status == Status.PENDING } >= MAX_OPEN) {
            val oldest = items.firstOrNull { it.status == Status.PENDING }
            if (oldest != null) {
                items[items.indexOf(oldest)] = oldest.copy(status = Status.EXPIRED)
            }
        }
        val t = Ticket(
            id = nextId++,
            toolName = toolName,
            summary = clean,
            conversationId = conversationId,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + TTL_MS
        )
        items.add(t)
        trimDone()
        publish()
        t
    }

    /** 扫一遍过期并返回当前待处理列表（界面每秒调一次就能让到点的自己消失）。 */
    fun refresh(nowMs: Long = System.currentTimeMillis()): List<Ticket> = synchronized(lock) {
        sweep(nowMs)
        _open.value
    }

    /** 当前待处理条数（会先扫过期）。 */
    fun count(nowMs: Long = System.currentTimeMillis()): Int = refresh(nowMs).size

    /**
     * 对一条待办作出裁决。
     *
     * 顺序是「先扫过期，再判状态」：到点的待办即使此刻点下去也只得到 [Take.Expired]。
     * 已裁决过的绝不改判（[Take.AlreadyDecided]）——用户改主意该重说不该篡改记录。
     */
    fun take(
        id: Long,
        action: Action,
        nowMs: Long = System.currentTimeMillis()
    ): Take = synchronized(lock) {
        sweep(nowMs)
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return Take.Missing
        val t = items[idx]
        when (t.status) {
            Status.PENDING -> {
                val decided = t.copy(
                    status = if (action == Action.ALLOW) Status.ALLOWED else Status.DENIED,
                    decidedAtMs = nowMs
                )
                items[idx] = decided
                trimDone()
                publish()
                if (action == Action.ALLOW) Take.Allowed(decided) else Take.Denied(decided)
            }
            Status.EXPIRED -> Take.Expired(t)
            else -> Take.AlreadyDecided(t)
        }
    }

    /**
     * 还剩几秒过期（界面倒计时用）。
     *
     * 向上取整：差 1 毫秒也算「还有 1 秒」，显示「0 秒」会让人以为已经失效；
     * 已经到点（含恰好相等）返回 0。与其余时长文案同一把尺子（整秒向上取整）。
     */
    fun remainingSeconds(ticket: Ticket, nowMs: Long): Int {
        val left = ticket.expiresAtMs - nowMs
        if (left <= 0L) return 0
        return ((left + 999L) / 1_000L).toInt()
    }

    /**
     * 点「让它重试」时发回对话的那句话。
     *
     * 刻意把工具名与摘要带上，且写「请重新执行这一步」而不是「已经执行过了」：
     * 待办只是**补一次同意**，不是替用户完成动作；重试仍走完整审批（还会再问一次）。
     * 摘要为空时只说工具名，不编「刚才那个操作」（用户也不知道是哪个）。
     */
    fun retryMessage(ticket: Ticket): String {
        val what = if (ticket.summary.isBlank()) {
            ticket.toolName
        } else {
            "${ticket.toolName}：${ticket.summary.take(120)}"
        }
        return "刚才那条确认我同意了（$what）。请重新执行这一步。"
    }

    /**
     * 清空状态（AppGraph 的测试清场入口）。
     *
     * 清空后 id 从 1 重新开始：harness 依赖「同一个用例跑两遍看到一样的 id」，
     * 而生产没人调它——进程重启本来就是全新的内存表。
     */
    fun reset() {
        synchronized(lock) {
            items.clear()
            nextId = 1L
            _open.value = emptyList()
        }
    }
}
