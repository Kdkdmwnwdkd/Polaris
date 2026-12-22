package com.beichen.polaris.core.agent

/**
 * §11.17.5 第一格：从办成的事里起草技能——触发闸门、抽象动作清单、落盘前打码。
 *
 * ## 补的是哪一半
 *
 * §11.5 只设计了「记事实 / 偏好」：时间戳、标记失效。而「记做法」（procedure）是另一种
 * 东西——它**会腐烂**（App 改版，路径没了），所以需要试用期 + 失败计数 + 自动退役。
 * DSH-Go 的做法被拆成五段：触发 → 输入（抽象动作清单）→ 落盘前打码 → 人工关卡 → 试用 /
 * 淘汰。这一格先立**不依赖模型**的三段：触发闸门、抽象动作清单、落盘前打码；
 * 状态机与采集器在 [SkillDraftBox] / [SkillDraftCollector]。
 *
 * ## 三条口径
 *
 * 1. **只在「办成了」的时候起草**——正常结束（`completed`）、至少 3 步动作被手机接受、
 *    这次没有照着已有技能办（照技能办成再起草，会无限自我繁殖）、也没被拒过确认。
 *    一步就成的事没有可复用性；被打断 / 失败 / 步数用尽的回合里那几步是半截的。
 * 2. **草稿里永远没有参数值**：抽象动作清单只由**工具名**翻译出一句模板，参数一律是
 *    `{内容}` / `{命令}` 这类占位符（见 [abstractStep]）。这不是「记得脱敏」，是
 *    **结构上没有地方放原文**——和「把值抹掉」相比，永远不会漏一个字段。
 * 3. **落盘前再打一次码**：目标原话是用户自己打的字，仍可能带卡号 / 身份证 / 引号里的
 *    姓名 / 金额（见 [scrub]）。打码在 [SkillDraftBox.offer] 里强制做，不靠调用方自觉。
 *
 * 零 Android、零依赖（复用 [PiiMask] 的卡号 / 身份证口径），全部是纯函数，JVM 可直接断言。
 */
object SkillDraft {

    /** 「至少三步操作被手机接受」：一步就成的任务没有可复用性。 */
    const val MIN_ACCEPTED_STEPS: Int = 3

    /** 一次起草最多收这么多步：再长的清单不是「做法」，卡片也放不下。 */
    const val MAX_STEPS: Int = 24

    /** 同时最多 20 份待收下的草稿；满了不收新的（不挤掉用户还没看过的）。 */
    const val MAX_DRAFTS: Int = 20

    /** 包名上限（字符）：Android 包名最长 64 左右，再长的一律当无效。 */
    const val PKG_MAX: Int = 64

    /**
     * 草稿箱总条数上限（第三格落盘后需要，否则试用 / 常用 / 已停用会随日子无限累积）。
     * 超了先丢最旧的已停用，仍超再丢最旧的——口径见 [SkillDraftBox.capTotal]。
     */
    const val MAX_KEPT: Int = 80

    /** 待收下的草稿 30 天过期（毫秒）；收下之后不再过期（已经进了「在用」）。 */
    const val TTL_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** 目标原话存进草稿的上限（字符）。 */
    const val GOAL_MAX: Int = 120

    /** 标题上限（字符）：取目标原话的开头。 */
    const val TITLE_MAX: Int = 24

    /** 单条抽象动作上限（字符）。 */
    const val STEP_MAX: Int = 48

    /** 回合正常结束的状态字面值——与 `TurnExit.Completed.wire` 逐字一致。 */
    const val STATUS_COMPLETED: String = "completed"

    /** 「照着已有技能办」用的工具名——与 `SkillProtocol` 里 `use_skill` 的 name 一致。 */
    const val SKILL_TOOL: String = "use_skill"

    /** 用户拒绝确认的结果码——与 `ToolExecutor` 拒绝分支一致。 */
    const val DENIED_CODE: String = "approval_denied"

    /** 续跑口令（「继续」）不是一次新任务的目标，不值得照它起草。 */
    private const val RESUME_WORD: String = "继续"

