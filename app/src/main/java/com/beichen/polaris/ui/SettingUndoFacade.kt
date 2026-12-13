package com.beichen.polaris.ui

import com.beichen.polaris.core.settings.SettingId
import com.beichen.polaris.core.settings.SettingRevert
import com.beichen.polaris.core.settings.SettingUndo
import com.beichen.polaris.core.settings.SettingUndoBook
import com.beichen.polaris.core.settings.SettingValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 设置类改动的撤销气泡（§11.21.3 未做项 ②）：把 [SettingUndoBook] 接到设置页这条路上。
 *
 * 与 [ChatUndoFacade] 是同一套窗口语义（15 秒、超时即接受、失败说状态、新改动顶掉旧的），
 * 差别在数据来源：文件撤销回滚的是备份，设置撤销写回的是一份**内存里的旧值**。
 *
 * 单独成文件的原因和 [ChatUndoFacade] 一样：`SettingsFacade` 是「一个开关 + 一次落盘」，
 * 混进窗口状态会让「哪部分是记账、哪部分是判定」更绕。这里只做搬运：
 * 判定在 [SettingUndo]，状态机在 [SettingUndoBook]，读写回调由 [SettingsFacade] 提供。
 *
 * 线程：`record` 来自设置页点击（主线程），`take` / `peek` 也来自界面；
 * 状态机本身不是线程安全的，所以方法全部加锁——竞态的表现是「按撤销撤错项」，
 * 不报错，只在真机上偶发。
 */
class SettingUndoFacade(
    private val read: (SettingId) -> SettingValue,
    private val write: (SettingId, SettingValue) -> Boolean,
    private val now: () -> Long = { System.currentTimeMillis() },
    spanMs: Long = SettingUndoBook.DEFAULT_SPAN_MS
) {

    private val book = SettingUndoBook(spanMs)

    private val _offer = MutableStateFlow<SettingUndoBook.Offer?>(null)

    /** 当前气泡；null = 不显示（没有窗口 / 已超时 / 已撤 / 已关）。 */
    val offer: StateFlow<SettingUndoBook.Offer?> = _offer.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)

    /** 不可撤销的原因 / 撤销结果（一句话）；界面弹一次就清掉。 */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /**
     * 设置写完之后调用。
     *
     * 三种判定各有落点，**不可撤销时也必须顶掉旧窗口**：同一页上用户会连着改几项，
     * 旧气泡若还活着，按下去撤的是上一项——不报错，只是撤错对象。
     */
    @Synchronized
    fun record(id: SettingId, before: SettingValue, after: SettingValue, beforeText: String = "") {
        when (val r = SettingUndo.plan(id, before, after, beforeText)) {
            is SettingRevert.Allow -> {
                _offer.value = book.offer(id, r.label, r.value, after, now())
                _notice.value = null
            }
            is SettingRevert.Refuse -> {
                book.close()
                _offer.value = null
                _notice.value = r.reason
            }
            // 点了已选中的那一项：没有改动，旧窗口继续留着（那是用户还没用完的机会）。
            SettingRevert.Unchanged -> Unit
        }
    }

    /** 倒计时推进：到点窗口自己关掉，气泡随之消失。 */
    @Synchronized
    fun peek() {
        _offer.value = book.peek(now())
    }

    /** 用户按下「撤销」。返回逐档结果，界面负责把失败原因说出来。 */
    @Synchronized
    fun take(): SettingUndoBook.Take {
        // 先记下撤的是哪一项的哪个值：成功提示要按「变成了什么」说。
        // book.take 返回的 label 是「把背景图调回原来那张」这类动作句，
        // 直接拼「已恢复：…」会读成「恢复了『调回』这个动作」。
        val pending = book.peek(now())
        val r = book.take(now(), read = read, apply = write)
        _offer.value = null
        _notice.value = when (r) {
            is SettingUndoBook.Take.Undone -> SettingUndo.undoneText(r.label, pending?.value)
            is SettingUndoBook.Take.Failed -> r.reason
            SettingUndoBook.Take.TooLate -> "已超过 15 秒，按新设置生效"
            SettingUndoBook.Take.Nothing -> null
        }
        return r
    }

    /** 用户点「不用」= 接受，之后不可再撤（责任才清）。 */
    @Synchronized
    fun dismiss() {
        book.dismiss()
        _offer.value = null
    }

    /** 结果提示已经弹过，清掉（避免重组时重复弹）。 */
    @Synchronized
    fun clearNotice() {
        _notice.value = null
    }
}
