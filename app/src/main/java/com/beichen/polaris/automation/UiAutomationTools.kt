package com.beichen.polaris.automation

import com.beichen.polaris.compensate.CompensationStore
import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.automation.shizuku.ShizukuShell
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.agent.OcrPseudoTree
import com.beichen.polaris.core.agent.SelfWindow
import com.beichen.polaris.core.agent.UiTreeWire
import com.beichen.polaris.core.hand.HandAction
import com.beichen.polaris.core.hand.ShellCommand
import com.beichen.polaris.core.pit.PitStamp
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 自动化工具组：把 AgentAccessibilityService 的能力包装成标准 AgentTool，
 * 注册进 ToolRegistry 后，LLM 即可通过 function calling 直接操作手机。
 *
 * 全部基于 AutomationBridge 做状态校验——服务未连接或总开关未开时直接返回错误提示，
 * 不会触发任何真实动作（总开关即安全阀）。动作执行统一切到主线程，
 * 因为 Accessibility API 在主线程调用最稳定。
 *
 * T02：全部返回统一契约 ToolResult{ok, code, message, hint, data}，失败 hint 必填。
 * T03：readOnly 标注——ui_tree 只读；ui_tap/ui_long_press/ui_swipe/ui_input/ui_key/ui_click
 * 均为写操作（真实改变屏幕状态），含任一写操作的批次整批串行。
 */

/**
 * 自身包名：无障碍在线时用服务真实包名；走调试通道时服务恰好不在线，退回常量。
 *
 * 常量与 `applicationId` 一致，且本项目刻意不区分 debug 包名（见 app/build.gradle 注释），
 * 所以这条兜底在两种变体上都成立。
 */
private fun ownPackageName(): String =
    AutomationBridge.service?.packageName ?: SelfWindow.FALLBACK_OWN_PACKAGE

private fun notReady(): ToolResult =
    ToolResult.fail(
        code = "service_not_ready",
        message = "自动化未启用：需要无障碍服务，或一条可用的调试通道（Shizuku / 无线调试）。",
        hint = "任选其一后重试：①「设置 → 自动化」开总开关并授予无障碍权限；" +
            "② 到「权限中心 → 调试通道」完成 Shizuku 授权；" +
            "③ 到「设置 → 调试通道」用配对码连一次无线调试（不需装任何 App）。" +
            "三条都不可用时再请用户手动操作，勿重复调用同一工具。"
    )

/**
 * 最近一次 `ui_tree` 的产出（P1-3 `ref` 复核用）。
 *
 * 只存一份、只在进程内存里：别名编号是「上次那张表」的编号，换一屏就作废——它本来
 * 就不是跨回合的持久身份，没必要也不该落盘。`ui_tree` 每次成功都覆盖它；被拦下来的
 * 调用（前台是北辰自己、敏感屏）调 [forget]，免得模型拿旧表去点新屏。
 */
internal object UiTreeRefs {
    @Volatile
    private var last: String = ""

    fun remember(json: String) {
        last = json
    }

    fun last(): String = last

    fun forget() {
        last = ""
    }
}

// 动作回执的常量与轮询逻辑见 ScreenChangeReceipt.kt（纯 Kotlin，JVM 可测）。
// 这里只留「怎么取指纹」——那部分离不开 AgentAccessibilityService。

/**
 * 界面指纹：无障碍树的 JSON 哈希。
 *
 * 为什么用整棵树的哈希而不是截图：截图要走 takeScreenshot + 编码，单次几十毫秒到几百毫秒，
 * 且要处理 RecyclerView 复用导致的像素抖动；树是现成的，一次遍历即可。
 *
 * 局限（写出来，不假装没有）：树里包含时间/倒计时文本，页面有动画时指纹会持续变化，
 * 此时「没变化」判不出来——表现为漏报，而不是误报。漏报的代价只是少一句提示，
 * 比误报（把有效动作说成没生效、诱导模型重试）安全。
 */
private fun AgentAccessibilityService.uiFingerprint(): Int =
    getUiTreeSnapshot().json.hashCode()

