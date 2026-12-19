package com.beichen.polaris.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 意图回声：把手上的工具调用翻译成**一句人话**，摊在过程流里。
 *
 * ## 它要解决的是什么
 *
 * 过程流里一步的标题是工具名（`ui_tap`），摘要取参数里最像样的那个值（`933`）。
 * 对写代码的人够用，对用户不够：`ui_tap / 933` 看不出这一步是「点了转账」还是
 * 「翻了一页」。而要不要按停止，全压在这一行上。
 *
 * 所以这里不改判定、不拦任何调用，只是**把动作说清楚**——用户在它动手之前就有机会
 * 说「不对」。这不是审批（审批是拦），是回声（回声是让你听见）。
 *
 * ## 为什么是纯函数
 *
 * 零 Android、零 Compose，只吃「工具名 + 参数 JSON 字符串」，返回一行字或 null。
 * 这样 JVM 上可以直接跑全套边界：坏 JSON、缺字段、超长命令、未知工具。
 * 判定要能红，就不能只在真机上看一眼。
 *
 * ## 三种返回值，语义不同
 *
 * - **人话**：名单内的工具，说清它要干什么；
 * - **null**：两种——① 看一眼就走的工具（`ui_tree` / `app_list` / 搜索类），
 *   没有「动作」可回显；② 参数根本不是合法 JSON（展示层不能因为模型给了半个
 *   JSON 就把整轮对话搞崩）；
 * - **`边界外：<工具名>`**：名单外的工具（新加的、MCP 的）。**不返回 null**——
 *   静默略过等于「这一步看不见」，而看不见的步骤正是最该被看见的。
 *   这个前缀同时是给开发的信号：有工具没写回声。
 *
 * 名单内工具**永远返回人话**，参数缺了就给兜底文案（「点击屏幕」而不是 null）：
 * 否则「缺字段」会被误判成「不认识」，用户看到的是 `边界外：ui_tap`——比不显示更糟。
 */
object IntentEcho {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * 「看一眼就走」的工具：没有动作可回显。
     *
     * 判断标准是**有没有副作用**，不是重不重要。`ui_tree` 很重要（决定下一步点哪），
     * 但它不改变任何东西，用户不需要为它做决定。
     */
    private val SILENT: Set<String> = setOf(
        "ui_tree",
        "app_list",
        "shell_jobs",
        "memory_list",
        "memory_search",
        "conversation_search",
        "knowledge_search",
        "todo_read",
        "github_status",
        "github_log",
        "github_diff",
        "ask_user",
        "hand_off",
    )

    /**
     * @param tool 工具名（`ui_tap` / `shell_run` …）
     * @param argsJson 调用参数（JSON 对象的字符串形式）
     * @return 一行人话；null = 不需要展示，或参数根本解析不了
     */
    fun lineOf(tool: String, argsJson: String): String? {
        if (tool in SILENT) return null
        val args = runCatching {
            json.parseToJsonElement(argsJson) as? JsonObject
        }.getOrNull() ?: return null
        return describe(tool, args) ?: "边界外：$tool"
    }

    // —— 分工具 ——

