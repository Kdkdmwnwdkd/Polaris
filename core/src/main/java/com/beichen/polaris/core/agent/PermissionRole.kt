package com.beichen.polaris.core.agent

/**
 * §11.19.4 权限人格化：同一套外设，配三个角色。
 *
 * 用户说「我不让跑腿碰支付」，比「我允许 ui_tap 但不允许危险组」清楚一万倍。
 * 这一层只做三件事：
 *
 * | 角色 | 能干什么 | 默认档位 |
 * |---|---|---|
 * | 看客 [LOOKER] | 只读：看屏、查、总结 | [ApprovalTier.AUTO]（只读组本来就免问） |
 * | 跑腿 [RUNNER] | 执行：点、输、发、退 | [ApprovalTier.STANDARD]（智能审核） |
 * | 守门 [GATEKEEPER] | 动手前先过你：审批、拦截、留痕 | [ApprovalTier.STRICT]（逐步确认） |
 *
 * 为什么不是第四个档位：档位回答「这一步问多细」，角色回答「哪一类事归谁管」。
 * 看客不是「最严的一档」——它把写操作直接挡在门外（[block]），压根不弹窗；
 * 跑腿的「不碰支付」同样是一条硬边界，不是多问一次。档位沿用原三档，
 * 切角色时由设置层把档位同步到 [defaultTier]（两个控件说的是同一件事的两种说法）。
 *
 * 什么时候返回 null（不挡）：跑腿默认放行所有动作，交给档位与审批流程；
 * 守门也只是把档位调到逐步确认，不在这里拦。
 *
 * 纯函数、零 Android 依赖，可在 JVM harness 真编真跑。
 */
object PermissionRole {

    /** 看客：只看不动。 */
    const val LOOKER = "LOOKER"

    /** 跑腿：照你说的做。 */
    const val RUNNER = "RUNNER"

    /** 守门：动手前先过你。 */
    const val GATEKEEPER = "GATEKEEPER"

    val ALL: List<String> = listOf(LOOKER, RUNNER, GATEKEEPER)

    /**
     * 认不出的值（旧配置残留 / 手改数据）一律回 [RUNNER]。
     *
     * 与 [ApprovalTier.normalize] 同一纪律：坏配置退到保守侧。这里保守侧是跑腿
     * 而不是看客——旧用户没有角色字段，默认给跑腿才与升级前「能写、按档审批」一致；
     * 退回看客会让人突然不能写任何东西，那才是更大的意外。
     */
    fun normalize(role: String?): String = if (role != null && role in ALL) role else RUNNER

    /** 角色两字名（设置页与拒绝文案用）。 */
    fun title(role: String): String = when (normalize(role)) {
        LOOKER -> "看客"
        GATEKEEPER -> "守门"
        else -> "跑腿"
    }

    /** 角色一句话说明（设置页选项副标题）。 */
    fun description(role: String): String = when (normalize(role)) {
        LOOKER -> "看客：只看不动——能看屏、能查；任何会改动东西的操作都不做"
        GATEKEEPER -> "守门：动手前先过你——每个会改东西的操作都要确认，逐步确认档"
        else -> "跑腿：照你说的做——点、输、发、退；默认智能审核，可开「不碰支付」"
    }

    /** 该角色的默认审批档位（切角色时由设置层同步过去）。 */
    fun defaultTier(role: String): String = when (normalize(role)) {
        LOOKER -> ApprovalTier.AUTO
        GATEKEEPER -> ApprovalTier.STRICT
        else -> ApprovalTier.STANDARD
    }

    /**
     * 只读组白名单——看客唯一能碰的审批组。
     *
     * 收进来的是「看不改」的四组：读屏（[ApprovalGrouping.GROUP_UI_READ]）、
     * 截图（[ApprovalGrouping.GROUP_UI_SCREENSHOT]）、工作区外只读（[ApprovalGrouping.GROUP_SHELL_READ]）、
     * GitHub 状态查询（[ApprovalGrouping.GROUP_GIT_READ]）。
     *
     * 刻意不收 `DEVICE_OUTPUT`（朗读/通知是「说」，不是「看」）、`PRIVATE_READ`
     * （剪贴板/通知读的是隐私，不是看屏）、`NETWORK`（外发）。**白名单而不是黑名单**：
     * 以后新增一个组，看客默认碰不到它——未知的写操作不会因为漏登记而放行。
     */
    val READ_ONLY_GROUPS: Set<String> = setOf(
        ApprovalGrouping.GROUP_UI_READ,
        ApprovalGrouping.GROUP_UI_SCREENSHOT,
        ApprovalGrouping.GROUP_SHELL_READ,
        ApprovalGrouping.GROUP_GIT_READ,
    )

    fun isReadOnly(group: String): Boolean = group in READ_ONLY_GROUPS

    /** 被角色挡下时的两句话：发生了什么 + 下一步能怎么办。 */
    data class Blocked(val message: String, val hint: String)

    /**
     * 角色硬边界。
     *
     * @param role 当前角色（先过 [normalize]）。
     * @param group 已由调用方升过组的归组键（界面高危已升成 `UI_DESTRUCTIVE`）。
     * @param runnerNoPay 跑腿是否开了「不碰支付」（只有跑腿角色下有意义）。
     * @return `null` 不拦（继续走档位与审批）；非 null 直接拒绝，**不弹审批卡**。
     */
    fun block(role: String, group: String, runnerNoPay: Boolean): Blocked? = when (normalize(role)) {
        LOOKER -> if (isReadOnly(group)) null else Blocked(
            "现在的角色是「看客」：只看不动——这一步会改动东西（${ApprovalGrouping.labelOf(group)}），没有执行。",
            "要看可以继续；要动手请把设置里的角色切到「跑腿」或「守门」。"
        )
        RUNNER -> if (runnerNoPay && group == ApprovalGrouping.GROUP_UI_DESTRUCTIVE) Blocked(
            "现在的角色是「跑腿」，且开了「不碰支付」：这一步像是转账/付款，没有执行。",
            "要办支付请把设置里的角色切到「守门」，或关掉「跑腿不碰支付」。"
        ) else null
        // 守门：档位已由设置层同步到逐步确认，不额外拦——多拦一次反而是另一张卡。
        else -> null
    }
}

/**
 * 权限角色的当前配置（角色 + 跑腿的「不碰支付」开关）。
 *
 * 做成一个对象而不是两条 StateFlow：两者总是被一起读（判定、设置页），
 * 分开放会让「角色刚切、开关还是上一角色」的中间态被界面看见。
 */
data class PermissionConfig(
    val role: String = PermissionRole.RUNNER,
    val runnerNoPay: Boolean = false
)