/** 在主线程调用服务方法，并把 Boolean 成败转成 ToolResult（统一契约）。 */
private suspend fun runOnService(
    okCode: String,
    okMsg: String,
    failCode: String,
    failMsg: String,
    hint: String,
    /**
     * 这个工具要做的事，用 [HandAction] 表达。
     *
     * 工具不再自己拼 input 命令（例如 `input tap x y`）：那会把「这只手支持哪些动作」散在 5 个文件里，
     * 而且将来加第三种手（AppFunction）时，每个 lambda 都要再改一次。
     * 命令怎么生成由 [ShellCommand] 一处回答；null/做不了的动作它会返回 null，
     * 这里据此回落到原来的失败提示（**做不到就如实失败**，不发注定无效的命令）。
     */
    action: HandAction? = null,
    /**
     * 动作回执（2026-11-18）：执行后等界面变化，没变就把结果码降级为 `<okCode>_no_effect`。
     *
     * 修前只看 `dispatchTap()` 的 Boolean——它代表**事件注入成功**，不代表界面响应。
     * 模型拿到「已点击」继续往下走，实际什么都没发生（坐标落在不可点区域、被弹窗遮挡、
     * 页面还没加载完），于是多一次 LLM 往返，还可能把同一个无效坐标再点一遍。
     * droidrun 与 Mobile-Agent-v3 都用「动作后比对屏幕」解决这件事；它们只能截图，
     * 我们有无障碍树，成本低一个数量级。
     */
    expectScreenChange: Boolean = true,
    block: suspend (AgentAccessibilityService) -> Boolean
): ToolResult {
    // 审批层已经用旧文本判过高危（读在 execute 之前），这里可以安全作废：
    // 动作之后屏幕变了，同一份文本不能再拿去判下一次点击。
    UiScreenText.invalidate()
    val svc = AutomationBridge.service
    if (!AutomationBridge.isReady() || svc == null) {
        return shizukuFallback(action, okCode, okMsg) ?: notReady()
    }
    return try {
        var ok = false
        var changed = false
        withContext(Dispatchers.Main) {
            // 指纹与动作必须在同一线程顺序执行：中间被别的协程插进来，
            // 「动作前」的指纹就可能已经包含动作结果，回执永远判定为「没变化」。
            val beforeSnap = svc.getUiTreeSnapshot()
            val before = beforeSnap.json.hashCode()
            // 动作前的这一屏：位置键在 ToolExecutor 里已经算过了（早于本函数），
            // 这里记下是为了「模型没先 ui_tree、直接连点两次」时第二次有指纹可用。
            PageStamp.remember(beforeSnap.rootPackage.orEmpty(), PitStamp.of(beforeSnap.json))
            // §11.20.5 补偿清单：动手之前先记下「点的是哪个按钮」。动作一发出这一屏就没了，
            // 而清单要的正是**点击那一刻**的文案。拿不到文字就不记（见 labelAt 注释）。
            CompensationStore.note(
                svc.filesDir,
                when (action) {
                    is HandAction.Tap -> svc.labelAt(action.x, action.y)
                    is HandAction.LongPress -> svc.labelAt(action.x, action.y)
                    else -> null
                }
            )
            ok = block(svc)
            if (ok && expectScreenChange) {
                changed = awaitFingerprintChange(before) { svc.uiFingerprint() }
            } else if (ok) {
                changed = true
            }
            // 动作后的这一屏：页面大概率已变，下一个动作若没重新读屏也要跟着新屏走。
            val afterSnap = svc.getUiTreeSnapshot()
            PageStamp.remember(afterSnap.rootPackage.orEmpty(), PitStamp.of(afterSnap.json))
        }
        when {
            !ok -> shizukuFallback(action, okCode, okMsg)
                ?: ToolResult.fail(code = failCode, message = failMsg, hint = hint)
            changed -> ToolResult.ok(code = okCode, message = okMsg)
            else -> ToolResult.ok(
                code = "${okCode}_no_effect",
                message = "$okMsg（界面未检测到变化）"
            ).copy(hint = NO_EFFECT_HINT)
        }
    } catch (c: CancellationException) {
        // 取消绝不是失败：`withContext(Dispatchers.Main)` 是挂起点，用户点「停止」时抛的就是它。
        // 一旦被下面的 catch (e: Exception) 吞掉，不但会记成「执行异常」，还会**再发一次
        // shizukuFallback**——取消之后还去动设备，比假失败更糟（见 AppControlTools 的 W-7 F1）。
        throw c
    } catch (e: Exception) {
        shizukuFallback(action, okCode, okMsg)
            ?: ToolResult.fail(
                code = "exception",
                message = "执行异常：${e.message}",
                hint = "确认自动化总开关与无障碍权限仍然有效，然后重试；持续失败请告知用户。"
            )
    }
}

/**
 * W-18：无障碍不可用时，用 Shizuku（uid 2000）的 `input` 命令完成同样的动作。
 *
 * 为什么值得做：系统或 ROM 常在息屏/重装后掐掉无障碍，而 Shizuku 仍活着；
 * 此时「点一下、滑一下」不该整条链路失败。反过来，读界面（ui_tree/ui_click 的查找）
 * 只能靠无障碍，所以不给它们兜底——**做不到就如实失败**。
 *
 * @return 成功返回结果；通道不可用或命令失败返回 null（调用方回落原错误）
 */
private suspend fun shizukuFallback(
    action: HandAction?,
    okCode: String,
    okMsg: String
): ToolResult? {
    val cmd = action?.let { ShellCommand.of(it) } ?: return null
    if (ShizukuShell.status() != ShizukuShell.Status.READY) return null
    val result = withContext(Dispatchers.IO) { ShizukuShell.exec(cmd) }
    return if (result.ok) {
        AgentLogger.i("UiAutomation", "无障碍不可用，已走调试通道：$cmd")
        ToolResult.ok(code = "${okCode}_via_shizuku", message = "$okMsg（无障碍不可用，已用调试通道 input 完成）")
    } else {
        null
    }
}

/**
 * 这段文本抛开无障碍、单靠调试通道送不送得进去（总表 §5.2）。
 *
 * 直接问「命令长什么样」而不是自己写一遍字符集：白名单只有
 * `HandRouter.isShellTypeable` 一份，包装只有 `ShellCommand.of` 一处。
 * 两处各写一遍就会漂移，而 `input text 你好` 的表现是**静默不输入**、不是报错，
 * 漂移之后没人会发现。
 */
private fun shellCanTypeInput(text: String): Boolean =
    ShellCommand.of(HandAction.TypeText(text)) != null

private fun intArg(args: JsonObject, key: String): Int? =
    args[key]?.primOrNull()?.contentOrNull?.toIntOrNull()

