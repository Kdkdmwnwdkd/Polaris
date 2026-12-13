package com.beichen.polaris.ui

import com.beichen.polaris.core.undo.UndoOffer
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
 * `take` / `peek` 来自界面。窗口状态机本身不是线程安全的，所以这一层的方法
 * 全部加锁——竞态的表现会是「气泡撤错对象」或「明明没超时却说超时」，
 * 都不报错，只在真机上偶发。
 */
class ChatUndoFacade(
    private val restore: (String) -> Boolean,
    private val now: () -> Long = { System.currentTimeMillis() },
    spanMs: Long = UndoWindow.DEFAULT_SPAN_MS
) {

    private val window = UndoWindow(spanMs)

    private val _offer = MutableStateFlow<UndoOffer?>(null)

    /** 当前气泡；null = 不显示（没有窗口 / 已超时 / 已撤 / 已关）。 */
    val offer: StateFlow<UndoOffer?> = _offer.asStateFlow()

    private val _extra = MutableStateFlow<String?>(null)

    /** 「本回合还改了 N 个文件」这类补充说明；只有一份时为 null。 */
    val extra: StateFlow<String?> = _extra.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)

    /** 撤销的结果（一句话）；界面弹一次就清掉。 */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /** 本回合写了几次（含没留到副本的——用户需要知道「还改了 N 个」）。 */
    private var total = 0

    /** 新回合：上一回合的气泡不该活着，否则按下去撤的是上一回合的文件。 */
    @Synchronized
    fun beginTurn() {
        window.reset()
        total = 0
        _offer.value = null
        _extra.value = null
        _notice.value = null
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
            // 同时不显示新气泡——给了也撤不回来。
            window.offer(null, "", now())
            _offer.value = null
            _extra.value = null
            return
        }
        val label = WriteUndo.label(tool, path)
        val o = window.offer(backupId, label, now())
        _offer.value = o
        _extra.value = WriteUndo.note(total)
    }

    /** 倒计时推进：到点由窗口自己置 EXPIRED，气泡随之消失。 */
    @Synchronized
    fun peek() {
        _offer.value = window.peek(now())
    }

    /** 用户按下「撤销」。返回逐档结果，界面负责把失败原因说出来。 */
    @Synchronized
    fun take(): UndoTake {
        val r = window.take(now()) { id -> restore(id) }
        _offer.value = window.peek(now())
        _extra.value = null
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
    }

    /** 结果提示已经弹过，清掉（避免重组时重复弹）。 */
    @Synchronized
    fun clearNotice() {
        _notice.value = null
    }
}
