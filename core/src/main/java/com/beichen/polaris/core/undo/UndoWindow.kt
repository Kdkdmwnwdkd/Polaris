package com.beichen.polaris.core.undo

/**
 * 事后撤的窗口（总表 §11.21.3 的后半）。
 *
 * 这一节前半修的是「撤销真的能撤」
 * （[com.beichen.polaris.core.workspace.FileBackupStore.restoreDetailed]：回滚前留副本、
 * 写回后校验、失败分档说人话）。这里补后半：**不问，直接做，但给一个真的能按的撤销气泡**。
 *
 * 三个口径，都是为了不把「能撤销」做成一句空话：
 *
 * 1. **超时即接受**。窗口一过，[take] 必须返回 [UndoTake.TooLate]，不能「晚一秒也算」。
 *    否则责任不清：用户以为已经认可，代码却还留着一个能改结果的按钮。
 * 2. **撤不回来不许说撤销了**。动作失败时进 [UndoPhase.FAILED]，并把 [needsAsk] 置真，
 *    下一次同类改动退回「事前问」。总表原文是「还原失败就退化成事前问，不能装」——
 *    装的方式就是弹一句「已撤销」，然后文件其实没变。
 * 3. **新动作顶掉旧窗口**。用户点「撤销」时，撤的必须是他刚做的那件事。不做这一步，
 *    旧气泡会安静地活着，按下去撤的是上一件事：不报错，只是撤错了对象。
 *
 * 纯 Kotlin、零 Android、时间由调用方传入——所以「15 秒」这件事能在 JVM 里被断言，
 * 不用等真机、不用等时钟。
 */

/** 一个撤销窗口的五个状态。 */
enum class UndoPhase {
    /** 气泡在，可以撤。 */
    OFFERED,

    /** 撤回来了。 */
    UNDONE,

    /** 超时：视为用户接受，窗口关闭且不可再撤。 */
    EXPIRED,

    /** 用户按了，但没撤回来——这一档必须让用户看见，不能退化成「已撤销」。 */
    FAILED,

    /** 被后一个动作顶掉（同一时刻只允许一个窗口）。 */
    DISCARDED
}

/**
 * 一次撤销机会。
 *
 * @param backupId 撤销时要回滚到的那份备份（由 [com.beichen.polaris.core.workspace.FileBackupStore] 产出）
 * @param label 给用户看的一句话，例如「保存 a.txt」；空串不允许开窗（见 [UndoWindow.offer]）
 * @param openedAtMs 开窗时刻
 * @param expiresAtMs 截止时刻（开窗 + span）；到这个时刻起不可再撤
 */
data class UndoOffer(
    val backupId: String,
    val label: String,
    val openedAtMs: Long,
    val expiresAtMs: Long,
    val phase: UndoPhase = UndoPhase.OFFERED
) {
    val open: Boolean get() = phase == UndoPhase.OFFERED

    /** 剩余毫秒，给倒计时用；已过期返回 0（不返回负数，免得界面显示「-3 秒」）。 */
    fun remainingMs(nowMs: Long): Long = (expiresAtMs - nowMs).coerceAtLeast(0L)
}

/** 按一次「撤销」的结果。调用方必须逐档处理，不许只判成功与否。 */
sealed interface UndoTake {
    /** 撤回来了。 */
    data class Undone(val label: String) : UndoTake

    /** 窗口已关（超时 / 已被新动作顶掉 / 已经撤过）——按「已经接受」处理。 */
    data object TooLate : UndoTake

    /** 当前根本没有窗口。 */
    data object Nothing : UndoTake

    /** 按了但没成：[reason] 是给用户看的一句话（不是「撤销失败」四个字）。 */
    data class Failed(val reason: String) : UndoTake
}

/**
 * 撤销窗口状态机。
 *
 * 一个实例对应界面上一个气泡；同一时刻只有一个窗口（见类注释第 3 条）。
 *
 * @param spanMs 窗口时长，默认 15 秒（总表 §11.21.3）。
 */
class UndoWindow(private val spanMs: Long = DEFAULT_SPAN_MS) {

    init {
        // 0 或负数的窗口等于「开了但立刻过期」，气泡要么闪一下要么根本不显示。
        // 这种参数错误不该在运行时表现成「撤销功能时好时坏」，直接在构造处炸掉。
        require(spanMs > 0L) { "撤销窗口必须为正数毫秒，收到 $spanMs" }
    }

    var current: UndoOffer? = null
        private set

    /**
     * 上一次撤销没成功——下一次同类动作要先问。
     *
     * 这是「退化成事前问」的开关：只在 [take] 失败时置真，由界面在下次动作前读取，
     * 用户确认后调 [acknowledge] 清掉。
     */
    var needsAsk: Boolean = false
        private set