private fun strArg(args: JsonObject, key: String): String? =
    args[key]?.primOrNull()?.contentOrNull

/**
 * P1-2：真树读不到时的兜底——截一帧、OCR 出带坐标的文字，拼棵伪树。
 *
 * ## 兜的是什么
 *
 * 自绘界面（Flutter / 游戏 / 小程序 WebView / 部分 ROM 的隐私页）里
 * `rootInActiveWindow` 有值但遍历下来零个有效节点，`kept == 0`。
 * 原来这里只回一句「稍等片刻重新调用」——模型重试两次拿到两次空，就只能瞎点或问用户。
 * 而屏幕上有字，字的位置本身就是「哪里能点」。
 *
 * ## 为什么不是直接建议「用 ui_screenshot」
 *
 * 截图只对**视觉模型**有意义。用户挂的是文本模型（国内常见）时，一张 PNG 扔进上下文
 * 等于什么也没给。OCR 出的是文字 + 坐标，任何模型都能读、能点。
 *
 * @return null 表示「兜底也没东西可给」，调用方必须回落原来的提示，不许假装成功
 */
private suspend fun readPseudoTree(service: AgentAccessibilityService): ToolResult? {
    val started = android.os.SystemClock.elapsedRealtime()
    // 截图依赖无障碍（API 30+）。不满足就没什么可兜的——这条路走不通是事实，不要去猜。
    if (!canUseA11yScreenshot(AutomationBridge.isReady(), android.os.Build.VERSION.SDK_INT)) return null

    // 截图本身没有内建超时（回调靠系统，偶尔不回来）。不给它一个上限的话，
    // 一次「读取界面」会卡到用户点停止——比读不到更糟，因为用户无法判断是在干活还是死了。
    val shot = withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
        withContext(Dispatchers.Main) {
            runCatching { service.takeScreenshotViaA11y() }.getOrNull()
        }
    } ?: return null

    // 尺寸必须在 recycle 之前取走：位图回收后再访问 width 会抛 IllegalStateException，
    // 而这个异常会被外层 catch 吞成「读取界面失败」，把一次成功降级说成失败。
    val imageWidth = shot.width
    val imageHeight = shot.height
    val lines = try {
        OcrEngine.recognizeLines(shot)
    } finally {
        runCatching { shot.recycle() }
    }.orEmpty()

    val screen = service.resources.displayMetrics
    val pseudo = OcrPseudoTree.build(
        lines = lines,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        screenWidth = screen.widthPixels,
        screenHeight = screen.heightPixels
    ) ?: return null

    // 少于三条字更有可能是「页面正在过渡」（白屏、启动页、转场），而不是自绘界面。
    // 此时给伪树等于把上一屏的残影当成当前界面——模型会照着它点，且点得「很成功」。
    // 宁可回原来的「稍等再试」，也不给一份可能过期的地图。
    if (pseudo.kept < MIN_PSEUDO_NODES) {
        AgentLogger.i("UiTree", "OCR 兜底只有 ${pseudo.kept} 条文字，判为过渡态，不给伪树")
        return null
    }

    val cost = android.os.SystemClock.elapsedRealtime() - started
    AgentLogger.i("UiTree", "无障碍树无有效节点，已降级为 OCR 伪树：${pseudo.kept} 条，耗时 ${cost}ms")

    // 审批层判高危读的是 UiScreenText 的缓存（`ui_tap` 只有坐标，看不出点的是什么）。
    // 上面 `remember(snap.json)` 写进去的是**空树**——`kept == 0` 才会走到这里。
    // 不回写这一份，判定就读到 0 字，第 2 档按「看不见」处理，于是**每次点击都弹窗**：
    // 真机 MEIZU 20 上无障碍树常年 0 节点，全靠 OCR，症状就是「第 2 档和每点必问没区别」。
    // 伪树字段与真树一致（text/desc），extract 抽得出来。
    UiScreenText.remember(pseudo.json)
    UiTreeRefs.remember(pseudo.json)
    // OCR 伪树没有资源 id（id 恒为空串）：这一屏没有结构证据，必须清掉上一屏的指纹，
    // 否则点下去会用上一屏的键——把两屏并成一个坑，比不区分更误导。
    PageStamp.invalidate()

    val msg = buildString {
        append("无障碍树里没有有效节点（典型于自绘界面：小程序 / Flutter / 游戏 / RN 页面），")
        append("已改用截图 OCR 生成伪结构：${pseudo.kept} 条文字，bounds 是文字框（单位与 ui_tap 一致，像素）。")
        if (pseudo.dropped > 0) append("另有 ${pseudo.dropped} 条因超出上限未列出。")
        append("注意三点：")
        append("① 这里的界面只能用 ui_tap 按 bounds 中心坐标点——ui_click 依赖真实控件节点，本界面没有，调它必然失败；")
        append("② clickable 是按「该处有文字」推测的，不是实测值；")
        append("③ 文字可能被截断（末尾省略号），但仍按它的框中心点。")
    }
    return ToolResult.ok(code = "ui_tree_ok_ocr", message = msg, data = pseudo.json)
}

/** 低于这个条数不认为是「可读界面」，见 [readPseudoTree] 的过渡态判断。 */
private const val MIN_PSEUDO_NODES = 3

