package com.beichen.polaris.core.agent

/**
 * §11.17.4 (3) 运行进度上系统通知——通知的状态、文案与节拍的唯一判定。
 *
 * 为什么只做「标准通知」而不碰厂商灵动岛 API：小米超级岛 / ColorOS 流体云 / MagicOS
 * 胶囊都要厂商白名单与私有接口，公开 SDK 里没有、第三方 App 签名也过不了白名单。
 * 标准通知是唯一在「任何一台安卓机上都成立」的路径：不支持胶囊的系统把它落在通知栏
 * 与锁屏，支持把标准进度通知接管的系统由系统自己决定展示形态——我们不假装能指定。
 *
 * 三条口径各对一种「不报错、只是让人看错」的坏法：
 *  - **没有总步数就不编百分比**：通知只上不确定进度（系统自己转圈），不写「37%」——
 *    那个数字只能靠猜，进度条走到一半停下来时用户会拿它判断「快好了」。
 *  - **等用户确认时停转**：与 §11.17.4 (1) 光带同一个语义——等待不是还在动；
 *    转着圈的「等你确认」看着像它还在跑，用户会继续等而不是去点。
 *  - **不带任务内容**：锁屏默认展示通知正文（审计 F18 同一条）——通知里只说
 *    「已进行几分钟」与状态，用户的任务原话、对话标题、工具参数一概不进通知。
 *
 * 纯规则：零 Android、零依赖、零 import、无状态。
 */
object ProgressNote {

    /** 通知三态：OFF 撤下 / RUNNING 转圈在跑 / WAITING 停转等用户。 */
    enum class State { OFF, RUNNING, WAITING }

    /** 时间粒度：一分钟换一次文字，不每秒改通知（系统会限流，也耗电）。 */
    const val MINUTE_MS = 60_000L

    /** 刷新间隔下限：到分钟边界附近不忙等（至少睡半秒）。 */
    const val MIN_DELAY_MS = 500L

    /** 没在跑一律 OFF——等待标记残留不占通知栏（与光带同一条）。 */
    fun stateOf(running: Boolean, waitingForUser: Boolean): State = when {
        !running -> State.OFF
        waitingForUser -> State.WAITING
        else -> State.RUNNING
    }

    /** 通知标题：只写状态，不写任务内容（锁屏可见）。 */
    fun title(state: State): String = when (state) {
        State.OFF -> ""
        State.RUNNING -> "北辰正在操作"
        State.WAITING -> "北辰在等你"
    }

    /** 通知正文：RUNNING 说过了几分钟，WAITING 说在等什么；OFF 不发。 */
    fun text(state: State, elapsedMs: Long): String = when (state) {
        State.OFF -> ""
        State.RUNNING -> {
            val m = minutesOf(elapsedMs)
            if (m <= 0L) "刚起步 · 点这里查看" else "已进行 $m 分钟 · 点这里查看"
        }
        State.WAITING -> "等你确认一下 · 点这里回到对话"
    }

    /** 已进行几分钟：负耗时（时钟回拨）按 0；差 1 毫秒不满一分钟不算。 */
    fun minutesOf(elapsedMs: Long): Long = if (elapsedMs <= 0L) 0L else elapsedMs / MINUTE_MS

    /** 进度条转不转：只在 RUNNING 转；WAITING 停住（不假装还在动）。 */
    fun spinning(state: State): Boolean = state == State.RUNNING

    /** 是否常驻（不可划掉）：非 OFF 常驻，OFF 撤下。 */
    fun ongoing(state: State): Boolean = state != State.OFF

    /** 是否需要按分钟刷新文字：WAITING 的句子不随时间变，不设唤醒（省电）。 */
    fun needsTicker(state: State): Boolean = state == State.RUNNING

    /** 距下一次换字的等待：到下一个整分钟边界，且不短于 [MIN_DELAY_MS]；负耗时按整分钟。 */
    fun refreshDelayMs(elapsedMs: Long): Long {
        if (elapsedMs < 0L) return MINUTE_MS
        val rem = MINUTE_MS - elapsedMs % MINUTE_MS
        return if (rem < MIN_DELAY_MS) MIN_DELAY_MS else rem
    }

    /** 只有状态或文字真的变了才重发通知（同一条反复 notify 会被系统限流）。 */
    fun changed(prevState: State?, prevText: String, nextState: State, nextText: String): Boolean =
        prevState != nextState || prevText != nextText
}
