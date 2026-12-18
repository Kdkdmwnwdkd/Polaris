package com.beichen.polaris.core.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout

/**
 * 「人机接力」的中转站（总表 §11.19.2 ②）。
 *
 * ## 要解决的问题
 *
 * 手机上有一类步骤**只有人能做**：验证码、支付密码、人脸 / 指纹、银行 App 的二次确认。
 * 模型调不到这些输入，硬试的结果是反复点同一个按钮、反复失败，最后编一句「请你自己操作」。
 *
 * 接力是第三个「等用户」的挂起点（前两个是 `ask_user` 和 `plan_propose`），区别在于：
 * - `ask_user` 要一个**答案**（选哪个文件 / 选哪个应用）；
 * - `plan_propose` 要一个**批准**；
 * - 接力要的是**用户去做一段活**，做完把执行权交回来。
 *
 * ## 为什么必须真的挂起
 *
 * 若只返回一句「请用户输入验证码」，模型会接着往下走（它不会等），于是下一个动作
 * 打在一个还没填的验证码页上。挂起（[handOff]）直到用户点「我处理好了，交回」，
 * 期间主循环停在这一步——这正好落在「本批工具结果已拿到、下一次模型请求还没发」
 * 这个安全点上（§11.19.2 原文引 Operit2 的交接边界）。
 *
 * ## 超时语义与 ask_user 相反
 *
 * `ask_user` 超时可以「按最合理的默认假设继续」——猜一个值总能用下去。
 * 接力超时**不能继续**：那一步只有人能确认，用户没回来就说明那一步没做。
 * 所以超时返回 [Outcome.Timeout]，由工具侧告诉模型「停下来说明停在哪」，而不是让它硬走。
 *
 * ## 单卡片模型（同 ask_user / plan_propose）
 *
 * 同一时刻只允许一张待交接卡片；并发返回 [Outcome.Busy]。id 不匹配的点击
 * （旧卡片残留）返回 false，不会误交回下一张卡。
 */
object RelayBroker {

    /**
     * 一张待交接的卡片。
     *
     * 字段都是**模型自述**：它知道刚才做了什么、接下来想做什么。系统不核对这层文字
     * （要核对得读屏，而读屏只能确认「现在」，不能确认「刚才」）；系统保证的是
     * 「在用户交回之前，主循环一步都不会往下走」——那是挂起本身做到的。
     *
     * @param id 卡片 id（防旧卡片误触）
     * @param doing 做到哪了（可空：还没做什么时可以留空）
     * @param need 请用户做什么（必填，卡片的主句子）
     * @param then 用户交回之后，模型接着做什么（可空）
     */
    data class Card(
        val id: String,
        val doing: String,
        val need: String,
        val then: String
    )

    sealed interface Outcome {
        /** 用户处理完并点了「交回」。 */
        data object Back : Outcome

        /** 等待超时：用户没回来，这一步没有做。 */
        data object Timeout : Outcome

        /** 已有一张卡片在等用户，拒绝并发。 */
        data object Busy : Outcome

        /** 本次运行被停止，交接取消。 */
        data object Cancelled : Outcome
    }

    private val lock = Any()
    private var waiter: CompletableDeferred<Outcome>? = null
    private var current: Card? = null

    private val _pending = MutableStateFlow<Card?>(null)

    /** UI 观察：有待交接卡片即显示接力卡；交回/超时/取消后归 null。 */
    val pending: StateFlow<Card?> = _pending.asStateFlow()

    /**
     * 把执行权交给用户，挂起直到交回、超时或取消。
     *
     * @param doing 做到哪了
     * @param need 请用户做什么
     * @param then 交回后接着做什么
     * @param timeoutSec 等待上限（默认 300 秒；用户去做验证码可能比回答一个问题慢）
     */
    suspend fun handOff(
        doing: String,
        need: String,
        then: String,
        timeoutSec: Int = Relay.DEFAULT_TIMEOUT_SEC
    ): Outcome {
        val deferred: CompletableDeferred<Outcome>
        val card = Card(
            id = "h" + System.currentTimeMillis().toString(36),
            doing = doing.trim(),
            need = need.trim(),
            then = then.trim()
        )
        synchronized(lock) {
            if (current != null) return Outcome.Busy
            deferred = CompletableDeferred()
            waiter = deferred
            current = card
            _pending.value = card
        }
        return try {
            withTimeout(timeoutSec * 1000L) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            Outcome.Timeout
        } finally {
            synchronized(lock) {
                // 只有自己仍是当前卡片时才清理（防止上一轮 finally 清掉下一轮的状态）
                if (current?.id == card.id) {
                    current = null
                    waiter = null
                    _pending.value = null
                }
            }
        }
    }

    /** UI：用户点了「我处理好了，交回」。id 不匹配返回 false（防旧卡片误触）。 */
    fun handBack(cardId: String): Boolean = finish(cardId, Outcome.Back)

    /** 停止当前交接（停止按钮 / 离开会话时调用）。 */
    fun cancel(): Boolean {
        val id = current?.id ?: return false
        return finish(id, Outcome.Cancelled)
    }

    /**
     * 丢弃待交接卡片（仅供 [com.beichen.polaris.AppGraph.resetAll] 与 harness）。
     *
     * 与 [PlanBroker.reset] 同构：cancel 而非仅清字段，否则等待中的 [handOff]
     * 会一直挂到超时。
     */
    fun reset() {
        synchronized(lock) {
            runCatching { waiter?.cancel() }
            waiter = null
            current = null
            _pending.value = null
        }
    }

    private fun finish(cardId: String, outcome: Outcome): Boolean {
        val target: CompletableDeferred<Outcome>
        synchronized(lock) {
            val cur = current ?: return false
            if (cur.id != cardId) return false
            target = waiter ?: return false
            current = null
            waiter = null
            _pending.value = null
        }
        return target.complete(outcome)
    }
}
