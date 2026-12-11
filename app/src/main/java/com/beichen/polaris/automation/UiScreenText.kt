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
     * @param pkgLabel 前台应用名（「微信」）；拿不到时为空串。只进日志，不参与判定
     */
    data class Snapshot(
        val text: String,
        val pkg: String,
        val fromCache: Boolean,
        val ageMs: Long,
        val pkgLabel: String = "",
    ) {
        /**
         * 日志里的一格「前台」。
         *
         * 直接打包名（`com.tencent.mm`）只有开发看得懂；打应用名（`微信`）用户
         * 一眼能确认「读的是不是那一屏」。两个都给，中间用括号，排查时既能看懂
         * 也能拿去 grep。
         */
        fun describeForeground(): String = when {
            pkg.isEmpty() -> "?"
            pkgLabel.isEmpty() -> pkg
            else -> "$pkgLabel($pkg)"
        }
    }

    @Volatile
    private var cached: String = ""

    /** 与 [cached] 同源的前台包名。缓存写入方（`ui_tree`）不提供包名时留空，宁可不知道也不猜。 */
    @Volatile
    private var cachedPkg: String = ""

    /** 与 [cachedPkg] 同源的应用名，只用于日志。 */
    @Volatile
    private var cachedPkgLabel: String = ""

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
            return Snapshot(hit, cachedPkg, fromCache = true, ageMs = age, pkgLabel = cachedPkgLabel)
        }
        // 无障碍节点遍历要在主线程做——与 `UiTreeTool` 的 `getFreshUiTreeSnapshot` 一致。
        // 这里用不带等待的 `getUiTreeSnapshot`：审批只在点击前判一次，等不到新窗口也无所谓，
        // 判不准就按普通点击走（宁可少问一次，不要为判高危把点击拖慢 1.5 秒）。
        val snap = withContext(Dispatchers.Main) { read() }
        if (snap.text.isNotEmpty()) {
            cached = snap.text
            cachedPkg = snap.pkg
            cachedPkgLabel = snap.pkgLabel
            cachedAt = now
        }
        return snap
    }

    /**
     * 由 `ui_tree` 主动写入：它刚读过整棵树，没必要为下一次点击再读一遍。
     *
     * 传的是工具拿到的 snapshot.json，字段与 [FIELD] 一致。
     *
     * @param pkg 读这一屏时的前台包名。真树路径拿不到（[AgentAccessibilityService.UiTreeSnapshot]
     *   不含包名），由调用方决定：不传则回落到 [DeviceContextStore] 的**新鲜**前台记录
     *   （窗口切换事件驱动，MEIZU 20 那类树为空的机器只有这一条路）；回落也没有就留空。
     */
    fun remember(snapshotJson: String, pkg: String = DeviceContextStore.foregroundPackageFresh()) {
        val text = extract(snapshotJson)
        if (text.isNotEmpty()) {
            cached = text
            cachedPkg = pkg
            cachedPkgLabel = if (pkg.isEmpty()) "" else DeviceContextStore.foregroundLabelFresh()
            cachedAt = System.currentTimeMillis()
        }
    }

    /** 动作执行后调用：屏幕已经变了，旧文本不能再用于判断。 */
    fun invalidate() {
        cached = ""
        cachedPkg = ""
        cachedPkgLabel = ""
        cachedAt = 0L
    }

    /**
     * 清空缓存（harness / 诊断用）。
     *
     * 缓存是「上一屏的文字」，跨用例复用会让下一个用例按别人的屏幕判高危，
     * 失败点出现在错误的测试里。这里只清内存，不碰任何文件与偏好。
     */
    fun reset() = invalidate()

    /**
     * 包名取哪一个：树根优先，其次窗口事件记下的新鲜前台。
     *
     * 树根是最准的（就是这一屏的根窗口），但它**经常没有**：MEIZU 20 上无障碍树
     * 常年为空，`rootInActiveWindow` 是 null，于是日志只能写 `前台=?`。
     * 窗口切换事件那条路不依赖树，能补上这个缺口；补的前提是记录还新鲜
     * （见 [DeviceContextStore.foregroundPackageFresh]）。
     *
     * 纯函数、无 Android 依赖，JVM 单测可直接断言。
     */
    internal fun pickPkg(rootPkg: String?, fallbackPkg: String?): String {
        val root = rootPkg?.trim().orEmpty()
        if (root.isNotEmpty()) return root
        return fallbackPkg?.trim().orEmpty()
    }

    /**
     * @return 文本、前台包名与应用名。三样都可能是空串——读不到就是读不到，不编。
     */
    private fun read(): Snapshot {
        val svc = AutomationBridge.service ?: return Snapshot("", "", false, 0L)
        return runCatching {
            // 先抓文本（内部会取一次根节点并自行回收），再单独取一次根节点拿包名。
            // 顺序不能反：先 recycle 再读树，等于赌「系统每次都给新实例」——
            // 赌输了就是整条判定链抛异常、第 2 档退回 BLIND，每次点击都弹窗。
            val text = extract(svc.getUiTreeSnapshot().json)
            val root = svc.rootInActiveWindow
            val rootPkg = root?.packageName?.toString().orEmpty()
            runCatching { root?.recycle() }

            val fallbackPkg = DeviceContextStore.foregroundPackageFresh()
            val pkg = pickPkg(rootPkg, fallbackPkg)
            val label = when {
                pkg.isEmpty() -> ""
                // 回落来的包名与 store 同源，应用名直接从 store 取，省一次 PackageManager 查询
                pkg == fallbackPkg -> DeviceContextStore.foregroundLabelFresh()
                else -> appLabel(svc, pkg)
            }
            Snapshot(text, pkg, fromCache = false, ageMs = 0L, pkgLabel = label)
        }.getOrDefault(Snapshot("", "", false, 0L))
    }

    /** 包名 → 应用名；查不到就空串（日志里只剩包名，不影响判定）。 */
    private fun appLabel(
        svc: android.accessibilityservice.AccessibilityService,
        pkg: String
    ): String = runCatching {
        val pm = svc.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault("")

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