    /** null **只表示「不认识这个工具」**；认识的一律给文案，缺字段就给兜底。 */
    private fun describe(tool: String, a: JsonObject): String? = when (tool) {
        // 文件
        "write_file" -> {
            val path = a.str("path")
            val n = a.str("content")?.length ?: 0
            when {
                path == null -> "写入文件"
                n == 0 -> "新建 ${shortPath(path)}"
                else -> "写入 ${shortPath(path)}（${count(n)} 字）"
            }
        }
        "edit_file" -> a.str("path")?.let { "修改 ${shortPath(it)}" } ?: "修改文件"
        "read_file" -> a.str("path")?.let { "读取 ${shortPath(it)}" } ?: "读取文件"

        // 命令
        "shell_run" -> a.str("command")?.let { "执行：${commandLine(it)}" } ?: "执行命令"
        "shell_background" -> a.str("command")?.let { "后台执行：${commandLine(it)}" } ?: "后台执行命令"
        "shell_close" -> "结束后台命令"

        // 界面
        // §11.19.1 第二格：坐标点击带 label 时，回声按文案说——「点击「确认」」比
        // 「点击 (540, 1200)」有用一万倍，且这个 label 同时就是坑图/标注/审批的锚点。
        "ui_tap" -> a.anchorLabel()?.let { "点击「$it」" }
            ?: a.xy()?.let { (x, y) -> "点击 ($x, $y)" } ?: "点击屏幕"
        "ui_long_press" -> a.anchorLabel()?.let { "长按「$it」" }
            ?: a.xy()?.let { (x, y) -> "长按 ($x, $y)" } ?: "长按屏幕"
        "ui_swipe" -> {
            val x1 = a.int("start_x"); val y1 = a.int("start_y")
            val x2 = a.int("end_x"); val y2 = a.int("end_y")
            if (x1 != null && y1 != null && x2 != null && y2 != null) {
                "从 ($x1, $y1) 滑到 ($x2, $y2)"
            } else "滑动屏幕"
        }
        "ui_input" -> a.str("text")?.let { t ->
            if (t.isEmpty()) "清空输入框" else "输入「${t.oneLine(18)}」（${count(t.length)} 字）"
        } ?: "在输入框输入"
        "ui_key" -> a.str("key")?.let { "按键：${keyName(it)}" } ?: "按键"
        "ui_click" -> (a.str("text") ?: a.str("resource_id"))
            ?.takeIf { it.isNotBlank() }
            ?.let { "点击「${it.oneLine(18)}」" } ?: "点击界面元素"
        // §11.19.1 Action IR：语义动作的回放就是「对什么做什么」，不含坐标。
        "ui_act" -> {
            val target = a.str("target").orEmpty().oneLine(18)
            when (a.str("act")) {
                "select" -> "选中【$target】"
                "fill" -> "在【$target】填【${a.str("value").orEmpty().oneLine(18)}】"
                "commit" -> "提交【$target】"
                else -> if (target.isNotEmpty()) "界面动作【$target】" else "界面语义动作"
            }
        }
        // §11.19.3 第二格：目标句本身也是一步——摘要就是它摊开的那句话。
        "echo_intent" -> a.str("text")?.takeIf { it.isNotBlank() }?.oneLine(48)?.let { "要做：$it" } ?: "先说要做什么"
        "ui_batch" -> "按顺序执行一批界面操作"
        "ui_screenshot" -> "截屏"
        "ocr_image" -> "识别图片里的文字"

        // 应用
        "app_launch" -> a.str("target")?.let { "打开「${it.oneLine(16)}」" } ?: "打开应用"
        "app_install" -> a.str("path")?.let { "安装 ${shortPath(it, 32)}" } ?: "安装应用"
        "app_uninstall" -> a.str("package")?.let { "卸载 $it" } ?: "卸载应用"
        "app_stop" -> a.str("target")?.let { "停止「${it.oneLine(16)}」" } ?: "停止应用"

        // 网络
        "http_request" -> {
            val method = a.str("method")?.uppercase() ?: "GET"
            a.str("url")?.let { "$method ${shortUrl(it)}" } ?: "发网络请求"
        }
        "web_search" -> a.str("query")?.let { "搜索「${it.oneLine(24)}」" } ?: "搜索"
        "web_open" -> a.str("url")?.let { "打开网页 ${shortUrl(it)}" } ?: "打开网页"
        "web_click" -> a.str("selector")?.let { "网页里点击 $it" } ?: "网页里点击"
        "web_type" -> a.str("text")?.let { "网页里输入「${it.oneLine(18)}」" } ?: "网页里输入"
        "web_snapshot" -> "读取网页内容"

        // 知识 / 记忆
        "memory_write" -> a.str("content")?.let { "记住「${it.oneLine(16)}」" } ?: "记一条记忆"
        "memory_forget" -> "删一条记忆"
        "todo_write" -> a.str("items")?.let { items ->
            val n = items.lines().count { it.contains("[") }
            if (n > 0) "更新待办（$n 条）" else "清空待办"
        } ?: "更新待办"
        "load_skill" -> a.str("name")?.let { "加载技能 $it" } ?: "加载技能"
        "use_skill" -> a.str("name")?.let { "使用技能 $it" } ?: "使用技能"

        // 代码 / 外部
        "github_commit" -> a.str("message")?.let { "提交代码：${it.oneLine(24)}" } ?: "提交代码"
        "github_clone" -> a.str("url")?.let { "克隆 ${shortUrl(it)}" } ?: "克隆仓库"

        // 设备
        "device_notifications" -> "读通知"
        "device_foreground_app" -> "查前台应用"
        "send_notification" -> a.str("title")?.let { "发通知「${it.oneLine(16)}」" } ?: "发一条通知"
        "speak" -> a.str("text")?.let { "朗读「${it.oneLine(16)}」" } ?: "朗读"
        "media_generate" -> a.str("prompt")?.let { "生成图片「${it.oneLine(16)}」" } ?: "生成图片"
        "clipboard" -> if (a.str("text") != null) "写入剪贴板" else "读剪贴板"
        "calculator" -> a.str("expression")?.let { "计算 $it" } ?: "计算"

        // 计划 / 子代理
        "plan_propose" -> "列出计划"
        "spawn_agents" -> {
            val n = (a["tasks"] as? JsonArray)?.size
            if (n != null && n > 0) "派 $n 个子代理" else "派子代理"
        }

        else -> null
    }

