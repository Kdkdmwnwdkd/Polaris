package com.beichen.polaris.automation

import android.content.Context
import android.content.pm.PackageManager
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.delay

/**
 * 设备上下文聚合（L4 主动感知层）。
 *
 * 由两个系统服务实时喂数据，再统一向对话层（LLM）暴露“当前手机在干什么”的快照：
 *  - [AgentAccessibilityService]：窗口切换时写入前台应用包名/应用名
 *  - [AgentNotificationListener]：收到新通知时写入最近通知摘要
 *
 * 设计原则（净室原创、最小权限）：
 *  - **通知只收来源与时间，不收正文**（审计 F11）——这一层的东西会被自动拼进每一次
 *    模型请求，放正文进来等于开了条不问自取的通道。要正文走 `device_notifications`，
 *    那条路有审批。
 *  - 通知只保留最近 12 条元信息，前台应用只保留最近一个；
 *  - 所有写操作都在系统回调线程之外做轻量只读（PackageManager 转应用名），失败静默降级。
 */
object DeviceContextStore {

    /**
     * 启动后前台确认的最长等待（毫秒，W-7 P0-2）。
     *
     * 取 3 秒的理由：
     * 3s 覆盖「慢启动」应用的窗口切换，又不让调用方干等过久。
     */
    private const val LAUNCH_CONFIRM_TIMEOUT_MS = 3_000L

    /** 前台确认的轮询间隔（毫秒）：250ms 足够快地发现窗口切换，开销可忽略。 */
    private const val LAUNCH_CONFIRM_POLL_MS = 250L

    /**
     * 前台记录可以「拿来当证据」的最长时间。
     *
     * 窗口切换事件在少数 ROM 上会丢（省电策略、服务被掐、系统弹窗抢焦点），
     * 于是 [foregroundPackage] 会停在几分钟前的应用上。把它当「当前前台」
     * 写进审批日志，比写「不知道」更坏——看起来有证据，其实是旧的。
     * 60 秒覆盖一次界面操作的正常节奏（读树 → 点 → 再读），超过就宁可不知道。
     */
    private const val FOREGROUND_FRESH_MS = 60_000L

    @Volatile private var foregroundPackage: String = ""
    @Volatile private var foregroundLabel: String = ""

    /**
     * 与 [foregroundPackage] 同一次窗口事件的 Activity 类名（页面特征用）。
     * 空串 = 不知道；页面段随之省略，键退回 App 级。
     */
    @Volatile private var foregroundClass: String = ""

    /** 记录写入时刻（`System.nanoTime` 毫秒，纯 JVM 可用，改时区不影响）。 */
    @Volatile private var foregroundAt: Long = 0L
    /**
     * 最近通知的**元信息**（来源 + 时间），**不含正文**——审计 F11。
     *
     * 修前这里存的是「应用名 - 标题：正文」整串，而 [DeviceContext.toPrompt] 的结果
     * 会在每条用户消息里自动拼进模型请求。于是「读通知要授权」是假的：模型根本不用
     * 调 `device_notifications`，正文自己就来了，而且每条新通知推一次。
     *
     * 现在这一层从类型上就装不下正文（[NotificationSummary] 没有 content 字段）。
     * 要正文走 `device_notifications`，走审批。
     */
    private val recentNotifs = ConcurrentLinkedQueue<NotificationSummary>()

    /**
     * 保留条数。取 12 而非 8：聚合后只剩「哪些应用在推」，8 条若来自同一个应用
     * 就只能显示 1 个来源，信息量太低；12 条在典型的「三五个应用来回推」场景下
     * 足够铺开，同时仍是一屏装得下的量级。
     */
    private const val MAX_NOTIFS = 12