/**
 * 兜底路径的截图超时。
 *
 * 正常一次 100~300ms；给到 3 秒是为了包住低端机冷启动。超过就当作「这次兜不了」，
 * 回落原来的「稍等再试」——总比让 ui_tree 无声卡住好。
 */
private const val SCREENSHOT_TIMEOUT_MS = 3_000L

/* ------------------------------------------------------------------ */
/* ui_tree                                                             */
/* ------------------------------------------------------------------ */
class UiTreeTool : AgentTool {
    override val name = "ui_tree"
    override val description =
        "读取当前屏幕 UI 结构（紧凑 JSON 数组）。每条带 ref 别名（如 \"@3\"），含 text/desc/id/cls/bounds（left,top,right,bottom 像素）/clickable/scrollable/editable/checked；缺键即空串或 false（缺 clickable 即不可点）。ui_click 可传 ref=\"@3\"（点前复核，变了拒点并要重新 ui_tree）。每次操作后界面已变，需重新调用本工具；界面未变时不要重复调用。带 src=ocr 的是自绘界面画面文字：只能用 ui_tap 按 bounds 中心点，不要用 ui_click。"
    override val systemPrompt =
        "用 ui_tree 读屏，用 ui_tap/ui_long_press/ui_swipe/ui_input/ui_key/ui_click 操作手机——操控界面的唯一可行通道。坐标取自 ui_tree 的 bounds（left,top,right,bottom）；操作后重新调用，界面未变则不要重复读取。"
    override val parameters = JsonSchema.objectSchema()

    /** 只读：仅读取界面结构，无副作用。 */
    override val readOnly = true

    /**
     * 读屏 = 读隐私，必须经用户授权。
     *
     * 返回的 JSON 里是整屏文本（标题栏、聊天内容、输入框里的手机号、验证码），
     * 会原样进入模型上下文并随请求发往云端供应商。这跟 `ui_screenshot` 是同一件事，
     * 只是表现形式不同（结构 vs 像素）——目录里两者同归 `UI_SCREENSHOT` 组。
     *
     * 高频调用不会反复打扰：`ChatViewModel.requestApproval` 对本组有「本回合已批准」缓存，
     * 同一用户回合内第二次读屏直接放行；跨回合重置，新任务首次读屏仍问一次。
     */
    override val needsApproval = true

    override suspend fun execute(args: JsonObject): ToolResult {
        // App 级隐身（2026-12-02）：银行 / 支付 / 密码类应用里，整屏文本不给模型。
        // 放在最前面：调试通道（uiautomator dump）返回的也是同一屏内容，不能绕。
        SensitiveScreenGuard.blockIfSensitive(name)?.let { return it }
        val svc = AutomationBridge.service
        if (!AutomationBridge.isReady() || svc == null) {
            // W-50：无障碍不可用时改走调试通道（uiautomator dump）。
            // 这是「只开了无线调试/Shizuku」的用户能继续干活的关键——原先这里直接返回
            // notReady()，导致 ui_tree 不可用 → 模型不知道点哪 → 后续 tap 再能兜底也没用。
            val tree = ShellUiBackend.dumpTree()
                ?: return ToolResult.fail(
                    code = "service_not_ready",
                    message = "读取界面失败：无障碍服务未启用，调试通道（Shizuku / 无线调试）也不可用。",
                    // 服务在系统列表里叫「北辰 · 自动化」（AndroidManifest 的 service label）。
                    // 这里必须写这个确切名字：早前写的是内部代号，用户到设置里根本找不到。
                    hint = "任选其一：① 到系统「设置 → 无障碍」开启「北辰 · 自动化」服务；" +
                        "② 到「权限中心 → 调试通道」完成一次 Shizuku 授权（需已装 Shizuku）；" +
                        "③ 到「设置 → 调试通道」用配对码连一次无线调试（不需要装任何 App）。"
                )
            // §7 第 4 条：调试通道也会把北辰自己的界面 dump 出来，同口径拦掉。
            if (SelfWindow.isSelf(tree.rootPackage, ownPackageName())) {
                UiTreeRefs.forget()
                return ToolResult.ok(code = SelfWindow.CODE, message = SelfWindow.message(), data = "[]")
            }
            // 编码一次、处处复用：原来这里的 json() 被调了四次，每次都要重新遍历拼串。
            val treeJson = tree.json()
            return ToolResult.ok(
                code = "ui_tree_ok_via_debug",
                message = "已通过「${tree.channelLabel}」读取界面结构（${treeJson.length} 字符，保留 ${tree.kept} 个有效节点" +
                    (if (tree.filtered > 0) "，已过滤 ${tree.filtered} 个纯容器节点" else "") +
                    "）。该通道基于 uiautomator dump，比无障碍慢 1~2 秒；操作后请重新读取。",
                data = treeJson
            ).also {
                UiScreenText.remember(treeJson)
                PageStamp.remember(tree.rootPackage.orEmpty(), PitStamp.of(treeJson))
                UiTreeRefs.remember(treeJson)
            }
        }
        return try {
            // W-7 P1-1：用带陈旧窗口防护的新版抓取——刚切换窗口时根节点可能没跟上，
            // 会自动轮询等待（≤1.5s），避免模型拿到 [] 或 AgentKit 自己的界面。
            val snap = withContext(Dispatchers.Main) { svc.getFreshUiTreeSnapshot() }
            // §7 第 4 条：前台是北辰自己（用户刚在对话页说完话、还没切到目标应用时就调用
            // ui_tree），返回的整棵树都是我们自己的按钮。模型会照着点「新建对话」之类，
            // 而且它拿到的是**一份看起来完全正常的树**，不会察觉页面错了。
            // 这里不给节点，只给一句明确的下一步（ui_launch 目标应用）。
            if (SelfWindow.isSelf(snap.rootPackage, svc.packageName)) {
                UiTreeRefs.forget()
                return ToolResult.ok(code = SelfWindow.CODE, message = SelfWindow.message(), data = "[]")
            }
            // 审批层的高危判定要读这一份文本（ui_tap 只有坐标，看不出点的是什么）。
            // 在这里顺手缓存：模型几乎总是「先 ui_tree 再 ui_tap」，点击时就不用再读一遍。
            UiScreenText.remember(snap.json)
            // 这一屏的结构指纹（§11.21.8）：先「记住」再判空——kept==0 时 PitStamp.of 会
            // 返回空串并覆盖旧值，正好把上一屏的指纹清掉。
            PageStamp.remember(snap.rootPackage.orEmpty(), PitStamp.of(snap.json))
            // 这一份留给 ui_click 的 ref 复核用（P1-3）：它记的是「模型刚才看到的那张表」。
            UiTreeRefs.remember(snap.json)
            // P1-2：树里一个有效节点都没有 → 这多半是自绘界面，别再让模型「稍等重试」空转。
            // 走 OCR 兜底；兜不到（过渡态/截图不可用）就照原样返回空树提示。
            if (snap.kept == 0) readPseudoTree(svc)?.let { return it }
            val msg = buildString {
                append("已读取当前界面结构（${snap.json.length} 字符，保留 ${snap.kept} 个有效节点")
                if (snap.filtered > 0) append("，已过滤 ${snap.filtered} 个纯容器节点")
                append("）")
                if (snap.kept == 0) {
                    // kept=0 且没抛异常：要么界面真在切换中（启动应用/跳转后的过渡态），
                    // 要么前台画面里根本没有文字（纯图标/纯图形界面）。
                    append("。未读到可交互节点——可能界面正在切换（如刚打开新应用/页面），稍等片刻重新调用本工具；")
                    append("若持续为空，可先用 device_foreground_app 确认前台应用，或用 ui_screenshot 直接看屏幕。")
                }
            }
            ToolResult.ok(code = "ui_tree_ok", message = msg, data = snap.json)
        } catch (c: CancellationException) {
            throw c // 同上：withContext(Dispatchers.Main) 的取消不得吞成 ui_tree_error
        } catch (e: Exception) {
            // 读树本身抛异常时也值得兜一次：厂商 ROM 在自绘页上偶尔直接抛
            // （不是返回空，而是构造 Snapshot 时 NPE）。兜到了就正常返回伪树。
            readPseudoTree(svc) ?: ToolResult.fail(
                code = "ui_tree_error",
                message = "读取界面失败：${e.message}",
                hint = "确认无障碍服务在线；稍后重试或改用 ui_screenshot 看屏幕。"
            )
        }
    }
}

