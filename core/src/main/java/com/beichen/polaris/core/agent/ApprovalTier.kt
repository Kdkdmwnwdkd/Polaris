package com.beichen.polaris.core.agent

/**
 * W-RT3：审批档位——危险操作「问多严」的统一口径。
 *
 * ## 三档到底差在哪（2026-12-01 重写）
 *
 * 旧实现里第 2、3 档都不成立：第 2 档只有「会话白名单」一条通道（等于第 1 档减去重复弹窗），
 * 第 3 档只放行五个低风险组，`shell` / `app_manage` / `git_write` 照问。用户的原话是
 * 「哪个模式都是按第一档来的」。三档的名义与行为对不上，等于设置项在骗人。
 *
 * 现在的语义按「我对它有多放心」分，不按「它有多聪明」分：
 *
 * | 档位 | 语义 | 谁还会被问 |
 * |---|---|---|
 * | [STRICT] 逐步确认 | 每一步都问 | 所有需要审批的调用（「始终允许」也不生效） |
 * | [STANDARD] 智能审核 | 只问危险的 | [SMART_ALLOW_GROUPS] 之外的组；以及任何**不可记忆**的授权 |
 * | [AUTO] 完全放权 | 不问 | 只剩**不可记忆**的操作（删文件、提权、外发已读内容、MCP 工具） |
 *
 * ## 为什么「不可记忆」在三档里都拦
 *
 * [ApprovalGrant.memorizable] 不是「用户有没有勾过」，而是**这一次的风险允不允许被合并**：
 * 破坏性 shell（`rm`/`dd`/`pm uninstall`）、提权 shell、读了私有内容之后的外发，都由
 * [ApprovalScope] 单独造键并标 `memorizable = false`。
 *
 * 所以 `AUTO -> memorizable` 这条一行写完的规则，实际表达的是一句人话：
 * **「完全放权」放的是重复动作，不是不可逆动作。** 用户选最高信任档仍然会看到删文件那一次确认，
 * 这不是档位没生效，是这一档唯一保留的底线（决策表 §3.6 的「自伤保护」，
 * 在没有独立 Deny 通路的当下用它落地；有了守卫层硬拒再升级）。
 *
 * ## 为什么第 2 档也不含截图与外发
 *
 * 组里少两组，各有具体原因，不是漏写：
 *  - `UI_SCREENSHOT`：App 级隐身还没做，自动截图等于把银行页面直接交给模型（决策表 §3.5）；
 *  - `NETWORK`：`http_request` 是唯一能把任意内容发到任意地址的通道，EgressGuard 只覆盖
 *    没有审批的 `web_*`；让它在第 2 档免问，等于把审计 F1 那条洞重新打开。
 *
 * 纯函数、零 Android 依赖，可在 JVM harness 真编真跑。
 *
 * 移植自 runtime/ssh-backend-w5 的 W-RT3（旧包名 com.example.agentkit）。
 * 本文件只做「问不问」，不碰「谁能被记住」——那是 [ApprovalScope] 的职责，两者不要互相渗透。
 */
object ApprovalTier {

    const val STRICT = "STRICT"
    const val STANDARD = "STANDARD"
    const val AUTO = "AUTO"

    val ALL_MODES: List<String> = listOf(STRICT, STANDARD, AUTO)

    /**
     * 非法值（旧配置残留 / 手改数据）一律回 [STANDARD]——与 W-RT2 锁档
     * 「写坏回自动」同一纪律：坏配置退到保守安全侧，永不放大权限。
     */
    fun normalize(mode: String?): String = if (mode != null && mode in ALL_MODES) mode else STANDARD

