package com.beichen.polaris.workflow

/**
 * §11.19.5「定时继续」的纯规则（零 Android）。
 *
 * 为什么「定时继续」值得单独做：手机 agent 最自然的价值是「代你等」——等外卖、
 * 等验证码冷却、等 20 分钟后的开抢。此前它只有「继续」（用户手打）与「自动续跑」
 * （被系统杀掉后的冷启动补救），**没有一个「我说几点后继续，到点你叫我」的表达**。
 *
 * 三条边界（写歪了就变成坑）：
 *  - **1 分钟 ~ 24 小时**：小于 1 分钟等于「马上就叫我」——通知弹出来时用户还在看
 *    上一句，纯噪音；超过一天的事用户在「定时任务」里排一条每天的任务更合适；
 *  - **到点只叫一次**：借助 [WorkflowTrigger.TYPE_ONCE]（lastRunAt 落盘即不再触发），
 *    用户没点通知也不会反复喊；
 *  - **只负责「叫」不负责「直接跑」**：Android 上无障碍/截图/前台应用都依赖界面状态，
 *    后台硬跑的结果不可信（同 [WorkflowNotifier] 的说明）。所以到点发通知，
 *    点开进入前台，由对话发一句「继续」把任务接上。
 *
 * 为什么固定用 [PROMPT]：续跑要接的是上一回合的上下文，用户原话「继续」正是
 * AutoResumePolicy 与 RealAgentLoop 收尾文案里已经教给用户的那个词，换词等于换语义。
 */
object ResumeLater {

    /** 最短 1 分钟：再短的通知只会在用户读完上一句之前响起。 */
    const val MIN_MINUTES: Int = 1

    /** 最长 24 小时：更远的事请用工作流（每天/每周/间隔）。 */
    const val MAX_MINUTES: Int = 24 * 60

    /** 到点继续时送进对话的用户消息（与自动续跑同一句话）。 */
    const val PROMPT: String = "继续"

    /** 缺省通知标题（没给 note 时）。 */
    const val DEFAULT_NAME: String = "稍后继续"

    /** 把分钟数夹进 1..1440（负数/0 当成 1，离谱大值当成 1 天）。 */
    fun clampMinutes(raw: Int): Int = raw.coerceIn(MIN_MINUTES, MAX_MINUTES)

    /** 到点时刻 = 现在 + 夹紧后的分钟数（毫秒）。 */
    fun dueAt(now: Long, minutes: Int): Long = now + clampMinutes(minutes) * 60_000L

    /** 人类可读的等待时长（回复里说给用户听的）。 */
    fun describe(minutes: Int): String {
        val m = clampMinutes(minutes)
        return if (m >= 60 && m % 60 == 0) "${m / 60} 小时" else "$m 分钟"
    }
}