/* ------------------------------------------------------------------ */
/* ui_tap / ui_long_press                                             */
/* ------------------------------------------------------------------ */
class UiTapTool : AgentTool {
    override val name = "ui_tap"
    /** 危险操作：真实点击屏幕，执行前必须弹窗经用户审批（L10）。 */
    override val needsApproval = true
    override val description =
        "在 (x, y) 点击一次。坐标取 ui_tree 的 bounds 中心：(left+right)/2,(top+bottom)/2。" +
            "ui_click / ui_act 找不到时才用；带 label＝该处文案，坑图与审批才认得出按钮。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("x", "integer", "点击的 X 坐标（像素）"),
        JsonSchema.prop("y", "integer", "点击的 Y 坐标（像素）"),
        JsonSchema.prop("label", "string", "该处控件文案（可省）")
    )

    /** 写操作：真实点击屏幕，改变设备状态。 */
    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult {
        val x = intArg(args, "x")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 x",
                hint = "ui_tap 需要整数坐标 x/y（取自 ui_tree 的 bounds，格式 left,top,right,bottom）。"
            )
        val y = intArg(args, "y")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 y",
                hint = "ui_tap 需要整数坐标 x/y（取自 ui_tree 的 bounds，格式 left,top,right,bottom）。"
            )
        return runOnService(
            okCode = "tap_ok",
            okMsg = "已在 ($x, $y) 点击",
            failCode = "tap_failed",
            failMsg = "点击失败（服务可能未激活或坐标无效）",
            hint = "先调 ui_tree 确认界面结构与 bounds 坐标，再用有效坐标重试。",
            action = HandAction.Tap(x, y)
        ) { it.tap(x, y) }
    }
}