    /**
     * 这一回合该不该起草技能。
     *
     * 四个条件缺一不可：正常结束 + 至少 [MIN_ACCEPTED_STEPS] 步成功动作 + 没照已有技能办
     * + 没被拒过确认。`max_steps` / `budget_exceeded` / `cancelled` / `failed` / `stopped`
     * 都是「没做完」，不满足第一条——**只有 `completed` 算办成**，`inline_reply` 一个工具
     * 都没调，也到不了三步。
     */
    fun shouldDraft(
        status: String,
        acceptedSteps: Int,
        followedSkill: Boolean,
        denied: Boolean
    ): Boolean =
        status == STATUS_COMPLETED &&
            acceptedSteps >= MIN_ACCEPTED_STEPS &&
            !followedSkill &&
            !denied

    /** 目标原话能不能当一次起草的目标：空的不要，「继续」是续跑口令不是新任务。 */
    fun usableGoal(goal: String): Boolean {
        val g = goal.trim()
        return g.isNotEmpty() && g != RESUME_WORD
    }

    private val PKG = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")

    /**
     * App 包名口径（§11.17.5 第五格：App 维度）：只收合法包名，其他一律当「不知道」。
     *
     * 为什么不让任意字符串进草稿：它来自窗口事件（已由 `PitSite` 归一），但仍可能在
     * 极端 ROM / 测试里是空串或带怪字符；写成 `""` 而不是报错——没有 App 信息的做法照旧能
     * 被用（未知来源 = 全 App 通用），只是不参与 App 过滤。用例：`com.jd.app` → 原样，
     * 空 / 含空格 / 无点 / 超 64 字符 → 空串。
     */
    fun cleanPkg(raw: String): String {
        val p = raw.trim()
        if (p.isEmpty() || p.length > PKG_MAX) return ""
        return if (PKG.matches(p)) p else ""
    }

    /**
     * 工具名 → 一条**不含参数、不含坐标、不含屏幕文字**的抽象动作。
     *
     * 返回 null = 这一步不算「被手机接受的动作」：看一眼就走的（`ui_tree` / `app_list` /
     * 搜索类）、等用户表态的（`ask_user` / `hand_off` / `plan_propose`）、以及只摊开一句话的
     * （`echo_intent`）。其余工具一律给一句模板——**包括不认识的工具**（`调用工具「…」`）：
     * 它确实被执行过，只是模板里没有它的参数位置。
     *
     * 参数位置写成 `{内容}` 这样的占位符是刻意的：这一层根本看不到参数（回合事件只带
     * 截断后的摘要），也不该看到——用户的目标原话、订单号、收款人都在参数里。
     */
    fun abstractStep(tool: String): String? = when (tool) {
        // 看一眼就走 / 等用户表态 / 只复述一句话：不是动作。
        "ui_tree", "ui_screenshot", "ocr_image", "app_list", "shell_jobs",
        "memory_list", "memory_search", "conversation_search", "knowledge_search",
        "todo_read", "github_status", "github_log", "github_diff",
        "web_snapshot", "web_search", "device_notifications", "device_foreground_app",
        "ask_user", "hand_off", "echo_intent", "plan_propose" -> null

        // 界面
        "ui_tap" -> "点击界面上的一个控件"
        "ui_long_press" -> "长按界面上的一个控件"
        "ui_click" -> "点击界面元素"
        "ui_input" -> "在输入框里填【{内容}】"
        "ui_key" -> "按【{按键}】"
        "ui_swipe" -> "滑动屏幕"
        "ui_act" -> "对界面元素做语义动作【{动作}】"
        "ui_batch" -> "按顺序执行一批界面操作"

        // 应用
        "app_launch" -> "打开应用【{应用}】"
        "app_install" -> "安装应用"
        "app_uninstall" -> "卸载应用【{应用}】"
        "app_stop" -> "停止应用【{应用}】"

        // 命令 / 文件
        "shell_run" -> "执行一条命令【{命令}】"
        "shell_background" -> "后台执行一条命令"
        "shell_close" -> "结束后台命令"
        "write_file" -> "写入文件【{文件}】"
        "edit_file" -> "修改文件【{文件}】"
        "read_file" -> "读取文件【{文件}】"

        // 网络 / 网页
        "http_request" -> "发一次网络请求"
        "web_open" -> "打开网页【{网址}】"
        "web_click" -> "在网页里点击"
        "web_type" -> "在网页里填【{内容}】"

        // 知识 / 记忆 / 待办
        "memory_write" -> "记一条记忆"
        "memory_forget" -> "删一条记忆"
        "todo_write" -> "更新待办"

        // 代码 / 外部
        "github_commit" -> "提交代码"
        "github_clone" -> "克隆仓库"

        // 设备
        "send_notification" -> "发一条通知"
        "speak" -> "朗读一段话"
        "media_generate" -> "生成一张图片"
        "clipboard" -> "读或写剪贴板"
        "calculator" -> "做一次计算"

        // 计划 / 技能 / 子代理
        "spawn_agents" -> "派子代理去做子任务"
        "load_skill" -> "加载一个技能"
        "use_skill" -> "按已有技能做一步"

        else -> "调用工具「${tool.take(24)}」"
    }

