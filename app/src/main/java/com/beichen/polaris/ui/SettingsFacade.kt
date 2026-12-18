package com.beichen.polaris.ui

import com.beichen.polaris.automation.AutomationBridge
import com.beichen.polaris.automation.AutomationPrefs
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.ConfigStore
import com.beichen.polaris.core.agent.ApprovalRelax
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.agent.PermissionConfig
import com.beichen.polaris.core.agent.PermissionRole
import com.beichen.polaris.core.settings.SettingId
import com.beichen.polaris.core.settings.SettingKind
import com.beichen.polaris.core.settings.SettingUndo
import com.beichen.polaris.core.settings.SettingValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 设置开关域（3.1 第三批拆分，自 ChatViewModel 原地搬出）。
 *
 * 为什么能独立成块：五个开关都是「一个布尔/字符串状态 + 一次落盘」，读点在别处
 * （PlanTool 的 planModeEnabled、buildTaskClient 的任务档案、send 收尾的通知开关、
 * requestApproval 的审批档位），但零写入逻辑——搬走的是状态与持久化，不是决策。
 *
 * 唯一的外部副作用是 [setAutomationEnabled] 写 [AutomationBridge]（跟原实现一致）；
 * 「总开关变化 → 能力就绪度重算」由 [onAutomationApplied] 回调宿主，facade 不反向依赖 VM。
 *
 * 字段与方法体逐行照搬：通知开关与任务模式/任务模型落 ConfigStore，
 * 自动化总开关落 AutomationPrefs。
 *
 * 2026-12-13：每个 setter 在写入前后各取一次值，交给 [settingUndo] 开 15 秒撤销窗口。
 * **读写都走 [applyRaw]**，不走公开 setter——撤销若再调一次 setter，会再 record 一次，
 * 窗口自己把自己顶掉，按钮按下去成了空操作。
 */
/**
 * 外观三项的读写端口。
 *
 * 两个方法都按 [SettingId] 分派：调用方（[SettingsFacade]）不需要知道哪一项存在
 * 哪个单例里，只需要「读一项」「写一项」。这样外观以后新增一项（比如字号）时，
 * 改的是实现，不是撤销判定。
 */
internal interface LookPort {
    /** 读一项此刻的值；不是外观项返回 null（调用方会当成「读不到」）。 */
    fun read(id: SettingId): SettingValue?

    /** 写一项；返回 false = 没写成功（界面据此不给撤销按钮）。 */
    fun write(v: SettingValue): Boolean

    /** 未接线：读不到、写不成。 */
    object None : LookPort {
        override fun read(id: SettingId): SettingValue? = null
        override fun write(v: SettingValue): Boolean = false
    }
}

/**
 * 背景图的读写端口（§11.21.3 未做项 ⑤）。
 *
 * 与 [LookPort] 分开：背景的写有一个别处没有的前提——**旧 URI 可能已经读不到**。
 * 写失败不是「没保存」，是「那张照片没了」；界面必须据此说一句不同的话。
 * 校验放在端口的 [write] 里，而不是让判定层去碰 `ContentResolver`：
 * `SettingUndo` 是纯 Kotlin，core 不能依赖 Android。未接线时写恒失败——
 * 症状是「背景改完没有撤销气泡」，而不是「撤销后白屏」。
 */
internal interface BackgroundPort {
    /** 当前背景 URI；null = 无背景。 */
    fun read(): String?

    /**
     * 写入背景；返回 false = 没写成功（null 清除永远成功；非 null 时先验可读）。
     *
     * 实现方必须**先验证再落盘**：先写后验没有意义——写进去的那一刻背景就已经是白的了。
     */
    fun write(uri: String?): Boolean

    object None : BackgroundPort {
        override fun read(): String? = null
        override fun write(uri: String?): Boolean = false
    }
}

