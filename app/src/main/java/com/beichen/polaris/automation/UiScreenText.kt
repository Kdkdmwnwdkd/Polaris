package com.beichen.polaris.automation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 当前屏幕的可见文本，供审批层判「这一次点击是不是高危」（第 2 档「危险必问」）。
 *
 * ## 为什么需要读屏
 *
 * `ui_tap` 的参数只有 x/y 坐标。「这一步是转账」这件事，从调用本身看不出来；
 * 能看出来的只有点之前那一屏写着什么。判据只能是屏幕内容。
 *
 * ## 为什么带缓存
 *
 * 典型回合是 `ui_tree → ui_tap`，读屏本来就已经做过一次。8 秒内复用同一份文本，
 * 常见路径零额外开销；只有模型没读屏直接点（坐标来自上一轮记忆）时才真读一次。
 *
 * 缓存时间不能太长：用户可能在这 8 秒里翻到了转账页。取 8 秒是因为一次
 * 界面动作的组合（读树 → 点 → 再读）通常在这个量级内，且超过它就该重新看。
 *
 * ## 为什么还要报告「这份文本从哪来」（2026-12-01）
 *
 * 真机上出过一次「点了转账按钮没弹审批」。事后查日志，只知道那一刻读屏了，
 * 却不知道三件最要紧的事：读到了多少字、是不是吃了上一屏的缓存、读的是微信
 * 还是浮在上面的输入法。判定不给证据，事后只能猜，猜完还得再发一版调试包。
 *
 * 所以 [snapshot] 连同来源一起交出来（缓存年龄、前台包名），一次点击一行日志
 * 就能回答上面三个问题。这也是 [Snapshot] 存在的唯一理由——`current()` 的
 * 语义一个字没变。
 */
object UiScreenText {

    /** 缓存有效期。见类注释「为什么带缓存」。 */
    private const val TTL_MS = 8_000L

    /** 只取前这么多字符参与匹配：高危词都在标题/按钮上，长文尾部没有判别价值。 */
    private const val MAX_CHARS = 20_000

    /**
     * 一次读屏的结果，以及它是怎么来的（诊断用，不参与判定）。
     *
     * @param text 可见文本；空串 = 没读到
     * @param pkg 读到这一屏时前台窗口的包名；空串 = 不知道（缓存由 `ui_tree` 写入时没有包名）
     * @param fromCache 是否命中 8 秒缓存
     * @param ageMs 缓存年龄（毫秒）；[fromCache] 为 false 时无意义
     */
    data class Snapshot(
        val text: String,
        val pkg: String,
        val fromCache: Boolean,
        val ageMs: Long,
    )

    @Volatile
    private var cached: String = ""

    /** 与 [cached] 同源的前台包名。缓存写入方（`ui_tree`）不提供包名时留空，宁可不知道也不猜。 */
    @Volatile
    private var cachedPkg: String = ""

    @Volatile
    private var cachedAt: Long = 0L

    /** 从 `{"text":"…","desc":"…"}` 里抽文本。字段名与 `AgentAccessibilityService.traverse` 一致。 */
    private val FIELD = Regex("\"(?:text|desc)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

    /**
     * 当前屏幕文本。拿不到（无障碍未连接 / 读失败）时返回空串——调用方按「未知」处理，
     * 即不升级为高危，保持原有档位行为。这里刻意不返回错误：读屏失败不该让点击失败。
     */
    suspend fun current(): String = snapshot().text

    /**
     * 同 [current]，但把「这份文本从哪来」一并交出来。
     *
     * 判定逻辑只该看 [Snapshot.text]；其余字段只进日志。分成两个函数而不是让
     * `current()` 改签名，是因为它还有别的调用方，而它们不关心来源。
     */
    suspend fun snapshot(): Snapshot {
        val now = System.currentTimeMillis()
        val hit = cached
        val age = now - cachedAt
        if (hit.isNotEmpty() && age < TTL_MS) {
            return Snapshot(hit, cachedPkg, fromCache = true, ageMs = age)
        }
        // 无障碍节点遍历要在主线程做——与 `UiTreeTool` 的 `getFreshUiTreeSnapshot` 一致。
        // 这里用不带等待的 `getUiTreeSnapshot`：审批只在点击前判一次，等不到新窗口也无所谓，
        // 判不准就按普通点击走（宁可少问一次，不要为判高危把点击拖慢 1.5 秒）。
        val (text, pkg) = withContext(Dispatchers.Main) { read() }
        if (text.isNotEmpty()) {
            cached = text
            cachedPkg = pkg
            cachedAt = now
        }
        return Snapshot(text, pkg, fromCache = false, ageMs = 0L)
    }

    /**
     * 由 `ui_tree` 主动写入：它刚读过整棵树，没必要为下一次点击再读一遍。
     *
     * 传的是工具拿到的 snapshot.json，字段与 [FIELD] 一致。
     *
     * 这里不传包名——调用方没给。所以要把 [cachedPkg] 清空：
     * 留着上一屏的包名，日志会写成「读的是微信」而文本其实是别的应用，比不知道更坏。
     */
    fun remember(snapshotJson: String) {
        val text = extract(snapshotJson)
        if (text.isNotEmpty()) {
            cached = text
            cachedPkg = ""
            cachedAt = System.currentTimeMillis()
        }
    }

    /** 动作执行后调用：屏幕已经变了，旧文本不能再用于判断。 */
    fun invalidate() {
        cached = ""
        cachedPkg = ""
        cachedAt = 0L
    }

    /**
     * 清空缓存（harness / 诊断用）。
     *
     * 缓存是「上一屏的文字」，跨用例复用会让下一个用例按别人的屏幕判高危，
     * 失败点出现在错误的测试里。这里只清内存，不碰任何文件与偏好。
     */
    fun reset() = invalidate()

    /** @return 抽出的文本 与 前台包名（拿不到根节点时为空串） */
    private fun read(): Pair<String, String> {
        val svc = AutomationBridge.service ?: return "" to ""
        return runCatching {
            val root = svc.rootInActiveWindow
            extract(svc.getUiTreeSnapshot().json) to root?.packageName?.toString().orEmpty()
        }.getOrDefault("" to "")
    }

    private fun extract(json: String): String {
        if (json.isEmpty()) return ""
        val sb = StringBuilder(minOf(json.length, MAX_CHARS))
        for (m in FIELD.findAll(json)) {
            val v = m.groupValues[1]
            if (v.isEmpty()) continue
            sb.append(v).append(' ')
            if (sb.length >= MAX_CHARS) break
        }
        return sb.toString()
    }
}
