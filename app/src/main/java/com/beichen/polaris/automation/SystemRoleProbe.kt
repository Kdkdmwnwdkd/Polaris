package com.beichen.polaris.automation

import android.content.Context
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.automation.shizuku.ShizukuShell
import com.beichen.polaris.core.effects.SystemRole
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 读「这个应用占着什么系统角色」（总表 §11.21.4 未做项 ①）。
 *
 * 判定与文案在 [SystemRole]（零 Android、可全测）；这里只负责**跑三条查询**：
 *
 * ```
 * settings get secure default_input_method
 * cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME
 * settings get secure enabled_accessibility_services
 * ```
 *
 * 三条都是只读、无副作用的系统设置查询，不需要 root，Shizuku 通道就够。
 *
 * ## 为什么值得为一次卸载等半秒
 *
 * 默认输入法与默认桌面是**卸载后用户可能无法自救**的两项：打不出字、桌面空白，
 * 都只能进系统设置修。这一行提示出现的时刻是审批卡——用户还没点「允许」，
 * 是唯一还来得及改主意的时刻。代价是审批弹窗晚半秒出来，收益是避免一次降级。
 *
 * ## 失败一律退成「不说」
 *
 * 调试通道没开、命令超时、ROM 把这三条设置藏起来（部分国产 ROM 会）——都返回空串。
 * [SystemRole.warning] 拿到空集合就返回空串，审批卡与上一版逐字相同。
 * **不写「未发现风险」**：那是假承诺，用户会以为查过了。
 *
 * 超时按**整体**算 3 秒：三条命令各给 1 秒，但总预算封顶，避免一个 hang 住的
 * binder 调用把审批卡拖到用户以为卡死。
 */
object SystemRoleProbe {

    /** 整体预算。三条只读查询在真机上通常 100–400ms 一起跑完。 */
    private const val TOTAL_BUDGET_MS = 3_000L

    private const val CMD_INPUT_METHOD = "settings get secure default_input_method"
    private const val CMD_HOME =
        "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME"
    private const val CMD_A11Y = "settings get secure enabled_accessibility_services"

    /**
     * 目标包占了哪些角色；查询不可用或无角色时返回空集合。
     *
     * 注意返回值**分不出**「查了没有」与「没查成」——见 [SystemRole.warning] 的说明。
     */
    suspend fun rolesOf(pkg: String): Set<SystemRole.Role> =
        withTimeoutOrNull(TOTAL_BUDGET_MS) {
            val im = read(CMD_INPUT_METHOD)
            val home = read(CMD_HOME)
            val a11y = read(CMD_A11Y)
            SystemRole.rolesOf(pkg, im, home, a11y)
        } ?: run {
            AgentLogger.w("Approval", "系统角色查询超时，本次不给卸载提示（$pkg）")
            emptySet()
        }

    /**
     * 审批卡开头那一行；空串 = 不加任何提示。
     *
     * 应用名查不到时退回包名——「「com.sogou.input」是你当前的默认输入法」比
     * 只说「它是默认输入法」更能对上号（用户可能不认识包名，但能看见那个括号）。
     */
    suspend fun warningFor(context: Context, pkg: String): String {
        val roles = rolesOf(pkg)
        if (roles.isEmpty()) return ""
        val label = runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault("")
        return SystemRole.warning(pkg, roles, label)
    }

    /**
     * 跑一条查询，取 stdout。
     *
     * Shizuku UserService 不可用时返回空串而不是抛：这条通道只影响「提示多不多」，
     * 不该让一次卸载失败。`execViaUserService` 自己已经吞了异常并返回 null。
     */
    private suspend fun read(command: String): String =
        runCatching { ShizukuShell.execViaUserService(command, timeoutSec = 1)?.stdout.orEmpty() }
            .getOrDefault("")
}
