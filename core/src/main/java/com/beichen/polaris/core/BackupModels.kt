package com.beichen.polaris.core

import kotlinx.serialization.Serializable

/**
 * 功能五（P1-4b）：全局备份/恢复的数据契约。
 *
 * 备份件是一个 ZIP，按语义成员组织（见 [BackupArchive]）：
 *  - manifest.json      —— [BackupManifest]：自描述信封（版本/时间/条数），恢复前先验它
 *  - conversations.json —— ConversationStore 全量快照（含轮次变体与 token 用量）
 *  - memories.json      —— MemoryStore 全量快照
 *  - config.json        —— [ConfigBackup]：模型配置档案等（可缺省：老备份件没有）
 *  - prompts.json       —— PromptStore 全量快照（hotfix28 补入：提示词库当初漏挂挡，
 *    真机反馈「备份只备聊天记录」——用户自建的快捷指令也该跟着走）
 *  - keypool.json       —— 备用 Key 池（W-26；Key 已脱敏）
 *  - pits.json          —— 坑图（§11.21.8；**只含能跨设备成立的条目**，坐标类在
 *    导出侧就已被剔除，见 `PitPortability`）
 *  - preferences.json   —— 偏好（§11.21.8 未做项 ①：计划模式 / 完成提醒 / 自动续跑 /
 *    审批档位；**只含与设备无关的取向**，背景图与 SSH 属于本机设置，见 `PreferencePortability`）
 *  - dependencies.json  —— 动作后果的自定义规则（§11.21.4 ④；用户自己写的语义依赖，
 *    恢复时**合并**：本机已有的动作词保留，包里多出来的补进来）
 *
 * 设计取舍：
 *  - **恢复走公开 API**（ConfigStore.restoreFrom / ConversationStore.replaceAll /
 *    MemoryStore.restoreAll / PromptStore.restoreAll），不直接搬 raw prefs 文件——
 *    公开 API 自带净化与迁移，换 raw 文件会绕过 ConfigSanitizer 与 turns 迁移，
 *    脏数据直接复活；
 *  - manifest 必存且先行校验：版本不认识/条数异常时恢复直接拒绝，
 *    避免把半成品包灌进生产数据（「给了个坏包也不能毁了好数据」）；
 *  - **W-47 起 PAT 不再进 ZIP**：备份件常被存到网盘/微信，明文 token 外流等于送仓库权限；
 *    恢复时若备份不带 PAT，则沿用本机已存的 PAT（见 `ConfigStore.restoreFrom`）。
 *  - 模型 Key / 媒体 Key / 备用 Key 池**也不再进 ZIP**（审计 F6，2026-11-10）：与 PAT 同一个
 *    理由——包会被存到网盘、发微信。脱敏在线上 JSON 层做（见 `BackupRedaction`），
 *    恢复时按 id 沿用本机已填的值。代价是跨设备恢复要重填 Key，导出文案会说清这一点。
 */
@Serializable
data class BackupManifest(
    /** 备份格式版本；[BackupArchive.VERSION] 不认识的大版本号 → 拒绝恢复。 */
    val version: Int,
    /** 备份创建时间（epoch millis，UI 展示用）。 */
    val createdAt: Long,
    /** 会话条数（与 conversations.json 实际条数一致性校验）。 */
    val conversationCount: Int,
    /** 记忆条数。 */
    val memoryCount: Int,
    /** 是否携带模型配置（false = 老备份件或用户无配置，恢复时不动现有配置）。 */
    val hasConfig: Boolean,
    /**
     * 提示词条数（hotfix28）。默认 0 = 老备份件没带提示词库，
     * 恢复时不动现有提示词（与 [hasConfig] 同款前向兼容纪律）。
     */
    val promptCount: Int = 0,
    /** 是否携带提示词库（hotfix28；false = 老备份件，恢复时跳过该成员）。 */
    val hasPrompts: Boolean = false,
    /**
     * 坑图条数（§11.21.8）。默认 0 = 老备份件没带坑图，恢复时**合并**而不是清空。
     *
     * 为什么与 [memoryCount] 不同（那个是覆盖）：坑图是两台机器各自积累的经验，
     * 覆盖会把本机攒的抹掉；记忆是同一份文档的两个副本，合并反而会造出用户没写过的内容。
     * 详见 `PitPortability` 类注释。
     */
    val pitCount: Int = 0,
    /** 是否携带坑图（false = 老备份件）。 */
    val hasPits: Boolean = false,
    /**
     * 是否携带偏好（§11.21.8 未做项 ①）。
     *
     * 偏好不是数组，没有「条数」可对——所以这里只有开关，没有 count 字段。校验的契约也因此
     * 简单：声明带了就必须有该成员，成员在就不管它记了几项（可能一项都没记，那也是合法的
     * 「这台机器从没设过」，恢复时整节跳过）。
     */
    val hasPreferences: Boolean = false,
    /**
     * 判据条数（§11.21.8 ①）。默认 0 = 老备份件没带判据库，恢复时**合并**而不是清空。
     *
     * 与 [pitCount] 同一条理由：两台机器各自学会的「这类事做完长什么样」是经验，
     * 不是同一份文档的两个副本。条数只做一致性校验（成员存在但条数对不上 → 拒收），
     * 它与「有几类任务」无关——库里一个任务类只有一条。
     */
    val criteriaCount: Int = 0,
    /** 是否携带判据库（false = 老备份件）。 */
    val hasCriteria: Boolean = false,
    /**
     * 自定义语义依赖规则条数（§11.21.4 ④）。默认 0 = 老备份件没带；
     * 恢复时**合并**而不是覆盖（同坑图 / 判据库：两台机器各自写的表是各自的经验）。
     */
    val dependencyCount: Int = 0,
    /** 是否携带自定义语义依赖规则（false = 老备份件）。 */
    val hasDependencies: Boolean = false
)

/**
 * 模型配置备份（对应 ConfigStore 的 SharedPreferences 语义键）。
 *
 * profilesJson 存**原始 JSON 文本**而非结构化 List<ModelProfile>：
 * 恢复路径与 ConfigStore.loadProfiles 共用同一份解码逻辑（含 ignoreUnknownKeys），
 * 备份件里多几个将来加的字段也不会让恢复失败；结构化拷贝反而要在两边同步演化。
 */
@Serializable
data class ConfigBackup(
    val profilesJson: String? = null,
    val activeProfileId: String? = null,
    val favoriteModels: List<String> = emptyList(),
    /** media_key_<providerId> → key（providerId 是开放集合，用 Map 承载）。 */
    val mediaKeys: Map<String, String> = emptyMap(),
    val githubOwner: String? = null,
    val githubRepo: String? = null,
    val githubPat: String? = null,
    val githubWorkflow: String? = null
)