    /**
     * 开一个新窗口。
     *
     * @param backupId 备份 id；null / 空白 = 没留副本，**不开窗**（没副本的撤销是假的）
     * @param label 给用户看的动作描述；空白 = 不知道撤什么，**不开窗**（按钮点了也不知道会撤掉什么）
     * @param nowMs 当前时刻
     * @return 新窗口；条件不满足时返回 null，且旧窗口被顶掉
     */
    fun offer(backupId: String?, label: String, nowMs: Long): UndoOffer? {
        // 先顶掉旧的：哪怕这次不开窗（比如没留到副本），旧气泡也不能继续活着——
        // 它还挂在上一个动作上，用户按下去会撤错东西。
        current?.let { if (it.open) current = it.copy(phase = UndoPhase.DISCARDED) }

        val id = backupId?.trim().orEmpty()
        if (id.isEmpty()) return null
        val text = label.trim()
        if (text.isEmpty()) return null

        val offer = UndoOffer(
            backupId = id,
            label = text,
            openedAtMs = nowMs,
            expiresAtMs = nowMs + spanMs
        )
        current = offer
        return offer
    }

    /**
     * 把一条从磁盘恢复出来的窗口装回来（§11.21.3 未做项 ③）。
     *
     * 与 [offer] 的差别只有一条，但它是这一格的全部：**过期时刻用原值，不重算**。
     * 若恢复也走 `offer(id, label, now)`，每次重启都会白送 15 秒——三天前写坏的那一版
     * 会在某次启动后重新变成一颗能按的按钮，按下去把用户后来的改动整个写回。
     * 所以恢复这条路径**只能**从记录里带时间进来；这里再挡一次「截止不晚于开始」的坏记录。
     */
    fun restore(restored: UndoOffer): UndoOffer? {
        // 与 offer 同一个口径：恢复也要顶掉旧窗口，否则两条各自活着，按哪个都不确定。
        current?.let { if (it.open) current = it.copy(phase = UndoPhase.DISCARDED) }
        if (restored.backupId.isBlank() || restored.label.isBlank()) return null
        if (restored.expiresAtMs <= restored.openedAtMs) return null
        current = restored.copy(phase = UndoPhase.OFFERED)
        return current
    }

    /**
     * 推进时钟：到点即过期。
     *
     * 用 `>=` 而不是 `>`：正好第 15.000 秒时窗口已经结束。差这一毫秒不影响体验，
     * 但它决定了「超时」这条规则是不是可以被一次边界测试钉住。
     */
    fun tick(nowMs: Long) {
        val o = current ?: return
        if (o.phase == UndoPhase.OFFERED && nowMs >= o.expiresAtMs) {
            current = o.copy(phase = UndoPhase.EXPIRED)
        }
    }

    /** 当前还活着的窗口（顺带推进时钟）；没有则 null。界面用这个决定气泡显不显示。 */
    fun peek(nowMs: Long): UndoOffer? {
        tick(nowMs)
        return current?.takeIf { it.open }
    }

    /**
     * 用户按下「撤销」。
     *
     * @param perform 真正执行回滚；返回 true 表示确实撤回来了（由
     *   [com.beichen.polaris.core.workspace.FileBackupStore.restoreDetailed] 的 `ok` 决定，
     *   不是「调过了」就算）
     */
    fun take(nowMs: Long, perform: (String) -> Boolean): UndoTake {
        tick(nowMs)
        val o = current ?: return UndoTake.Nothing
        if (!o.open) return UndoTake.TooLate

        // 回滚本身抛异常也必须落到 Failed：异常逃出去会变成一次崩溃，
        // 而用户看到的是气泡消失——比明说「没撤回来」更糟。
        val ok = runCatching { perform(o.backupId) }.getOrDefault(false)
        return if (ok) {
            current = o.copy(phase = UndoPhase.UNDONE)
            UndoTake.Undone(o.label)
        } else {
            current = o.copy(phase = UndoPhase.FAILED)
            needsAsk = true
            // 文案必须说清「现在是什么状态」。只说「撤销失败」，用户不知道自己那版还在不在。
            UndoTake.Failed("没撤回来：${o.label} 现在仍是改过之后的样子")
        }
    }

    /** 用户主动关掉气泡（滑掉 / 点「不用了」）= 接受，之后不可再撤。 */
    fun dismiss() {
        current?.let { if (it.open) current = it.copy(phase = UndoPhase.EXPIRED) }
    }

    /** 用户已经知道「上次没撤回来」，清掉 [needsAsk]。 */
    fun acknowledge() {
        needsAsk = false
    }

    /** 清空（页面销毁 / 换文件）。 */
    fun reset() {
        current = null
    }

    companion object {
        /** 总表 §11.21.3 定的窗口：15 秒。 */
        const val DEFAULT_SPAN_MS: Long = 15_000L
    }
}
