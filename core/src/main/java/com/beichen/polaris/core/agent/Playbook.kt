package com.beichen.polaris.core.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 已批准计划的**执行期守门**（总表 §11.21.1 第二段）。
 *
 * ## 它补的是哪一段
 *
 * 第一段（[Rehearsal]）保证「用户看到的计划是看过界面的」。第二段是后半句：
 * **用户点头之后，按同一份计划走，不再重新规划。**
 *
 * 但现在这句只写在给模型的简报里（`Result.brief()`）——是「请求它别乱来」，
 * 不是约束。模型完全可以在批准后顺手多点一个「确认支付」，理由还很正当：
 * 「用户的目标是退这单」。批准的是那份计划，不是一张空白支票。
 *
 * 所以这里只做一件事：**计划外的出界动作，拦下来。**
 *
 * ## 三条边界，决定它不会变成第二个审批弹窗
 *
 * | 只在… | 否则 |
 * |---|---|
 * | 有已批准的计划 | 无计划 → 一切照旧，不新增任何摩擦 |
 * | 动作命中出界词 | 边界内的动作（滑动、读屏、返回）随便做 |
 * | 计划文本里没提到它 | 计划里写了 → 放行，这就是「按计划」 |
 *
 * 判错的代价也不对称：多拦一次 = 模型重新提一份计划让用户批（多一轮）；
 * 少拦一次 = 钱出去了，而且用户以为自己只批了「查订单」。
 *
 * ## 为什么不判断「现在走到第几步」
 *
 * 总表原话是「逐步比对」，但**比对进度需要屏幕证据**，而工具层拿到的只是
 * 单次调用结果——一个 `ui_click` 的成功结果里没有下一页的完整文案。硬做会让
 * 「进度」在两个猜测之间来回跳，误报比不报更糟（用户会学会忽略提示）。
 * 守边界不需要进度：**这份计划里有没有这一步**，是纯文本问题，确定、可测。
 *
 * 过期与覆盖：新计划批准即覆盖；超过 [TTL_MS] 自动失效。TTL 是保险丝，
 * 不是设计——剧本不该跨对话活着。
 */
class Playbook(
    val steps: List<String>,
    private val startedAt: Long,
    private val ttlMs: Long = TTL_MS
) {

    /** 剧本是否已过期（时钟可注入，测试不必等半小时）。 */
    fun expired(now: Long = System.currentTimeMillis()): Boolean = now - startedAt > ttlMs

    /**
     * 这次动作是否**超出**已批准的计划。
     *
     * @param action 这次调用要作用的对象文案（按钮文字 / 链接标题）。
     * @return 命中的出界词；`null` 表示放行。
     *
     * 先比整句、再比词：计划里写「点「确认支付」」时，`action = "确认支付"`
     * 整句命中；计划里只写「付款」而模型点了「立即支付」，靠词「支付」命中。
     * 两个都查是因为计划是人话，不会逐字对齐按钮文案。
     */
    fun blocks(action: String): String? {
        val text = action.trim()
        if (text.isEmpty()) return null
        // 空计划 = 没有计划：一张什么都没写的授权书不能当支票用。
        // `PlanTool` 那边有「至少一步」的校验，但这里不能依赖调用方——
        // 一个 `Playbook(emptyList())` 若照样拦，就成了「批了个空计划，之后
        // 干什么都被拒」，比不拦更难排查。
        if (steps.isEmpty()) return null
        val word = Rehearsal.outOfBoundsWord(text) ?: return null
        if (steps.any { it.contains(text) }) return null
        if (steps.any { it.contains(word) }) return null
        return word
    }

    /** 给模型的拒绝说明。要点是**不要让它绕过**，也不要让它以为是系统故障。 */
    fun refusal(word: String): String =
        "这一步（「$word」）不在你批准的计划里，没有执行。"

    /** 拒绝后怎么继续：只能重新走批准，不能换个工具名偷偷做。 */
    val refusalHint: String =
        "如果确实需要这一步，重新调用 plan_propose 把它写进计划让用户批准；" +
            "不要换工具、改参数或拆成小步绕过——那等于绕开用户。"

    companion object {
        /** 剧本寿命。30 分钟足够一个长任务，又不至于让「上午批的计划」下午还在拦人。 */
        const val TTL_MS = 30 * 60_000L

        /** 参数里可能承载「点了什么」的字段，按精度排序。与 `PitSite` 的锚点表同序。 */
        private val ACTION_KEYS =
            listOf("text", "label", "target", "title", "name", "query", "keyword", "desc")

        /** 从一次调用的参数里取「这次要作用的对象」。取不到返回空串（不拦）。 */
        fun actionOf(args: JsonObject): String {
            for (k in ACTION_KEYS) {
                val p = args[k] as? JsonPrimitive ?: continue
                if (!p.isString) continue
                val s = p.content.trim()
                if (s.isNotEmpty()) return s
            }
            return ""
        }
    }
}

