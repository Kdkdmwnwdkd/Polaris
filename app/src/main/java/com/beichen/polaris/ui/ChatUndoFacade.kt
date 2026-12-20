package com.beichen.polaris.ui

import com.beichen.polaris.core.undo.PendingUndoBook
import com.beichen.polaris.core.undo.UndoAsk
import com.beichen.polaris.core.undo.UndoOffer
import com.beichen.polaris.core.undo.UndoResume
import com.beichen.polaris.core.undo.UndoTake
import com.beichen.polaris.core.undo.UndoWindow
import com.beichen.polaris.core.undo.WriteUndo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * §11.21.3 未做项 ①：对话页的撤销气泡——把 [UndoWindow] 接到 agent 写文件这条路上。
 *
 * 与编辑器共用同一套窗口语义（15 秒、超时即接受、失败说状态），差别只在数据来源：
 * agent 的写由工具层的 `backupBeforeWrite` 产生备份 id，经 [record] 送进来。
 *
 * 单独成文件的两个原因和 [ReceiptFacade] 一样：`ChatViewModel` 有行数冻结，
 * 而且这一层的状态（窗口 + 本回合写了几个）与调度无关，混进去会让「哪部分是
 * 记账、哪部分是执行」更难分清。
 *
 * 线程：`record` 来自工具执行线程（写操作串行，但仍不是主线程），
 * `take` / `sync` 来自界面。窗口状态机本身不是线程安全的，所以这一层的方法
 * 全部加锁——竞态的表现会是「气泡撤错对象」或「明明没超时却说超时」，
 * 都不报错，只在真机上偶发。
 *
 * §11.21.3 未做项 ③（2026-12-13）：窗口多了一个**跨进程存根** [book]。
 * 它只解决一件事——进程被杀 / 切到别的对话再回来，那颗按钮还在（剩余秒数照旧）。
 * 存根里的全部判定在 [PendingUndoBook]，这一层只负责把结果装进窗口。
 */
