package com.beichen.polaris.ui

import com.beichen.polaris.automation.AutomationBridge
import com.beichen.polaris.automation.AutomationPrefs
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.ConfigStore
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.settings.SettingId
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
internal class SettingsFacade(
    private val configStore: ConfigStore,
    private val automationPrefs: AutomationPrefs,
    /**
     * 自动化总开关变过之后的重算钩子。
     *
     * 撤销走的是与手动切换**同一条写入路径**，所以能力链必须在 facade 里触发一次；
     * 放在宿主的 setter 里就漏掉了撤销这条路（能力状态会停在「关」，
     * 而开关已经打开——用户以为好了，其实工具还被拦着）。
     */
    private val onAutomationApplied: () -> Unit = {},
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
            _approvalTier.value = next
            configStore.setApprovalTier(next)
            AgentLogger.i("Chat", "审批档位切换为「${ApprovalTier.descriptionOf(next).substringBefore("：")}」")
            true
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
        applyRaw(SettingId.APPROVAL_TIER, SettingValue.Tier(next))
        // 记录的是**归一后**的值：否则 before/after 一个脏一个干净，
        // 撤销时的「现值比对」永远不相等，气泡点了永远说「又被改过」。
        settingUndo.record(SettingId.APPROVAL_TIER, before, SettingValue.Tier(next))
    }

    /** 设置任务模型档案；传空串 = 跟随主配置。 */
    fun setTaskProfile(id: String) {
        val before = SettingValue.Profile(_taskProfileId.value)
        val next = id.trim()
        val beforeName = profileName((before as SettingValue.Profile).id)
        applyRaw(SettingId.TASK_PROFILE, SettingValue.Profile(next))
        settingUndo.record(SettingId.TASK_PROFILE, before, SettingValue.Profile(next), beforeName)
    }
}