    /**
     * 第 2 档（智能审核）自动放行的归组，逐组给理由：
     *
     *  - `UI_ACTION`：界面操作，每步前后状态可见、可逆；落点级高危词命中会先升组（见
     *    `UiDangerWords` + `ApprovalDangerStep`），读屏失败也会强制回到问（同文件）；
     *  - `UI_READ`：读屏（`ui_tree`），只读不改屏幕。2026-12-02 从 `UI_SCREENSHOT` 拆出：
     *    真机上它每轮第一次调用都弹一张「ui_tree / {}」——空参数、无信息量，用户只能盲点。
     *    读屏是本机 OCR，产出文本与坐标，不出设备；截图才出设备、才可能带上密码框与余额；
     *  - `DEVICE_OUTPUT`：朗读与通知，只出不进；
     *  - `FILE_WRITE`：工作区内写入，`FileBackupStore` 逐文件自动备份，可回滚；
     *  - `GIT_READ` / `SHELL_READ`：纯读；
     *  - `SHELL`：普通命令（`npm install`、`gradle build`）。**破坏性/提权命令不在此列**——
     *    它们由 `ApprovalScope` 单独造键并标不可记忆，`memorizable` 那道门会拦住；
     *    这条与「只把 shell 组塞进白名单」是两件事，别合并。
     *
     * 刻意**不含**：`UI_DESTRUCTIVE`（转账付款）、`APP_MANAGE`（装卸）、`GIT_WRITE`（push）、
     * `PRIVATE_READ`（短信通讯录）、`NETWORK`（外发）、`UI_SCREENSHOT`（见类注释）。
     */
    val SMART_ALLOW_GROUPS: Set<String> = setOf(
        ApprovalGrouping.GROUP_UI_ACTION,
        ApprovalGrouping.GROUP_UI_READ,
        ApprovalGrouping.GROUP_DEVICE_OUTPUT,
        ApprovalGrouping.GROUP_FILE_WRITE,
        ApprovalGrouping.GROUP_GIT_READ,
        ApprovalGrouping.GROUP_SHELL_READ,
        ApprovalGrouping.GROUP_SHELL,
    )

    /**
     * 本档位下该调用是否跳过弹窗直接放行。
     *
     * @param mode 当前档位（调用方先经 [normalize]）。
     * @param group [ApprovalGrouping.groupOf] 的归组键（高危时已由调用方升为 `UI_DESTRUCTIVE`）。
     * @param memorizable 这一次授权能不能被合并（[ApprovalGrant.memorizable]）。
     *   传 `false` 的调用在任何档位都不会被静默放行。
     * @param sessionAllowed 本次会话内用户已对该授权键选过「始终允许」。
     */
    fun shouldSkipDialog(
        mode: String,
        group: String,
        memorizable: Boolean,
        sessionAllowed: Boolean,
    ): Boolean = when (mode) {
        // 逐步确认：会话白名单也失效——每次都问
        STRICT -> false
        // 完全放权：不问，但不可记忆的那几类仍然单独确认（见类注释）
        AUTO -> memorizable
        // 智能审核：白名单命中，或低风险组且可记忆
        else -> sessionAllowed || (memorizable && group in SMART_ALLOW_GROUPS)
    }

    /**
     * 档位的宽严次序：**数字越大越宽松**。`STRICT = 0`、`STANDARD = 1`、`AUTO = 2`。
     *
     * 唯一用途是判断「这一次改动是收紧还是放宽」——设置撤销要靠它决定能不能一键调回
     * （见 `core/settings/SettingUndo`）。方向必须写死在这里：让每个调用方自己写
     * `when (mode)` 比较，迟早有一处把 `AUTO` 判成更严，而那种错不报错，
     * 只是把「撤销」变成了悄悄放宽权限的旁路。
     *
     * 认不出的值先过 [normalize]（退到 [STANDARD]），坏配置不会因此获得更宽松的判断。
     */
    fun rankOf(mode: String?): Int = when (normalize(mode)) {
        STRICT -> 0
        AUTO -> 2
        else -> 1
    }

    /** 档位的两字名（气泡与提示用；[descriptionOf] 是带解释的长句，塞不进一句话）。 */
    fun shortNameOf(mode: String?): String = when (normalize(mode)) {
        STRICT -> "逐步确认"
        AUTO -> "完全放权"
        else -> "智能审核"
    }

    /** 档位一句话说明（设置页选项副标题用，与 [ApprovalGrouping.labelOf] 同风格）。 */
    fun descriptionOf(mode: String): String = when (mode) {
        STRICT -> "逐步确认：需要确认的操作每次都问，「始终允许」暂不生效"
        // 文案必须把「哪些还会问」写全。旧文案写「界面操作不再弹窗」，用户据此以为
        // 至少能拦住付款，结果只能在转账页按停止——文案与判据必须同源。
        STANDARD -> "智能审核：看屏幕、普通点击、跑命令、改工作区文件不再问；" +
            "转账付款、截图、装应用、推代码、删文件、读短信通知、外发仍会问"
        AUTO -> "完全放权：除不可逆操作（删文件、提权）外都不问；" +
            "不可逆的每次都单独确认"
        else -> descriptionOf(STANDARD)
    }
}