    // —— 取值与小工具 ——

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    /** 语义锚点：坐标点击顺手带的 `label`（空串 / 空白当没有，不留一对空引号）。 */
    private fun JsonObject.anchorLabel(): String? =
        str("label")?.takeIf { it.isNotBlank() }?.oneLine(18)

    /** 坐标：兼容 `x`/`y` 与 `left`/`top` 两种写法（界面工具两套都用过）。 */
    private fun JsonObject.xy(): Pair<Int, Int>? {
        val x = int("x") ?: int("left")
        val y = int("y") ?: int("top")
        return if (x != null && y != null) x to y else null
    }

    /** 按键的英文名翻成人话——`back` 谁都懂，但 `recent` 不一定。 */
    private fun keyName(key: String): String = when (key.lowercase()) {
        "home" -> "主页"
        "back" -> "返回"
        "recent", "recents" -> "最近任务"
        "enter" -> "回车"
        else -> key
    }

    /**
     * 路径只留尾部。
     *
     * 用户认的是文件名，不是 `/data/data/com.beichen.polaris/files/workspace/`。
     * 从**前面**截断而不是从后面：`…/workspace/a.md` 一眼能认，
     * `/data/data/com.beichen…` 什么都认不出。
     */
    private fun shortPath(path: String, max: Int = 40): String {
        val p = path.trim()
        if (p.length <= max) return p
        return "…" + p.takeLast(max - 1)
    }

    /** 网址只留主机 + 路径，去掉协议与会话参数（后者常带 token）。 */
    private fun shortUrl(url: String): String {
        val s = url.trim()
            .removePrefix("https://").removePrefix("http://")
        val cut = s.substringBefore('?').substringBefore('#')
        return if (cut.length <= 44) cut else cut.take(43) + "…"
    }

    /**
     * 命令只取首行。
     *
     * 多行脚本的第一行基本就是「在干什么」（`cd /sdcard && …` / `ls -la`），
     * 后面全是细节；全贴上去会把过程流撑成一堵墙。
     */
    private fun commandLine(command: String): String {
        val lines = command.trim().lines().filter { it.isNotBlank() }
        val first = lines.firstOrNull()?.trim().orEmpty()
        val shown = if (first.length <= 60) first else first.take(59) + "…"
        return if (lines.size > 1) "$shown（共 ${lines.size} 行）" else shown
    }

    /** 字数：小数字直说，大数字说 k，一行里不出现 5 位数字。 */
    private fun count(n: Int): String =
        if (n < 1000) "$n" else String.format("%.1fk", n / 1000.0)

    private fun String.oneLine(max: Int): String {
        val s = replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        return if (s.length <= max) s else s.take(max - 1) + "…"
    }
}