class UiLongPressTool : AgentTool {
    override val name = "ui_long_press"
    /** 危险操作：真实长按屏幕，执行前必须弹窗经用户审批（L10）。 */
    override val needsApproval = true
    override val description = "在 (x, y) 长按约 0.6 秒（ui_tree 的 bounds）。带 label＝该处文案。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("x", "integer", "长按的 X 坐标（像素）"),
        JsonSchema.prop("y", "integer", "长按的 Y 坐标（像素）"),
        JsonSchema.prop("label", "string", "该处控件文案（可省）")
    )

    /** 写操作：真实长按屏幕，改变设备状态。 */
    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult {
        val x = intArg(args, "x")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 x",
                hint = "ui_long_press 需要整数坐标 x/y（取自 ui_tree 的 bounds）。"
            )
        val y = intArg(args, "y")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 y",
                hint = "ui_long_press 需要整数坐标 x/y（取自 ui_tree 的 bounds）。"
            )
        return runOnService(
            okCode = "long_press_ok",
            okMsg = "已在 ($x, $y) 长按",
            failCode = "long_press_failed",
            failMsg = "长按失败",
            hint = "先调 ui_tree 确认 bounds 坐标后重试。",
            action = HandAction.LongPress(x, y, durationMs = 600)
        ) { it.longPress(x, y) }
    }
}

/* ------------------------------------------------------------------ */
/* ui_swipe                                                           */
/* ------------------------------------------------------------------ */
class UiSwipeTool : AgentTool {
    override val name = "ui_swipe"
    /** 危险操作：真实滑动屏幕，执行前必须弹窗经用户审批（L10）。 */
    override val needsApproval = true
    override val description =
        "从 (start_x, start_y) 滑动到 (end_x, end_y)。用于滚动列表、翻页、返回手势等。坐标来自 ui_tree 的 bounds。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("start_x", "integer", "起点 X 坐标"),
        JsonSchema.prop("start_y", "integer", "起点 Y 坐标"),
        JsonSchema.prop("end_x", "integer", "终点 X 坐标"),
        JsonSchema.prop("end_y", "integer", "终点 Y 坐标"),
        JsonSchema.prop("duration_ms", "integer", "滑动时长（毫秒，默认 300，越大越慢）")
    )

    /** 写操作：真实滑动屏幕，改变设备状态。 */
    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult {
        val x1 = intArg(args, "start_x")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 start_x",
                hint = "ui_swipe 需要 start_x/start_y/end_x/end_y 四个整数坐标（取自 ui_tree 的 bounds）。"
            )
        val y1 = intArg(args, "start_y")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 start_y",
                hint = "ui_swipe 需要 start_x/start_y/end_x/end_y 四个整数坐标（取自 ui_tree 的 bounds）。"
            )
        val x2 = intArg(args, "end_x")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 end_x",
                hint = "ui_swipe 需要 start_x/start_y/end_x/end_y 四个整数坐标（取自 ui_tree 的 bounds）。"
            )
        val y2 = intArg(args, "end_y")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 end_y",
                hint = "ui_swipe 需要 start_x/start_y/end_x/end_y 四个整数坐标（取自 ui_tree 的 bounds）。"
            )
        val dur = intArg(args, "duration_ms") ?: 300
        return runOnService(
            okCode = "swipe_ok",
            okMsg = "已从 ($x1,$y1) 滑动到 ($x2,$y2)",
            failCode = "swipe_failed",
            failMsg = "滑动失败",
            hint = "确认坐标在屏幕范围内；可先 ui_tree 确认可滚动元素的 bounds。",
            action = HandAction.Swipe(x1, y1, x2, y2, dur)
        ) { it.swipe(x1, y1, x2, y2, dur.toLong()) }
    }
}

/* ------------------------------------------------------------------ */
/* ui_input                                                           */
/* ------------------------------------------------------------------ */
class UiInputTool : AgentTool {
    override val name = "ui_input"
    /** 危险操作：向当前焦点输入框写入文本，执行前必须弹窗经用户审批（L10）。 */
    override val needsApproval = true
    override val description =
        "把文本写入当前获得焦点的输入框（如搜索框、聊天输入框）。调用前通常先 ui_tree 确认焦点在输入框，或先 ui_tap 点一下输入框。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("text", "string", "要输入的文本")
    )

    /** 写操作：向界面输入文本，改变设备状态。 */
    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult {
        val text = strArg(args, "text")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 text",
                hint = "ui_input 必须提供 text（要写入输入框的文本）。"
            )
        // §5.2：中文/emoji/换行送不进 `input text`（系统静默丢弃，不报错）。
        // 无障碍也挂着时，必须在**下发之前**拒绝——否则会退到 shell、界面没变化、
        // 回执判 `_no_effect`，然后提示"确认目标 clickable 是否被弹窗遮挡"，
        // 把一个"这条路根本输不了中文"的问题伪装成"你点错了"。
        val canShellType = shellCanTypeInput(text)
        if (!canShellType && !AutomationBridge.isReady()) {
            return ToolResult.fail(
                code = "input_needs_accessibility",
                message = "这段文字只能通过无障碍输入，当前无障碍不可用",
                hint = "调试通道的 input text 只接受 ASCII 可打印字符（中文、emoji、换行都不行），" +
                    "所以中文无法走这条路。请到「设置 → 无障碍 → 北辰」重新开启服务后重试。"
            )
        }
        return runOnService(
            okCode = "input_ok",
            okMsg = "已输入文本：${text.take(60)}",
            failCode = "input_failed",
            failMsg = "输入失败（当前可能没有聚焦的输入框）",
            hint = "先 ui_tree 确认 editable 元素，或先 ui_tap 点一下输入框获取焦点后重试。",
            // 送不进去就没有兜底：ShellCommand 对非 ASCII 返回 null，
            // 退化成原来的失败提示，比"发一条注定被静默丢弃的命令"诚实。
            action = HandAction.TypeText(text)
        ) { it.inputText(text) }
    }
}