    /** 这个工具算不算一步「被手机接受的动作」（有副作用、不是看一眼就走）。 */
    fun isActionTool(tool: String): Boolean = abstractStep(tool) != null

    private val QUOTED = Regex("""「[^」]*」|“[^”]*”|"[^"]*"|‘[^’]*’|'[^']*'""")
    private val MONEY = Regex("""[¥￥$]\s*\d+(?:\.\d+)?|\d+(?:\.\d+)?\s*元""")
    private val DIGIT_RUN = Regex("""\d(?:[\s,，\-]?\d){3,}""")
    private val SPACES = Regex("""\s+""")

    /**
     * 落盘前的打码：四样东西换成占位符，**幂等**（再打一遍不变）。
     *
     * | 规则 | 换成 | 写歪了会怎样 |
     * |---|---|---|
     * | 银行卡号、身份证号（[PiiMask] 同一口径） | `[银行卡号已隐藏]` / `[身份证号已隐藏]` | 用户打的字带着卡号进草稿、进备份 |
     * | 金额（`￥89` / `89 元` / `$12.5`） | `{金额}` | 一笔一次性金额被当成做法的一部分 |
     * | 引号里的值（「张三」/“…”） | `{值}` | 收款人、商品名、地点跟着草稿出设备 |
     * | 成组数字（4 位以上，可带分隔） | `{数字}` | 订单号、手机号、日期被写死进模板 |
     *
     * 顺序不能反：先 [PiiMask]（卡号带空格，要在分隔符被别的规则吃掉之前认出来），
     * 再金额（`￥89` 里的 `89` 只有两位数，但 `￥8900` 不先抹会被数字规则先吃掉，
     * 变成「￥{数字}」还像金额）、再引号、最后数字。空白压成一个空格、首尾裁掉、
     * 超长截到 [max] 并留 `…`。
     */
    fun scrub(raw: String, max: Int = GOAL_MAX): String {
        if (raw.isBlank() || max <= 0) return ""
        var s = raw.trim().replace(SPACES, " ")
        s = PiiMask.mask(s)
        s = MONEY.replace(s, "{金额}")
        s = QUOTED.replace(s, "{值}")
        s = DIGIT_RUN.replace(s, "{数字}")
        s = s.replace(SPACES, " ").trim()
        return if (s.length <= max) s else s.take(max - 1) + "…"
    }

    /**
     * 目标原话 → 草稿标题：同一个 [scrub]，截到 [TITLE_MAX] 字。
     * 空白目标返回 null（调用方据此不起草，而不是造一张没标题的卡）。
     */
    fun titleOf(goal: String): String? {
        val t = scrub(goal, TITLE_MAX)
        return t.ifEmpty { null }
    }
}