class ChatUndoFacade(
    private val restore: (String) -> Boolean,
    private val now: () -> Long = { System.currentTimeMillis() },
    spanMs: Long = UndoWindow.DEFAULT_SPAN_MS,
    private val book: PendingUndoBook? = null
) {

    private val window = UndoWindow(spanMs)

    private val _offer = MutableStateFlow<UndoOffer?>(null)

    /** 当前气泡；null = 不显示（没有窗口 / 已超时 / 已撤 / 已关 / 不属于当前会话）。 */
    val offer: StateFlow<UndoOffer?> = _offer.asStateFlow()

    private val _extra = MutableStateFlow<String?>(null)

    /** 「本回合还改了 N 个文件」这类补充说明；只有一份时为 null。 */
    val extra: StateFlow<String?> = _extra.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)

    /** 撤销的结果（一句话）；界面弹一次就清掉。 */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /** 本回合写了几次（含没留到副本的——用户需要知道「还改了 N 个」）。 */
    private var total = 0

    /** 从磁盘恢复出来、后来被新写入顶掉的次数（只可能是 1，见 [WriteUndo.noteWithHistory]）。 */
    private var history = 0

    /** 当前窗口是不是「恢复」来的——决定下一次写入要不要把历史那一份算进补充说明。 */
    private var restored = false

    /** 当前窗口对应的文件（工具层送进来的原样路径）；没副本时清空。 */
    private var offeredPath: String? = null

    /**
     * 上一次撤销没成功、还欠用户一句「这文件没退回去」的那个文件（§11.21.3 ④）。
     *
     * 只在本进程内记录（撤销失败后进程再被杀，那一次失败不带进下一次启动）。
     * 跨进程恢复出来的窗口按撤销失败时：2026-12-20 起记录里带着 `path`，
     * [sync] 恢复窗口时把它装回 [offeredPath]；旧记录没有 path 就不补问，不拿文案反推。
     */
    private var failedPath: String? = null

    /** 新回合：上一回合的气泡不该活着，否则按下去撤的是上一回合的文件。 */
    @Synchronized
    fun beginTurn() {
        window.reset()
        total = 0
        history = 0
        restored = false
        _offer.value = null
        _extra.value = null
        _notice.value = null
        // 新回合开始还保留一条「可撤」记录，等于让用户在新任务里按到上个任务的撤销。
        book?.clear()
    }

    /**
     * 写**成功**之后由工具的 `WriteTicket.commit()` 调用。
     *
     * 以前是写盘前调用，于是写失败也会画出一个「可撤」气泡（§11.21.3 ⑤）。
     * 现在这一步只在 `atomicWriteText` 返回之后发生：进到这里就代表文件真的变了。
     *
     * 不认识的工具**完全不动现有窗口**：`ui_tap` 之类的动作不该把刚出现的撤销气泡杀掉，
     * 那会让用户以为「刚才那次写已经过了撤销期」。
     */
    @Synchronized
    fun record(tool: String, path: String, backupId: String?) {
        if (WriteUndo.action(tool) == null) return
        total++
        if (!WriteUndo.canOffer(tool, backupId)) {
            // 认识的写工具但没副本：旧窗口必须顶掉（它还挂在上一份文件上），
            // 同时不显示新气泡——给了也撤不回来。磁盘上的存根同理。
            window.offer(null, "", now())
            _offer.value = null
            _extra.value = null
            restored = false
            offeredPath = null
            book?.clear()
            return
        }
        val t = now()
        // 被顶掉的是「恢复出来的那一颗」，且它**现在还开着**：它代表的是一次旧改动，用户没撤它。
        // 必须单独算进补充说明，否则下一句「本回合还改了 N 个」会把它算成本回合的。
        // 已经过期的先 tick 掉再判——过了 15 秒是用户默认接受的状态，再提一句只是噪音。
        val stillOpen = window.peek(t) != null
        if (restored && stillOpen) history++
        restored = false

        val label = WriteUndo.label(tool, path)
        val o = window.offer(backupId, label, t)
        _offer.value = o
        // 与窗口一起记：撤销失败时要靠它回答「哪个文件没退回去」（§11.21.3 ④）。
        offeredPath = if (o != null) path else null
        // 与窗口用同一个 t：内存与落盘必须是同一份事实（差 1ms 在重启后就是「晚 1ms 消失」，
        // 差别小到测不出来，但「两处各自取时间」这个写法每加一个字段就会再错一次）。
        if (o != null) book?.open(backupId.orEmpty(), label, o.openedAtMs, path)
        _extra.value = WriteUndo.noteWithHistory(total, history)
    }

    /**
     * 把「现在该显示什么」对齐一次（界面每 250ms 调；[peek] 是它的旧名字）。
     *
     * 三件事按顺序：
     * 1. 有内存窗口 → 只检查它属不属于当前会话（切走时收起，但不销毁）；
     * 2. 没有窗口 → 问存根还该不该恢复（过期 / 备份没了会被存根顺手清掉）；
     * 3. 恢复时**用记录里的过期时刻**，绝不 `now + 15 秒`。
     */
    @Synchronized
    fun sync() {
        val cur = window.peek(now())
        if (cur != null) {
            // 切到别的对话：按钮收起，但窗口本身留着——切回来还剩几秒就还能撤几秒。
            _offer.value = if (book?.matchesConversation() == false) null else cur
            return
        }
        val v = book?.resume() ?: UndoResume.None
        if (v is UndoResume.Live) {
            val o = window.restore(v.offer)
            _offer.value = o
            if (o != null) {
                restored = true
                // §11.21.3 ④ 的跨进程补全（2026-12-20）：恢复的窗口也认得它写的是哪个文件。
                // 旧记录 / 空 path → null（不补问），绝不从 label 那句「写入 a.txt」反推。
                offeredPath = book?.current()?.path?.takeIf { it.isNotBlank() }
                _extra.value = null
            }
            return
        }
        _offer.value = null
    }

    /** 倒计时推进：到点由窗口自己置 EXPIRED，气泡随之消失。 */
    @Synchronized
    fun peek() = sync()

    /** 用户按下「撤销」。返回逐档结果，界面负责把失败原因说出来。 */
    @Synchronized
    fun take(): UndoTake {
        val r = window.take(now()) { id -> restore(id) }
        // 失败才留待办：成功是这件事已经收口，Nothing / TooLate 则根本没有发生过回滚。
        when (r) {
            is UndoTake.Failed -> failedPath = offeredPath
            is UndoTake.Undone -> failedPath = null
            else -> {}
        }
        offeredPath = null
        _offer.value = window.peek(now())
        _extra.value = null
        restored = false
        // 无论成败，这条窗口都结束了：失败之后还留一条记录，下次启动会复活成一颗
        // 「可撤」按钮，而它指向的那份备份按十有八九还是失败的那个原因。
        book?.clear()
        _notice.value = when (r) {
            is UndoTake.Undone -> "已撤销：${r.label}"
            is UndoTake.Failed -> r.reason
            UndoTake.TooLate -> "已超过 15 秒，按写入处理"
            UndoTake.Nothing -> null
        }
        return r
    }

    /** 用户点「不用」= 接受，之后不可再撤（责任才清）。 */
    @Synchronized
    fun dismiss() {
        window.dismiss()
        _offer.value = null
        _extra.value = null
        restored = false
        offeredPath = null
        book?.clear()
    }

    /** 结果提示已经弹过，清掉（避免重组时重复弹）。 */
    @Synchronized
    fun clearNotice() {
        _notice.value = null
    }

    /**
     * 这次调用要不要因「上次撤销没成功」而多问一句；null = 不用问（§11.21.3 ④）。
     *
     * 判定（路径归一、只认写工具）在 [UndoAsk]；这一层只管把失败标记与当前调用对上。
     * 审批链在**跳过判定之前**读它：同一个文件、且本来会被静默放行时，退回「事前问」。
     */
    @Synchronized
    fun askNote(tool: String, path: String?): String? {
        val f = failedPath ?: return null
        return if (UndoAsk.shouldAsk(tool, path, f)) UndoAsk.note(path.orEmpty()) else null
    }

    /** 用户已经在审批卡上看到「上次撤销没成功」——这条待办收口。 */
    @Synchronized
    fun acknowledgeFailed() {
        failedPath = null
    }
}