/* ------------------------------------------------------------------ */
/* ui_key                                                             */
/* ------------------------------------------------------------------ */
class UiKeyTool : AgentTool {
    override val name = "ui_key"
    /** 危险操作：执行 home/back/recent 系统按键，执行前必须弹窗经用户审批（L10）。 */
    override val needsApproval = true
    override val description = "执行系统级按键动作。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("key", "string", "动作类型", enum = listOf("home", "back", "recent"))
    )

    /** 写操作：执行系统按键，改变设备状态。 */
    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult {
        val key = strArg(args, "key")
            ?: return ToolResult.fail(
                code = "missing_param",
                message = "缺少 key",
                hint = "ui_key 必须提供 key，取值 home/back/recent 之一。"
            )
        if (ShellCommand.keyCodeFor(key) == null) {
            return ToolResult.fail(
                code = "unknown_key",
                message = "未知或失败的系统动作：$key",
                hint = "key 仅支持 home/back/recent；请用受支持的取值重试。"
            )
        }
        // W-50：系统键同样可以走 shell（input keyevent），无障碍挂掉时不该整条失败
        return runOnService(
            okCode = "key_ok",
            okMsg = "已执行系统动作：$key",
            failCode = "key_failed",
            failMsg = "未知或失败的系统动作：$key",
            hint = "key 仅支持 home/back/recent；请用受支持的取值重试。",
            action = HandAction.Key(key)
        ) { it.globalAction(key) }
    }
}

