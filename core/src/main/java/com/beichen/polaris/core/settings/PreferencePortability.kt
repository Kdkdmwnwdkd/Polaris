package com.beichen.polaris.core.settings

import com.beichen.polaris.core.agent.ApprovalTier
import kotlinx.serialization.Serializable

/**
 * 总表 §11.21.8 未做项 ①：**偏好跟着备份走**（跨设备可携带的另一半）。
 *
 * ## 为什么偏好要单独一个成员，而不是塞进 `ConfigBackup`
 *
 * `ConfigBackup` 的语义是「**模型配置**」——档案、端点、Key、GitHub 仓库。它和凭据纠缠在
 * 一起（F6 之后 Key 一律脱敏），恢复它等于「重配一遍模型」。偏好不是这个意思：它回答的是
 * 「这个人喜欢怎么被服务」——要不要先给计划、跑完要不要响一声、断了要不要自动接着跑、
 * 危险操作问到多严。换台机器时，模型可以重配，**取向不该重来一遍**。
 *
 * 混在一起的直接坏处：`hasConfig = false` 的包（用户压根没配模型，只想搬数据）会连偏好
 * 一起搬不动；而脱敏逻辑（[com.beichen.polaris.core.BackupRedaction]）针对的是「像 Key 的
 * 字段」，偏好里混进来一个字符串型档位，将来某次正则收紧就可能把它一起抹成空。
 *
 * ## 哪些带、哪些不带
 *
 * | 项 | 带吗 | 为什么 |
 * |---|---|---|
 * | 计划模式 `planMode` | 带 | 纯取向，与设备无关 |
 * | 完成提醒 `completionNotify` | 带 | 同上（新机上系统通知权限还得单独授权，带了也不会突然开始弹） |
 * | 自动续跑 `autoResume` | 带 | 同上 |
 * | 审批档位 `approvalTier` | 带，但**只往严的方向** | 见 [resume] |
 * | 背景图 URI | **不带** | SAF 授权是**本机**的，换个设备读不到——正是 §11.21.3 ⑤ 踩过的坑（写回一个读不到的 URI 不报错，屏幕上什么都没有） |
 * | 背景浓度 | **不带** | 单独一个浓度没有意义：没有背景图时它不起作用，带过去只会让用户以为「背景还在」 |
 * | SSH 主机 / 端口 / 用户 / 私钥路径 | **不带** | 这是「这台机器怎么连」，换台机器往往连的是另一台 |
 * | API Key / 媒体 Key / GitHub PAT / 备用 Key | **不带** | 凭据（F6 / W-47 早已定论） |
 *
 * 一句话：**带的是「怎么被服务」，不带的是「这台机器怎么连、长什么样、拿什么钥匙」。**
 *
 * ## 为什么档位是单向棘轮
 *
 * 恢复备份是用户主动动作，看起来「备份说什么就是什么」才对。但档位是权限：把「完全放权」
 * 从另一台机器带过来，等于在新机上少问了很多次——而用户此刻的注意力在「把数据搬回来」，
 * 不在「新机的审批变松了」。这类放宽一旦发生**不报错、不弹窗**，只是以后少问一句。
 *
 * 所以规则是：**备份更严就采纳，更宽就不动，并在恢复回执里说清是哪一档、为什么没带。**
 * 用户真想要那份更宽的档位，恢复完去设置里点一下即可——那时他是清醒地看着这个选项点的。
 * 这与 `ApprovalTier.normalize` 的「坏配置永不放大权限」是同一条纪律。
 */
object PreferencePortability {

    /**
     * 备份件里的偏好快照。
     *
     * 每个字段都可空，null = **没记**（老备份件 / 用户从没设过），与 false 是两件事：
     * 前者恢复时一项不动，后者是「明确地关着」，要照着关。这个区别一旦抹平，
     * 老包恢复就会把用户新机上刚打开的开关全关掉——不报错，只是设置莫名其妙变回去了。
     */
    @Serializable
    data class Carried(
        val planMode: Boolean? = null,
        val completionNotify: Boolean? = null,
        val autoResume: Boolean? = null,
        /** 原始字符串（未 normalize），恢复时由 [ApprovalTier.normalize] 兜底。 */
        val approvalTier: String? = null
    ) {
        /** 包里到底记了几项（0 = 老包或全是 null，恢复时整节跳过）。 */
        val size: Int
            get() = listOfNotNull(planMode, completionNotify, autoResume, approvalTier).size
    }

    /** 本机当前值（由调用方从 ConfigStore 读出；本对象不认识存储）。 */
    data class Local(
        val planMode: Boolean,
        val completionNotify: Boolean,
        val autoResume: Boolean,
        /** 原始字符串，未 normalize。 */
        val approvalTier: String
    )