    /**
     * 无障碍服务在窗口切换时调用：记录当前前台应用与所在页面（§11.21.2 页面特征）。
     *
     * @param className 窗口事件里的类名（通常是 Activity 全限定名）。可空——
     *   `TYPE_WINDOWS_CHANGED`（键盘弹出、Toast、对话框出现）常常只给包名。
     *   归一与过滤在 `PitPage` 里，这里只负责**原样**记下来。
     */
    fun updateForeground(context: Context, packageName: String, className: String = "") {
        if (packageName.isBlank()) return
        val pkg = packageName.trim()
        foregroundClass = pickClass(foregroundPackage, pkg, foregroundClass, className)
        foregroundPackage = pkg
        foregroundLabel = try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) { pkg }
        foregroundAt = nowMs()
    }

    /**
     * 新窗口事件之后，页面类名该是什么。
     *
     * 两条规则，各防一种「键在两级之间来回跳」——那种坏法会让坑永远攒不到 3 次：
     *
     *  - **换了 App 就作废旧页面**。旧页面的类名配上新 App 的包名，会拼出一个
     *    根本不存在的键（`com.taobao.taobao/a:Pay/ui_tap#确认`）；事件带了类名就用新的，
     *    没带就留空（下一页的第一次失败记成 App 级，总比记到别人家好）。
     *  - **同一个 App 里事件没带类名就保留旧值**。键盘弹出、Toast、系统对话框都会发
     *    `TYPE_WINDOWS_CHANGED` 且 className 为空；此时页面没变，清空只会让同一页的
     *    下一个坑掉回 App 级——一半记录带页面、一半不带，进度条永远走不到头。
     *
     * 纯函数，JVM 单测直接断言。
     */
    internal fun pickClass(oldPkg: String, newPkg: String, oldClass: String, eventClass: String?): String {
        val incoming = eventClass?.trim().orEmpty()
        if (newPkg.trim() != oldPkg.trim()) return incoming
        return if (incoming.isNotEmpty()) incoming else oldClass
    }

    /**
     * 当前的**新鲜**前台包名；没有记录、或记录已超过 [FOREGROUND_FRESH_MS] 时为空串。
     *
     * 给 [UiScreenText] 的审批日志用：MEIZU 20 那类机器无障碍树常年为空，
     * `rootInActiveWindow` 是 null，包名只能从这里取；但取到的不许是「几分钟前
     * 那个应用」——宁可写 `前台=?`，也不要写一个会误导排查的旧名字。
     *
     * @param maxAgeMs 可接受的最大年龄（毫秒），默认 [FOREGROUND_FRESH_MS]；测试用
     */
    fun foregroundPackageFresh(maxAgeMs: Long = FOREGROUND_FRESH_MS): String {
        if (foregroundPackage.isEmpty()) return ""
        val age = nowMs() - foregroundAt
        return if (age in 0..maxAgeMs) foregroundPackage else ""
    }

    /**
     * 当前页面的 Activity 类名（**原始值**，归一交给 `PitPage`）。
     *
     * 与 [foregroundPackageFresh] **同一条新鲜度**：页面与包名必须来自同一次窗口事件。
     * 分开判会出现「三分钟前的页面名 + 刚才的包名」，拼出一个用户从没去过的位置键。
     */
    fun foregroundClassFresh(maxAgeMs: Long = FOREGROUND_FRESH_MS): String {
        if (foregroundPackageFresh(maxAgeMs).isEmpty()) return ""
        return foregroundClass
    }

    /** 与 [foregroundPackageFresh] 同源的应用名；包名不可信时一并返回空串。 */
    fun foregroundLabelFresh(maxAgeMs: Long = FOREGROUND_FRESH_MS): String {
        if (foregroundPackageFresh(maxAgeMs).isEmpty()) return ""
        return foregroundLabel
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * 这条窗口事件是不是输入法浮窗。
     *
     * 输入法的窗口同样会发 `TYPE_WINDOW_STATE_CHANGED`，包名是输入法自己。
     * 把它记成「前台」，审批日志就会在「微信转账页」写成「前台=搜狗输入法」——
     * 有值却错，比 `前台=?` 更难查：排查的人会以为点的时候用户已经切走了。
     *
     * 判据用三条互不依赖的特征，任一命中就算输入法：
     *  - 包名含 `inputmethod`（搜狗 / Gboard 的包名都带）；
     *  - 类名含 `InputMethod`，或含 `ImeService`（百度输入法的
     *    `com.baidu.input.ImeService` 是后者，包名里反而没有 inputmethod）；
     *  - 类名等于系统的 `SoftInputWindow`。
     *
     * 纯函数，JVM 单测可断言；宁可漏判（漏了只是回到旧行为）也不误杀正常应用。
     */
    internal fun isImeWindow(pkg: String, className: String?): Boolean {
        if (pkg.contains("inputmethod", ignoreCase = true)) return true
        val cls = className.orEmpty()
        return cls.contains("InputMethod", ignoreCase = true) ||
            cls.contains("ImeService", ignoreCase = true) ||
            cls == "android.inputmethodservice.SoftInputWindow"
    }

    /**
     * 通知监听服务在收到通知时调用：追加一条**元信息**。
     *
     * 入参刻意是 [NotificationSummary] 而不是 `String`：字符串可以是任何东西，
     * 下一个改这个文件的人很容易顺手把正文塞进来（修前就是这么写的）。类型上装不下，
     * 就没人能顺手塞进去——这是审计 F11 选择「不收集」而非「收集后过滤」的落点。
     */
    fun addNotification(summary: NotificationSummary) {
        recentNotifs.add(summary)
        while (recentNotifs.size > MAX_NOTIFS) recentNotifs.poll()
    }

    /** 清空前台应用与通知摘要（仅供 [com.beichen.polaris.AppGraph.resetAll] 与 harness）。 */
    fun reset() {
        foregroundPackage = ""
        foregroundLabel = ""
        foregroundClass = ""
        foregroundAt = 0L
        recentNotifs.clear()
    }

    /** 取一份不可变快照，供 UI 与对话层使用。 */
    fun snapshot(): DeviceContext = DeviceContext(
        foregroundPackage = foregroundPackage,
        foregroundLabel = foregroundLabel,
        recentNotifications = recentNotifs.toList().asReversed(),
        updatedAt = System.currentTimeMillis()
    )

    /**
     * 轮询等待 [targetPackage] 成为前台应用（W-7 P0-2：app_launch 启动后的前台确认）。
     *
     * 背景：`startActivity` 成功只代表「意图已发出」，窗口切换需要时间；启动后不确认
     * 前台，`ui_tree`（rootInActiveWindow）会读到旧窗口，模型误判「没打开」而放弃。
     * 本方法把「等到目标到前台」收敛为单一可复用入口，供 app_launch 调用。
     *
     * 计时语义：以**轮询预算**计时（累计已请求的休眠量，上限 [timeoutMs]）——行为确定、
     * 不依赖宿主机时钟，JVM harness 可用假 sleeper 毫秒级断言全部时序分支。
     *
     * 可注入性（JVM harness 可测）：[foregroundProvider] / [sleeper] 默认走真实
     * [snapshot] 与 [kotlinx.coroutines.delay]；harness 注入假 provider（按序返回
     * 模拟窗口切换）+ 假 sleeper（收集时延参数、不真睡）即可驱动全部分支。
     *
     * @param targetPackage 目标包名；空串直接返回 false（防空串误配）。
     * @param timeoutMs 最长等待毫秒（默认 [LAUNCH_CONFIRM_TIMEOUT_MS]）。
     * @param pollIntervalMs 轮询间隔毫秒（默认 [LAUNCH_CONFIRM_POLL_MS]）；**必须 > 0**，
     *   否则入口抛 IllegalArgumentException（W-7 审核 F2：非正间隔会使「间隔与剩余预算的
     *   较小值」恒 ≤0、waitedMs 永不增长 → 无限忙等，看门狗都杀不死）。
     * @return true = 已在 [timeoutMs] 内确认到前台；false = 超时仍未确认（或入参为空）。
     */
    suspend fun awaitForegroundPackage(
        targetPackage: String,
        timeoutMs: Long = LAUNCH_CONFIRM_TIMEOUT_MS,
        pollIntervalMs: Long = LAUNCH_CONFIRM_POLL_MS,
        foregroundProvider: () -> String = { snapshot().foregroundPackage },
        sleeper: suspend (Long) -> Unit = { delay(it) }
    ): Boolean {
        if (targetPackage.isEmpty()) return false
        // W-7 审核 F2：pollIntervalMs ≤ 0 时 sleepMs = minOf(pollIntervalMs,
        // timeoutMs - waitedMs) 恒 ≤0、waitedMs 永不增长 → 无限忙等。入口 fail-fast
        // 把调用方配错当场炸出来（不静默钳制——钳制会掩盖配错）。
        require(pollIntervalMs > 0) {
            "awaitForegroundPackage: pollIntervalMs 必须 > 0（收到 $pollIntervalMs）；" +
                "非正轮询间隔会使轮询预算永不推进，造成无限循环"
        }
        var waitedMs = 0L
        while (true) {
            if (foregroundProvider() == targetPackage) return true
            if (waitedMs >= timeoutMs) return false
            // 休眠量取「间隔与剩余预算的较小值」：既保持 250ms 的轮询节奏，
            // 又保证总等待不超过 timeoutMs（收尾那次可能不足一个间隔）。
            val sleepMs = minOf(pollIntervalMs, timeoutMs - waitedMs)
            sleeper(sleepMs)
            waitedMs += sleepMs
        }
    }
}

/**
 * 设备上下文是否已被无障碍服务喂过数据（W-7 P0-2 短路判据，**纯函数**）。
 *
 * 入参为 [DeviceContextStore.snapshot] 的 foregroundPackage：空白说明
 * [AgentAccessibilityService] 从未喂过（此时 ui_tree 同样不可用），启动后的
 * 沉降 + 前台确认无从谈起，调用方应短路返回、避免白等。抽成纯函数是为 JVM
 * harness 可对空白/非空白两种输入直接断言（无 Android 依赖）。
 */
internal fun deviceContextEverUpdated(foregroundPackage: String): Boolean =
    foregroundPackage.isNotBlank()