/* ------------------------------------------------------------------ */
/* ui_click                                                           */
/* ------------------------------------------------------------------ */
class UiClickTool : AgentTool {
    override val name = "ui_click"
    /** 危险操作：按文本/ID 定位并点按元素，执行前必须弹窗经用户审批（L10）。 */
    override val needsApproval = true
    override val description =
        "按可见文本、resource-id 后缀或 ui_tree 的 ref 别名（如 @3）定位元素并点按，比 ui_tap 更语义化；text/resource_id/ref 至少给一个。点前复核 ref 未变，变了拒点（ref_stale），重新 ui_tree 即可。失败返回最接近的候选，重试一次；仍失败改用 ui_tap 按 bounds 中心点。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("text", "string", "元素的可见文本或内容描述（可选）"),
        JsonSchema.prop("resource_id", "string", "元素的 resource-id 后缀，如 \"btn_submit\"（可选）"),
        JsonSchema.prop("ref", "string", "ui_tree 别名，如 @3")
    )

    /** 写操作：真实点按界面元素，改变设备状态。 */
    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult {
        val text = strArg(args, "text")
        val rid = strArg(args, "resource_id")
        val refRaw = strArg(args, "ref")
        if (!refRaw.isNullOrBlank()) return clickByRef(refRaw)
        if (text.isNullOrBlank() && rid.isNullOrBlank()) {
            return ToolResult.fail(
                code = "missing_param",
                message = "ui_click 至少需要 text / resource_id / ref 之一",
                hint = "提供元素的可见文本（text）、resource-id 后缀（resource_id）或 ui_tree 给它的别名（ref，如 @3）；可先 ui_tree 查看可用元素。"
            )
        }
        val svc = AutomationBridge.service
        if (!AutomationBridge.isReady() || svc == null) {
            // W-50：无障碍不可用时，按文本/ID 定位改走调试通道（同一套匹配器，候选一致）。
            val outcome =
                if (!rid.isNullOrBlank()) ShellUiBackend.clickByResourceId(rid!!)
                else ShellUiBackend.clickByText(text!!)
            if (outcome.clicked) {
                return ToolResult.ok(
                    code = "click_ok_via_debug",
                    message = "已点击「${text ?: rid}」（无障碍不可用，已用${outcome.channelLabel ?: "调试通道"}）"
                )
            }
            val extra = if (outcome.candidates.isEmpty()) "" else "屏幕上最相近的候选：${outcome.candidates.joinToString("、")}；"
            val why = outcome.reason?.let { "原因：$it；" }.orEmpty()
            return ToolResult.fail(
                code = "click_not_found",
                message = "未找到匹配元素或点击失败（调试通道）",
                hint = extra + why + "请从候选里选最接近的「重试一次」；仍失败改用 ui_tap 按 ui_tree 的 bounds 中心坐标点击。"
            )
        }
        return try {
            val ok = withContext(Dispatchers.Main) {
                if (!rid.isNullOrBlank()) svc.clickByResourceId(rid)
                else svc.clickByText(text!!)
            }
            if (ok) {
                // §11.20.5：`ui_click` 的文案就在参数里，不必再问屏幕——但**要真点成功**才记：
                // 失败那次什么都没发生，记进清单会让用户去找一笔不存在的订单。
                CompensationStore.note(svc.filesDir, text ?: rid)
                ToolResult.ok(code = "click_ok", message = "已点击「${text ?: rid}」")
            } else {
                // 真机第三轮 Bug B：失败必须带候选（归一化/包含/前缀都落空时，把屏幕上最相近
                // 的标签告诉模型），否则模型只能瞎换成 ui_tap 硬点坐标。
                // 真机第四轮 Bug（界面操作协议）：把「失败自纠三步」写进 hint——先用候选重试一次，
                // 再退到 ui_tap 按 bounds 坐标，避免模型转投 shell（dumpsys/am start 必因权限失败）。
                val candidates = svc.lastClickCandidates
                val extra = if (candidates.isEmpty()) "" else "屏幕上最相近的候选：${candidates.joinToString("、")}；"
                ToolResult.fail(
                    code = "click_not_found",
                    message = "未找到匹配元素或点击失败",
                    hint = extra + "请从候选里选最接近的「重试一次」；仍失败改用 ui_tap 按 ui_tree 的 bounds 中心坐标点击。" +
                        "已做归一化（去空白/全角↔半角/忽略大小写）+ 包含 + 前缀匹配；也可先 ui_tree 确认元素文本/resource-id 的最新值。"
                )
            }
        } catch (c: CancellationException) {
            throw c // 同上
        } catch (e: Exception) {
            ToolResult.fail(
                code = "exception",
                message = "执行异常：${e.message}",
                hint = "确认自动化服务在线后重试；持续失败请告知用户手动操作。"
            )
        }
    }

    /**
     * 按 `ui_tree` 的 ref 别名点按（P1-3，2026-12-31）。
     *
     * 三步，缺一不可：
     * 1. **复核**：拿上一次 `ui_tree` 记下的那张表（[UiTreeRefs]）与此刻重读的一屏
     *    比对同一编号的签名——不是同一个元素就拒点（`ref_stale` / `ref_gone`），
     *    让模型重新 `ui_tree`，而不是照着过期的编号点下去。
     * 2. **点**：交给服务端 [AgentAccessibilityService.clickByRef]，按与 `ui_tree`
     *    相同的过滤与计数口径数到第 N 条，点它（不可点则点最近可点击祖先）。
     * 3. **记账**：成功才写补偿清单（与按文本点击同一口径）。
     *
     * 只走无障碍树：调试通道（uiautomator dump）没有常驻节点，编号点不了；OCR 伪树
     * 没有真实控件（`kept == 0`），同样点不了——两种情况都如实说、并指路 ui_tap。
     */
    private suspend fun clickByRef(raw: String): ToolResult {
        val ref = UiTreeWire.parseRef(raw)
            ?: return ToolResult.fail(
                code = "invalid_param",
                message = "ref 格式不对：$raw",
                hint = "ref 是 ui_tree 每条上的别名，形如 \"@3\"（编号从 1 起）；也可以用 text / resource_id，或 ui_tap 坐标。"
            )
        val svc = AutomationBridge.service
        if (!AutomationBridge.isReady() || svc == null) {
            return ToolResult.fail(
                code = "ref_unavailable",
                message = "ref 只能用于无障碍树；当前走的是调试通道或自动化未启用",
                hint = "改用 text / resource_id 定位，或用 ui_tap 按 ui_tree 的 bounds 中心坐标点击。"
            )
        }
        val prev = UiTreeRefs.last()
        if (prev.isEmpty()) {
            return ToolResult.fail(
                code = "ref_unknown",
                message = "还没有可复核的 ui_tree 记录",
                hint = "先调用 ui_tree 取当前界面，再用它返回的 ref（如 @3）点击。"
            )
        }
        val snap = try {
            withContext(Dispatchers.Main) { svc.getFreshUiTreeSnapshot() }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            return ToolResult.fail(
                code = "ref_unknown",
                message = "复核时读屏失败：${e.message}",
                hint = "确认自动化服务在线后重新 ui_tree，再用新的 ref 点击。"
            )
        }
        return when (val c = UiTreeWire.checkRef(prev, ref, snap.json)) {
            is UiTreeWire.RefCheck.Same -> {
                val ok = try {
                    withContext(Dispatchers.Main) { svc.clickByRef(ref) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    false
                }
                val label = UiTreeWire.labelOf(c.entry.node).take(20)
                if (ok) {
                    // 与按文本点击同一口径：真点成功才记——失败那次什么都没发生。
                    CompensationStore.note(svc.filesDir, UiTreeWire.labelOf(c.entry.node).ifBlank { "@$ref" })
                    ToolResult.ok(code = "click_ok", message = "已点击 @$ref「$label」")
                } else {
                    ToolResult.fail(
                        code = "click_not_found",
                        message = "复核通过但点按失败：@$ref「$label」",
                        hint = "这个节点可能不可点、被遮挡或界面刚变。重新 ui_tree 取最新 ref；仍失败改用 ui_tap 按 bounds 中心坐标点击。"
                    )
                }
            }
            is UiTreeWire.RefCheck.Stale -> ToolResult.fail(
                code = "ref_stale",
                message = "界面已变：@$ref 上次是「${UiTreeWire.labelOf(c.was).take(20)}」，现在这个位置是「${UiTreeWire.labelOf(c.now).take(20)}」",
                hint = "旧别名作废——重新调用 ui_tree 取最新的 ref 再点，不要沿用旧的编号。"
            )
            is UiTreeWire.RefCheck.Gone -> ToolResult.fail(
                code = "ref_gone",
                message = "当前界面找不到 @$ref（上次是「${UiTreeWire.labelOf(c.was).take(20)}」）",
                hint = "界面已切换、列表滚动或节点变少了——重新 ui_tree 后再点。"
            )
            is UiTreeWire.RefCheck.Unreadable -> ToolResult.fail(
                code = "ref_unknown",
                message = "无法复核 @$ref：${c.why}",
                hint = "重新调用 ui_tree 取当前界面，再用新的 ref 点击。"
            )
        }
    }
}