/**
 * 当前生效的剧本（进程内单例）。
 *
 * 为什么是单例而不是构造注入：批准发生在 `PlanTool`（app 层），拦在
 * `ToolExecutor`（core 层），两者之间隔着工具注册表；要注入就得把剧本塞进
 * 每个工具的构造参数。与 [PlanBroker] 同一种做法——它也是单例。
 *
 * 线程安全按最保守处理：`@Synchronized`。这个字段每秒被读几次，锁的开销
 * 远小于一次错误的放行。
 */
object ActivePlaybook {

    @Volatile
    private var current: Playbook? = null

    /**
     * 与剧本同生命周期的一份**完成判据**（§11.21.8 ①）。
     *
     * 为什么挂在剧本上而不是另开一个单例：判据是「这份计划做完了长什么样」，
     * 计划被新计划覆盖、过期、被 reset 清掉时，判据必须一起失效——否则会出现
     * 「上一件事的判据在判这一件事」，那种错不报错，只是结论全错。
     */
    @Volatile
    private var criteria: List<DoneCriteria.Criterion> = emptyList()

    /**
     * 用户批准一份计划时调用。覆盖旧剧本（新计划取代旧的，不做合并）。
     *
     * @param done 该计划的完成判据；空列表 = 这次没写（或写了但一句都解析不了）
     */
    @Synchronized
    fun start(steps: List<String>, done: List<DoneCriteria.Criterion> = emptyList()) {
        current = if (steps.isEmpty()) null else Playbook(steps, System.currentTimeMillis())
        criteria = if (current == null) emptyList() else done
    }

    /**
     * 清空当前剧本（供 [com.beichen.polaris.AppGraph.resetAll]、用户发新消息、
     * 以及「计划已执行完」三处调用）。
     *
     * 为什么必须能清：剧本的生命周期是「一轮任务」，不是进程。用户批的是
     * 十分钟前那件事，五分钟后换个话题说「帮我付款」，旧剧本会把一次合法点击
     * 拦成「不在计划里」——这种拦截没法向用户解释，只能靠清空避免。
     *
     * 不加 `@Synchronized`：引用赋值本身原子，`current` 已标 `@Volatile`。
     * 也为了让 `AppGraph` 的 D1 判据认得出这段 KDoc（它要求 KDoc 紧贴 `fun reset`，
     * 中间夹注解就判成「没注释」）。
     */
    fun reset() {
        current = null
        criteria = emptyList()
    }

    /** 当前剧本步骤（给「计划执行中」的提示用）；没有则为空。 */
    @Synchronized
    fun steps(): List<String> = current?.steps.orEmpty()

    /**
     * 当前计划的完成判据；没有计划、或计划已过期时为空（过期即失效，与 [gate] 同一口径）。
     */
    @Synchronized
    fun doneCriteria(): List<DoneCriteria.Criterion> {
        val p = current ?: return emptyList()
        if (p.expired()) {
            current = null
            criteria = emptyList()
            return emptyList()
        }
        return criteria
    }

    /**
     * 守门。
     *
     * @return `null` 放行；非 null 是拒绝文案（已经是给人看的一句话）。
     */
    @Synchronized
    fun gate(action: String): Pair<String, String>? {
        val p = current ?: return null
        if (p.expired()) {
            // 过期即失效：宁可少拦一次，也不要让一条陈旧的计划在半小时后
            // 拦住用户真正想做的事——那种拦截没法解释。
            current = null
            return null
        }
        val word = p.blocks(action) ?: return null
        return p.refusal(word) to p.refusalHint
    }

    /**
     * 仅供测试：把剧本时间拨到过去，验证过期分支。
     *
     * 刻意**不动 criteria**：过期必须由 [doneCriteria] 自己拦，否则这条测试就变成
     * 「自己清空、自己断言空」，永远绿——而真机上那条路是「计划过期了，判据还留着」。
     */
    @Synchronized
    internal fun startExpired(steps: List<String>, ageMs: Long) {
        current = Playbook(steps, System.currentTimeMillis() - ageMs)
    }
}
