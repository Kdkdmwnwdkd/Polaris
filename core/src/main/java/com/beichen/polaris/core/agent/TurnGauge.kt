package com.beichen.polaris.core.agent

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.TokenUsage
import com.beichen.polaris.core.ToolMessage

/**
 * §11.21.5 未做项：失败与被用户停止的回合，成本小票不再沉默。
 *
 * 成功回合的小票可以直接读 loop 返回的 history；失败与取消这两条路径的
 * history 跟着异常一起丢了（`loop.send` 要么返回、要么抛，没有第三种出口），
 * 于是「这轮花了多少」只能沉默——而用户点停止那一瞬间，前面几步的钱已经花出去了。
 *
 * 做法不碰 loop 的返回值契约，而是接住 loop 本来就有的 `checkpoint` 快照
 * （每批消息变更后调用一次，取消闭合时也会调用）。快照是整段对话，所以：
 *
 *  - **锚点是第一声快照的最后一条消息**：那时刚把本轮用户消息加进去
 *    （`RealAgentLoop.runTurnBody` 在进入循环前唯一一次首声 checkpoint）。
 *  - **之后往列表里补的「请看下面由工具返回的画面：」不是新一轮**：它是工具
 *    截图回灌的合成用户消息；若拿「最后一条 UserMessage」当锚点，一附截图
 *    前面的步数就全被切掉。
 *  - **只统计锚点之后的消息**：prior 历史里的上回合工具与用量不能算进这一轮。
 *  - **快照必须复制**：loop 传进来的是它自己的可变 `messages` 列表本身，
 *    直接持有引用会在后续追加时悄悄改变「当时那一下」的读数。
 */
class TurnGauge {

    private val lock = Any()

    /** 本轮用户消息在快照里的下标；-1 = 还没见到第一声快照。 */
    private var anchor = -1

    private var snapshot: List<ChatMessage> = emptyList()

    /** 新回合开始（与 `receipt.begin()` 同一时刻）。 */
    fun reset() {
        synchronized(lock) {
            anchor = -1
            snapshot = emptyList()
        }
    }

    /**
     * 接住 loop 的 checkpoint 快照。
     *
     * 只在第一声快照定锚；后续快照只更新内容，锚点不跟着往后挪。
     */
    fun observe(messages: List<ChatMessage>) {
        synchronized(lock) {
            if (messages.isEmpty()) return
            if (anchor < 0) anchor = messages.lastIndex
            snapshot = messages.toList()
        }
    }

    /** 这一轮已经能确定的量；没有快照时是空读数（不是「花了 0 元」）。 */
    fun reading(): Reading {
        synchronized(lock) {
            if (anchor < 0 || anchor >= snapshot.size) return Reading.EMPTY
            return Reading.of(snapshot, anchor)
        }
    }

    /**
     * 一轮的读数。
     *
     * @param steps 已落进历史的工具结果条数（取消闭合补出来的也算——它们真实发生过）
     * @param toolIds 本轮工具调用 id（用来过滤截图流量，排除重来时屏幕上的旧卡）
     * @param usage 供应商**已回传**部分的合计
     * @param usageReported 至少有一轮回传了 usage；false 时「0 tokens」不代表免费
     */
    data class Reading(
        val steps: Int,
        val toolIds: Set<String>,
        val usage: TokenUsage,
        val usageReported: Boolean,
    ) {
        companion object {
            val EMPTY = Reading(0, emptySet(), TokenUsage.EMPTY, false)

            fun of(messages: List<ChatMessage>, anchor: Int): Reading {
                if (messages.isEmpty()) return EMPTY
                val from = anchor.coerceIn(0, messages.size)
                val slice = messages.subList(from, messages.size)
                val tools = slice.filterIsInstance<ToolMessage>()
                val assistants = slice.filterIsInstance<AssistantMessage>()
                return Reading(
                    steps = tools.size,
                    toolIds = tools.mapTo(HashSet()) { it.id },
                    usage = TokenUsage.sum(assistants.map { it.usage }),
                    usageReported = assistants.any { it.usage != null },
                )
            }
        }
    }
}
