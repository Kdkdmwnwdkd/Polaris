package com.beichen.polaris.core.agent

/**
 * 「人机接力」的纯规则与文案（总表 §11.19.2 ②）。
 *
 * 与 [RelayBroker] 分开：broker 管挂起与裁决（要协程），本对象管**说得对不对**——
 * 参数校验与四种结局的文案。全是纯字符串，JVM 单测与 harness 可以直接测。
 *
 * ## 文案里最要紧的两句
 *
 * 1. **交回之后**：`先看一眼当前屏幕再继续`。用户刚做完一段活，屏幕早不是模型上次
 *    看到的那个页面；不提醒的话模型会拿着旧画面推理下一步。
 * 2. **超时之后**：`不要自己继续`。与 `ask_user` 的超时口径相反——`ask_user` 可以
 *    「按默认假设继续」，接力不行：那一步只有人能确认，用户没回来就说明那一步没做。
 *    让它「按假设继续」等于对着一张没填的验证码页往下点。
 */
object Relay {

    /** `need` 上限：卡片是给人扫一眼的，超过这个长度就不是一句话了。 */
    const val MAX_NEED = 200

    /** `doing` / `then` 上限：同上，各一句话。 */
    const val MAX_SIDE = 120

    /** 等用户接手的最长时间（秒）。比 ask_user 的 180 长：用户可能要去另一个 App 操作。 */
    const val DEFAULT_TIMEOUT_SEC = 300

    /**
     * 校验入参。返回 null 表示通过；否则是给模型看的拒绝理由。
     *
     * 只有 `need` 必填——`doing` 可以空（还没做什么时），`then` 可以空（模型可以
     * 交回后自己再决定）。不为了「参数齐全」逼模型编两句。
     */
    fun validate(doing: String, need: String, then: String): String? = when {
        need.isBlank() -> "缺少 need：要写清楚请用户做什么"
        need.length > MAX_NEED -> "need 太长（${need.length} 字，上限 $MAX_NEED）"
        doing.length > MAX_SIDE -> "doing 太长（${doing.length} 字，上限 $MAX_SIDE）"
        then.length > MAX_SIDE -> "then 太长（${then.length} 字，上限 $MAX_SIDE）"
        else -> null
    }

    /** 用户点「交回」后返回给模型的那句话。 */
    fun handedBack(): String =
        "用户已接手并交回执行权。先看一眼当前屏幕再继续；已经做完的步骤不要重做。"

    /** 超时。必须明说「不要自己继续」，否则模型会按假设往下走。 */
    fun timeout(sec: Int): String =
        "用户 $sec 秒内没有交回——这一步只有人能做，不要自己继续。" +
            "请停下来说明任务停在哪、还需要用户做什么。"

    /** 并发提交。 */
    fun busy(): String = "已有一张交接卡在等用户，等它交回后再提交。"

    /** 运行被停止。 */
    fun cancelled(): String = "本次运行已停止，交接取消。不要继续这一步。"
}