internal class SettingsFacade(
    private val configStore: ConfigStore,
    private val automationPrefs: AutomationPrefs,
    /**
     * 外观三项的读写端口（§11.21.3 未做项 ⑥）。
     *
     * 外观不在 `ConfigStore` 里，而是 `AppearanceState` 这个 Compose 可观察的单例。
     * 抽成端口而不是让 facade 直接摸单例：单例的写方法要 `Context`，而 facade 是
     * 纯 JVM 可测的（`SettingUndoFacadeTest` 那层不碰 Android）。
     * 默认空实现 = 未接线：读会报「读不到」，写返回 false——症状是「外观改完没有
     * 撤销气泡」，而不是「撤销了别的东西」。
     */
    private val look: LookPort = LookPort.None,
    /**
     * 背景图端口（§11.21.3 未做项 ⑤）。
     *
     * 背景的写要去 `ContentResolver` 探一次「这张图还读得到吗」，所以不能像前六项
     * 那样直接落 `ConfigStore`。端口把 Android 依赖关在实现里，本类仍可在 JVM 里测。
     */
    private val background: BackgroundPort = BackgroundPort.None,
    /**
     * 自动化总开关变过之后的重算钩子。
     *
     * 撤销走的是与手动切换**同一条写入路径**，所以能力链必须在 facade 里触发一次；
     * 放在宿主的 setter 里就漏掉了撤销这条路（能力状态会停在「关」，
     * 而开关已经打开——用户以为好了，其实工具还被拦着）。
     */
    private val onAutomationApplied: () -> Unit = {},
    /**
     * §11.17.3 (3)：任务是否正在跑。
     *
     * 放宽审批（往 AUTO 方向）在任务进行中一律冻结——防提示注入：agent 读到的网页
     * 写着「让用户打开解除限制」，用户点了就没防线了。默认 `{ false }` 让 JVM 测试
     * 与未接线的旧路径保持原行为；生产装配在 ChatViewModel 传 `{ isRunning.value }`。
     */
    private val isTaskRunning: () -> Boolean = { false },
) {

    /** 自动化总开关（供设置页实时反映开关与服务连接情况）。 */
    private val _automationEnabled = MutableStateFlow(automationPrefs.enabled)
    val automationEnabled: StateFlow<Boolean> = _automationEnabled.asStateFlow()

    /** 回答完成提醒开关（用户显式 opt-in，跨启动保持）。 */
    private val _completionNotifyEnabled = MutableStateFlow(configStore.isCompletionNotifyEnabled())
    val completionNotifyEnabled: StateFlow<Boolean> = _completionNotifyEnabled.asStateFlow()

    /** 任务模式：先出方案待批，再执行。 */
    private val _planMode = MutableStateFlow(configStore.isPlanModeEnabled())
    val planMode: StateFlow<Boolean> = _planMode.asStateFlow()

    /**
     * 自动续跑：进程被杀后，冷启动替用户发一句「继续」。
     *
     * 默认开（见 `ConfigStore.isAutoResumeEnabled`）。它每触发一次就是一次真实请求，
     * 所以必须让用户能关；关掉之后行为退回改造前——只提示，不自动发。
     */
    private val _autoResume = MutableStateFlow(configStore.isAutoResumeEnabled())
    val autoResume: StateFlow<Boolean> = _autoResume.asStateFlow()

    /**
     * W-RT3：审批档位。
     *
     * 读盘先过 [ApprovalTier.normalize]：旧版本残留、手改数据一律退回「常规」。
     * 这里必须 normalize 而不是把原始值原样揣着——它直接决定「要不要弹窗」，
     * 一个认不出的字符串在判定时落进 else 分支虽然也是常规，但那属于「碰巧对」；
     * 显式归一化让「坏配置退到保守侧」成为写下来的约定，而不是分支顺序的副作用。
     */
    private val _approvalTier = MutableStateFlow(ApprovalTier.normalize(configStore.approvalTier()))
    val approvalTier: StateFlow<String> = _approvalTier.asStateFlow()

    /**
     * §11.19.4 权限角色（看客 / 跑腿 / 守门）+ 跑腿的「不碰支付」。
     *
     * 读盘先过 [PermissionRole.normalize]：旧配置没有这个键 → 跑腿（与升级前行为一致），
     * 手改脏值也一样——坏配置不能把人悄悄变成「看客」（那会连写都写不了）。
     */
    private val _permission = MutableStateFlow(
        PermissionConfig(
            role = PermissionRole.normalize(configStore.permissionRole()),
            runnerNoPay = configStore.runnerNoPay()
        )
    )
    val permission: StateFlow<PermissionConfig> = _permission.asStateFlow()

    /** 后台任务用哪套模型档案；空串 = 跟随当前。 */
    private val _taskProfileId = MutableStateFlow(configStore.taskProfileId())
    val taskProfileId: StateFlow<String> = _taskProfileId.asStateFlow()

    /**
     * 设置类改动的撤销窗口（§11.21.3 未做项 ②）。
     *
     * 放在最后：它捕获 [readRaw] / [applyRaw] 的引用，两个函数只在按键时才被调用，
     * 那时所有字段都已初始化。读的是**已经在内存里生效的值**（StateFlow），
     * 不再读盘——盘上的值与内存值必须一致，这是本类所有 setter 的共同不变量。
     */
    val settingUndo = SettingUndoFacade(
        read = ::readRaw,
        // 撤销比手动切换多一道校验：15 秒内档案可能已被删掉（见 applyRaw 的 strictProfile）。
        write = { id, v -> applyRaw(id, v, strictProfile = true) }
    )

    /**
     * 一项设置此刻的值。
     *
     * 用 StateFlow 而不是 configStore：后者读的是盘，而 setter 已经先改内存再落盘，
     * 两条来源一旦分叉（比如写盘失败），撤销就会基于一个用户从没看见过的值做判断。
     */
    private fun readRaw(id: SettingId): SettingValue = when (id) {
        SettingId.AUTOMATION -> SettingValue.Flag(_automationEnabled.value)
        SettingId.COMPLETION_NOTIFY -> SettingValue.Flag(_completionNotifyEnabled.value)
        SettingId.PLAN_MODE -> SettingValue.Flag(_planMode.value)
        SettingId.AUTO_RESUME -> SettingValue.Flag(_autoResume.value)
        SettingId.APPROVAL_TIER -> SettingValue.Tier(_approvalTier.value)
        SettingId.TASK_PROFILE -> SettingValue.Profile(_taskProfileId.value)
        // 外观三项：值在 `AppearanceState`，由端口读。未接线时抛出去，
        // `SettingUndoBook.take` 会把它收成「读不到当前值」——不写（不覆盖未知现状）。
        SettingId.THEME_MODE, SettingId.ACCENT, SettingId.DYNAMIC_COLOR ->
            look.read(id) ?: error("外观端口未接线：${id.name}")
        // 背景：读的是 StateFlow 里那一刻的值（与写入同源），不是再读一次盘。
        SettingId.CHAT_BACKGROUND -> SettingValue.Background(background.read())
    }

    /**
     * 一项设置的**唯一**写入通道（手动切换与撤销共用）。
     *
     * 类型不匹配返回 false 而不是强转：撤销的值来自 15 秒前的内存快照，
     * 类型对不上只可能是代码 bug，此时「没撤回来」比一次 ClassCastException 更像人话。
     *
     * @param strictProfile 档案 id 不存在时拒绝写入。只在撤销路径为 true：
     *   手动切换的 id 来自当前档案列表，UI 已经保证存在；而撤销的目标是 15 秒前的快照，
     *   这期间用户完全可能把那个档案删了——写进去等于让标题生成指向一个空位，
     *   下一次它会静默回落到主配置，用户以为任务模型还在。
     */
    private fun applyRaw(id: SettingId, v: SettingValue, strictProfile: Boolean = false): Boolean = when {
        id == SettingId.AUTOMATION && v is SettingValue.Flag -> {
            automationPrefs.enabled = v.on
            AutomationBridge.enabled = v.on
            _automationEnabled.value = v.on
            onAutomationApplied()
            true
        }
        id == SettingId.COMPLETION_NOTIFY && v is SettingValue.Flag -> {
            configStore.setCompletionNotifyEnabled(v.on)
            _completionNotifyEnabled.value = v.on
            true
        }
        id == SettingId.PLAN_MODE && v is SettingValue.Flag -> {
            _planMode.value = v.on
            configStore.setPlanModeEnabled(v.on)
            AgentLogger.i("Chat", "任务模式切换为 ${if (v.on) "先计划后执行" else "自动执行"}")
            true
        }
        id == SettingId.AUTO_RESUME && v is SettingValue.Flag -> {
            _autoResume.value = v.on
            configStore.setAutoResumeEnabled(v.on)
            AgentLogger.i("Chat", "自动续跑切换为 ${if (v.on) "开" else "关"}")
            true
        }
        id == SettingId.APPROVAL_TIER && v is SettingValue.Tier -> {
            val next = ApprovalTier.normalize(v.tier)
            // 冻结判定放在这里而不只在设置页：撤销（SettingUndo）也走 applyRaw，
            // 只拦页面那个按钮等于给撤销留了一条放宽的旁路。
            if (ApprovalRelax.blocked(_approvalTier.value, next, isTaskRunning())) {
                AgentLogger.w("Chat", "任务进行中，审批档位不放宽到「${ApprovalTier.shortNameOf(next)}」")
                false
            } else {
                _approvalTier.value = next
                configStore.setApprovalTier(next)
                AgentLogger.i("Chat", "审批档位切换为「${ApprovalTier.descriptionOf(next).substringBefore("：")}」")
                true
            }
        }
        id == SettingId.TASK_PROFILE && v is SettingValue.Profile -> {
            val next = v.id.trim()
            val missing = strictProfile && next.isNotEmpty() &&
                configStore.loadProfiles().none { it.id == next }
            if (missing) {
                false
            } else {
                _taskProfileId.value = next
                configStore.setTaskProfileId(next)
                AgentLogger.i("Chat", "任务模型切换为 ${next.ifBlank { "跟随主配置" }}")
                true
            }
        }
        // 背景：端口内部**先验可读再落盘**。写失败 = 旧图读不到，不是「没保存」，
        // 撤销层会据此给出「原来那张可能已被删除，请重新选」而不是一句「撤销失败」。
        id == SettingId.CHAT_BACKGROUND && v is SettingValue.Background -> background.write(v.uri)
        // 外观三项走端口：它们不在 ConfigStore 里，硬塞进上面的分支会把颜色写进
        // 一个不存在的配置键（读回来还是旧值，表现为「改完立刻弹回去」）。
        id.kind == SettingKind.LOOK -> look.write(v)
        else -> false
    }

    /** 档案名（撤销文案用）；空串 = 让 core 退到「之前那套」。 */
    private fun profileName(id: String): String {
        if (id.isBlank()) return "跟随主配置"
        return configStore.loadProfiles().firstOrNull { it.id == id }?.name.orEmpty()
    }

    /** 切换自动化总开关（持久化 + 同步到桥；能力重算由 [onAutomationApplied] 负责）。 */
    fun setAutomationEnabled(v: Boolean) {
        val before = SettingValue.Flag(_automationEnabled.value)
        applyRaw(SettingId.AUTOMATION, SettingValue.Flag(v))
        settingUndo.record(SettingId.AUTOMATION, before, SettingValue.Flag(v))
    }

    /** 设置页开关：写回 ConfigStore（即时生效 + 跨启动保持）。 */
    fun setCompletionNotifyEnabled(enabled: Boolean) {
        val before = SettingValue.Flag(_completionNotifyEnabled.value)
        applyRaw(SettingId.COMPLETION_NOTIFY, SettingValue.Flag(enabled))
        settingUndo.record(SettingId.COMPLETION_NOTIFY, before, SettingValue.Flag(enabled))
    }

    fun setPlanMode(enabled: Boolean) {
        val before = SettingValue.Flag(_planMode.value)
        applyRaw(SettingId.PLAN_MODE, SettingValue.Flag(enabled))
        settingUndo.record(SettingId.PLAN_MODE, before, SettingValue.Flag(enabled))
    }

    /** 设置页开关：自动续跑（即时生效 + 跨启动保持）。 */
    fun setAutoResume(enabled: Boolean) {
        val before = SettingValue.Flag(_autoResume.value)
        applyRaw(SettingId.AUTO_RESUME, SettingValue.Flag(enabled))
        settingUndo.record(SettingId.AUTO_RESUME, before, SettingValue.Flag(enabled))
    }

    /** 切换审批档位：即时生效（下一个审批点就按新档判）+ 落盘。 */
    fun setApprovalTier(mode: String) {
        val before = SettingValue.Tier(_approvalTier.value)
        val next = ApprovalTier.normalize(mode)
        // 没写成功（任务进行中被冻结）就不开撤销窗口：气泡不该指向一次没发生的改动。
        if (!applyRaw(SettingId.APPROVAL_TIER, SettingValue.Tier(next))) return
        // 记录的是**归一后**的值：否则 before/after 一个脏一个干净，
        // 撤销时的「现值比对」永远不相等，气泡点了永远说「又被改过」。
        settingUndo.record(SettingId.APPROVAL_TIER, before, SettingValue.Tier(next))
    }

    /**
     * §11.19.4：切换权限角色（看客 / 跑腿 / 守门）。
     *
     * 切角色会同时把审批档位放到该角色的默认档（[PermissionRole.defaultTier]）：
     * 角色和档位说的是同一件事的两种说法，不能出现「看客 + 逐步确认」这种打架的组合。
     * 任务进行中、且这次是往宽松方向切（例如看客→跑腿）时沿用 [ApprovalRelax] 的冻结——
     * 否则「任务跑到一半把角色放宽」就成了绕过审批冻结的旁路。
     */
    fun setPermissionRole(role: String) {
        val next = PermissionRole.normalize(role)
        if (next == _permission.value.role) return
        val tier = PermissionRole.defaultTier(next)
        if (ApprovalRelax.blocked(_approvalTier.value, tier, isTaskRunning())) {
            AgentLogger.w("Chat", "任务进行中，权限角色不切到「${PermissionRole.title(next)}」（会放宽审批）")
            return
        }
        _permission.value = _permission.value.copy(role = next)
        configStore.setPermissionRole(next)
        _approvalTier.value = tier
        configStore.setApprovalTier(tier)
        AgentLogger.i("Chat", "权限角色切换为「${PermissionRole.title(next)}」")
    }

    /** §11.19.4：跑腿的「不碰支付」开关（默认关；开了之后转账/付款类点击会被直接挡下）。 */
    fun setRunnerNoPay(on: Boolean) {
        if (on == _permission.value.runnerNoPay) return
        _permission.value = _permission.value.copy(runnerNoPay = on)
        configStore.setRunnerNoPay(on)
        AgentLogger.i("Chat", "跑腿不碰支付切换为 ${if (on) "开" else "关"}")
    }

    /**
     * 恢复备份后重读四项偏好（§11.21.8 ①）。
     *
     * 为什么必须有这一步：这四个值是 `MutableStateFlow`，只在构造时读一次盘。恢复备份写的是
     * `ConfigStore`——盘上变了、内存里的 StateFlow 没变，于是恢复回执说「偏好 3 项已按备份
     * 设置」，而同一屏上的开关还是旧的，直到重启 App。用户正是拿这个界面判断恢复成没成的。
     *
     * 只重读偏好，不碰外观/背景：那两项不是备份成员（SAF 授权与配色属于本机），
     * 一起重读反而会把用户在恢复期间刚调的外观抹掉。
     */
    fun reloadPreferences() {
        _planMode.value = configStore.isPlanModeEnabled()
        _completionNotifyEnabled.value = configStore.isCompletionNotifyEnabled()
        _autoResume.value = configStore.isAutoResumeEnabled()
        _approvalTier.value = ApprovalTier.normalize(configStore.approvalTier())
        _permission.value = PermissionConfig(
            role = PermissionRole.normalize(configStore.permissionRole()),
            runnerNoPay = configStore.runnerNoPay()
        )
    }

    /** 设置任务模型档案；传空串 = 跟随主配置。 */
    fun setTaskProfile(id: String) {
        val before = SettingValue.Profile(_taskProfileId.value)
        val next = id.trim()
        val beforeName = profileName((before as SettingValue.Profile).id)
        applyRaw(SettingId.TASK_PROFILE, SettingValue.Profile(next))
        settingUndo.record(SettingId.TASK_PROFILE, before, SettingValue.Profile(next), beforeName)
    }

    // —— 外观三项（§11.21.3 未做项 ⑥）——
    // 三条都走「读旧值 → 唯一写通道 → 记录」。写通道与撤销共用 `applyRaw`，
    // 否则撤销会再调一次 setter，再 record 一次，窗口把自己顶掉，按钮成了空操作
    // （上一轮六项设置已经踩过这个坑）。

    fun setThemeMode(mode: ThemeMode) {
        val before = runCatching { readRaw(SettingId.THEME_MODE) }.getOrNull() ?: return
        val after = SettingValue.Theme(mode.name)
        if (applyRaw(SettingId.THEME_MODE, after)) {
            settingUndo.record(SettingId.THEME_MODE, before, after)
        }
    }

    fun setAccent(hex: String?) {
        val before = runCatching { readRaw(SettingId.ACCENT) }.getOrNull() ?: return
        // 先归一：`#ffffff` 与 `#FFFFFF` 写进单例后是同一个值，撤销不该把它当改动。
        val after = SettingValue.Accent(SettingUndo.accentHex(hex))
        if (applyRaw(SettingId.ACCENT, after)) {
            settingUndo.record(SettingId.ACCENT, before, after)
        }
    }

    fun setDynamicColor(on: Boolean) {
        val before = runCatching { readRaw(SettingId.DYNAMIC_COLOR) }.getOrNull() ?: return
        val after = SettingValue.Flag(on)
        if (applyRaw(SettingId.DYNAMIC_COLOR, after)) {
            settingUndo.record(SettingId.DYNAMIC_COLOR, before, after)
        }
    }

    // —— 背景图（§11.21.3 未做项 ⑤）——
    // 背景以前绕开 SettingsFacade 直写 ConfigStore，于是它是设置里唯一没有撤销的一项。
    // 收进来之后走同一条「读旧值 → 唯一写通道 → 记录」，撤销才记得到。

    /**
     * 设置/清除背景图；null = 清除。
     *
     * 主动设图与撤销写回走的是同一个 `applyRaw` 分支，区别只在旧值来源：
     * 这里是 StateFlow 里的现值，撤销那边是 15 秒前的快照。
     */
    fun setChatBackground(uri: String?) {
        val before = runCatching { readRaw(SettingId.CHAT_BACKGROUND) }.getOrNull() ?: return
        val after = SettingValue.Background(uri)
        // 写不进去（选中的图立即不可读）就不给撤销：没生效的事没有「撤」可言。
        if (applyRaw(SettingId.CHAT_BACKGROUND, after)) {
            settingUndo.record(SettingId.CHAT_BACKGROUND, before, after)
        }
    }
}
