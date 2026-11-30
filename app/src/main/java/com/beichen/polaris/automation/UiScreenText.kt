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
 */
object UiScreenText {

    /** 缓存有效期。见类注释「为什么带缓存」。 */
    private const val TTL_MS = 8_000L

    /** 只取前这么多字符参与匹配：高危词都在标题/按钮上，长文尾部没有判别价值。 */
    private const val MAX_CHARS = 20_000

    @Volatile
    private var cached: String = ""

    @Volatile
    private var cachedAt: Long = 0L

    /** 从 `{"text":"…","desc":"…"}` 里抽文本。字段名与 `AgentAccessibilityService.traverse` 一致。 */
    private val FIELD = Regex("\"(?:text|desc)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

    /**
     * 当前屏幕文本。拿不到（无障碍未连接 / 读失败）时返回空串——调用方按「未知」处理，
     * 即不升级为高危，保持原有档位行为。这里刻意不返回错误：读屏失败不该让点击失败。
     */
    suspend fun current(): String {
        val fresh = System.currentTimeMillis()
        val hit = cached
        if (hit.isNotEmpty() && fresh - cachedAt < TTL_MS) return hit
        // 无障碍节点遍历要在主线程做——与 `UiTreeTool` 的 `getFreshUiTreeSnapshot` 一致。
        // 这里用不带等待的 `getUiTreeSnapshot`：审批只在点击前判一次，等不到新窗口也无所谓，
        // 判不准就按普通点击走（宁可少问一次，不要为判高危把点击拖慢 1.5 秒）。
        val text = withContext(Dispatchers.Main) { read() }
        if (text.isNotEmpty()) {
            cached = text
            cachedAt = fresh
        }
        return text
    }

    /**
     * 由 `ui_tree` 主动写入：它刚读过整棵树，没必要为下一次点击再读一遍。
     *
     * 传的是工具拿到的 snapshot.json，字段与 [FIELD] 一致。
     */
    fun remember(snapshotJson: String) {
        val text = extract(snapshotJson)
        if (text.isNotEmpty()) {
            cached = text
            cachedAt = System.currentTimeMillis()
        }
    }

    /** 动作执行后调用：屏幕已经变了，旧文本不能再用于判断。 */
    fun invalidate() {
        cached = ""
        cachedAt = 0L
    }

    /**
     * 清空缓存（harness / 诊断用）。
     *
     * 缓存是「上一屏的文字」，跨用例复用会让下一个用例按别人的屏幕判高危，
     * 失败点出现在错误的测试里。这里只清内存，不碰任何文件与偏好。
     */
    fun reset() = invalidate()

    private fun read(): String {
        val svc = AutomationBridge.service ?: return ""
        return runCatching { extract(svc.getUiTreeSnapshot().json) }.getOrDefault("")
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
