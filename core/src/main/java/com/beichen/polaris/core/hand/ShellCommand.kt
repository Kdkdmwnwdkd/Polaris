package com.beichen.polaris.core.hand

/**
 * 「调试通道那只手」怎么把 [HandAction] 翻成一条 shell 命令。
 *
 * ## 为什么命令生成必须在 seam 里、不能留在工具里
 *
 * 修前，每个工具自己写 `shizukuCommand = { "input tap $x $y" }`。这看着只省了几行，
 * 但它把「这只手支持哪些动作」藏进了 5 个工具的 lambda 里：
 *
 *  - 想知道「shell 这只手能不能做长按」，得把 5 个文件都读一遍；
 *  - 官方口子（AppFunction）开了之后，同一个动作的第二种命令写法又要分布在 5 处；
 *  - 最容易漏的是**能不能做**这件事——`input text 你好` 会被系统静默丢弃，
 *    而工具自己写命令时，没有任何一处集中回答「这条命令有意义吗」。
 *
 * 收进这里之后，[HandRouter] 判「该不该做」，本文件答「怎么做」，
 * 工具只剩一句 `action = HandAction.Tap(x, y)`。
 *
 * 纯函数、零 `android.*`，全部可在 JVM 上断言。
 */
object ShellCommand {

    /**
     * 把一个动作翻成调试通道的命令；**null 表示这只手做不了这个动作**。
     *
     * 返回 null 而不是抛异常，是因为调用方（`runOnService`）本来就要处理
     * 「无障碍失败 → 试试 shell」的回落，null 正好表示「没有这条回路」。
     * 抛异常会让「这个动作没有兜底」看起来像「兜底本身出错了」。
     */
    fun of(action: HandAction): String? = when (action) {
        is HandAction.Tap -> "input tap ${action.x} ${action.y}"

        // 长按在 `input` 里没有独立命令，等价写法是起止点相同、带时长的一次滑动。
        is HandAction.LongPress -> "input swipe ${action.x} ${action.y} ${action.x} ${action.y} ${action.durationMs}"

        is HandAction.Swipe ->
            "input swipe ${action.fromX} ${action.fromY} ${action.toX} ${action.toY} ${action.durationMs}"

        is HandAction.TypeText ->
            // 非 ASCII 一律 null：不是「写得不好看」，是系统**静默丢弃**。
            // 给一条注定不生效的命令，界面不会变，回执会判成「点了没反应」，
            // 把「这条路输不了中文」伪装成「你点错了」——比拒绝更坏。
            if (HandRouter.isShellTypeable(action.text)) "input text ${escape(action.text)}" else null

        is HandAction.Key -> keyCodeFor(action.key)?.let { "input keyevent $it" }

        // 读树 / 按节点点需要能读界面，`input` 没有查找能力。
        is HandAction.TapNode, HandAction.ReadTree -> null
    }

    /**
     * 系统键名 → keyevent 码。不认识的返回 null（上层会据此回一句「仅支持 home/back/recent」）。
     *
     * 别名（`recents` / `overview`）照收：模型写 `overview` 是常有的事，
     * 它表达的是同一个意图，拒掉只会多一次往返。
     */
    fun keyCodeFor(key: String): String? = when (key.lowercase()) {
        "home" -> "KEYCODE_HOME"
        "back" -> "KEYCODE_BACK"
        "recent", "recents", "overview" -> "KEYCODE_APP_SWITCH"
        else -> null
    }

    /**
     * `input text` 的转义：空格固定转 `%s`（`input` 命令的约定），
     * 单引号按 shell 单引号规则处理，保证文本原样送进输入框。
     *
     * 顺序不能换：先处理反斜杠，再处理单引号，最后把空格换成 `%s`——
     * 反过来会把 `'` 替换出来的反斜杠再翻倍一次。
     */
    fun escape(raw: String): String {
        val escaped = raw
            .replace("\\", "\\\\")
            .replace("'", "'\\''")
            .replace(" ", "%s")
        return "'$escaped'"
    }
}