    /**
     * 恢复的判决结果。
     *
     * 可空字段 = **不写**（保持本机）。这不是「值为 null」，是「这次不碰这一项」——
     * 两者在调用侧长得一样，所以字段全部用 `Boolean?` / `String?` 而不是带默认值的非空类型。
     */
    data class Resume(
        val planMode: Boolean? = null,
        val completionNotify: Boolean? = null,
        val autoResume: Boolean? = null,
        val approvalTier: String? = null,
        /** 采纳的项数（含与本机同值的：那也算「按备份设置」）。 */
        val applied: Int = 0,
        /** 被按住的档位：本机保持的那一档（null = 没发生）。 */
        val tierHeld: String? = null,
        /** 备份里想要的、更宽松的那一档（[tierHeld] 非空时才有值）。 */
        val tierWanted: String? = null
    ) {
        /** 有东西可写吗（全 null 时调用方应整段跳过，别写一遍同值）。 */
        val anyChange: Boolean
            get() = planMode != null || completionNotify != null || autoResume != null ||
                approvalTier != null

        /**
         * 恢复回执里的那半句。没发生任何事时返回 null（调用方据此不提这一项）。
         *
         * 两段都要能单独成立：「偏好 3 项已按备份设置」与「审批档位保持本机的『逐步确认』
         * （备份里是更宽松的『完全放权』）」。前者说做了什么，后者说**没做什么以及为什么**——
         * 少后一句，用户在新机上看到档位没变，会以为恢复失败。
         */
        fun note(): String? {
            val parts = ArrayList<String>(2)
            if (applied > 0) parts += "偏好 $applied 项已按备份设置"
            if (tierHeld != null && tierWanted != null) {
                parts += "审批档位保持本机的「${ApprovalTier.shortNameOf(tierHeld)}」" +
                    "（备份里是更宽松的「${ApprovalTier.shortNameOf(tierWanted)}」，未采纳）"
            }
            return if (parts.isEmpty()) null else parts.joinToString("；")
        }
    }

    /**
     * 判决：把备份里那份偏好落到本机。
     *
     * 四条口径，每条都对着一种「不报错、只是悄悄变了」的坏法：
     *
     *  ① **null 不是 false**：包里没记的项不动。写成 `carried.planMode ?: false`
     *     就会把老包恢复成「所有开关都关掉」。
     *  ② **档位只往严的方向**：见类注释。比较用 [ApprovalTier.rankOf]，不自己写 `when`。
     *  ③ **同值也算采纳但不写**：[applied] 加一，字段仍为 null——写一遍同值会让
     *     「这次到底改了什么」变得看不出来，也让存储多一次无谓的落盘。
     *  ④ **认不出的档位按 [ApprovalTier.normalize] 退到智能审核**：备份件可能是手改的，
     *     也可能来自更老的版本。`"standard"` 这种大小写差异不该被当成「更宽」而拦掉。
     */
    fun resume(carried: Carried?, local: Local): Resume {
        if (carried == null || carried.size == 0) return Resume()

        var applied = 0
        var planMode: Boolean? = null
        var notify: Boolean? = null
        var autoResume: Boolean? = null
        var tier: String? = null
        var held: String? = null
        var wanted: String? = null

        carried.planMode?.let { v ->
            applied++
            if (v != local.planMode) planMode = v
        }
        carried.completionNotify?.let { v ->
            applied++
            if (v != local.completionNotify) notify = v
        }
        carried.autoResume?.let { v ->
            applied++
            if (v != local.autoResume) autoResume = v
        }
        carried.approvalTier?.let { raw ->
            val inTier = ApprovalTier.normalize(raw)
            val localTier = ApprovalTier.normalize(local.approvalTier)
            when {
                // 同档（含大小写/旧写法差异）：算采纳，不写
                inTier == localTier -> applied++
                // 更严：采纳
                ApprovalTier.rankOf(inTier) < ApprovalTier.rankOf(localTier) -> {
                    applied++
                    tier = inTier
                }
                // 更宽：按住，并把两边都说出来
                else -> {
                    held = localTier
                    wanted = inTier
                }
            }
        }
        return Resume(planMode, notify, autoResume, tier, applied, held, wanted)
    }

    /**
     * 导出侧要给用户看的一句（写在导出结果后面）。
     *
     * 为什么必须把**不带的东西**也说出来：用户换机恢复后找不到背景图、SSH 连不上，
     * 第一反应是「备份坏了」。一句「这些属于这台设备」把「坏了」变成「本来就不带」。
     * 反面教材是 W-47 之前那句与实现相反的文案（说「含 API Key」而实际不含）——
     * **说反了比不说更坏**。
     */
    const val EXCLUDED_NOTE: String =
        "背景图、SSH 连接、API Key 属于这台设备的设置，不随备份走"
}
