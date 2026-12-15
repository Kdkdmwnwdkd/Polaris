package com.beichen.polaris.automation

import android.Manifest
import android.content.Context
import android.os.Build
import kotlinx.serialization.json.JsonObject
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.agent.Playbook
import com.beichen.polaris.core.effects.PermissionHolders
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 读「同一项权限还有哪些 App 持有」（总表 §11.21.4 未做项 ⑤）。
 *
 * 判定与文案在 [PermissionHolders]（零 Android、可全测）；这里只负责**查一次系统**：
 * `PackageManager.getPackagesHoldingPermissions`。不需要 Shizuku，也不跑 shell——
 * 权限持有者是包管理器里的公开事实，只读、无副作用。
 *
 * 失败一律退成空串（审批卡与上一版逐字相同）：查询轮不到让一次点击失败。
 * 整体预算 800ms：真机上通常十几毫秒，封顶只是防一个卡住的 binder 调用拖住审批卡。
 */
object PermissionHolderProbe {

    private const val BUDGET_MS = 800L

    /** 从调用参数取动作文案（`text` / `label` 等），再决定要不要查。 */
    suspend fun noteFor(context: Context, args: JsonObject): String =
        noteFor(context, Playbook.actionOf(args))

    /**
     * 这次审批该补的那一句；不是撤销权限类动作、查不到、或没有其他持有者时返回空串。
     *
     * 先用纯函数 [PermissionHolders.permissionOf] 收窄，绝大多数点击在查系统之前就返回。
     */
    suspend fun noteFor(context: Context, action: String): String {
        val permission = PermissionHolders.permissionOf(action) ?: return ""
        return withTimeoutOrNull(BUDGET_MS) {
            runCatching {
                PermissionHolders.note(permission, holdersOf(context, permission))
            }.getOrDefault("")
        } ?: run {
            AgentLogger.w("Approval", "权限持有者查询超时（${permission.label}），本次不补这一行")
            ""
        }
    }

    /** 持有该项权限的其他 App 数（排除北辰自己、去重）。 */
    private fun holdersOf(context: Context, permission: PermissionHolders.Permission): Int {
        val pm = context.packageManager
        val held = permissionNames(permission).flatMap { name ->
            runCatching {
                pm.getPackagesHoldingPermissions(arrayOf(name), 0).map { it.packageName }
            }.getOrDefault(emptyList())
        }
        return PermissionHolders.countOf(held, context.packageName)
    }

    /**
     * 人话权限类别 → Android 权限名。
     *
     * 通知在 Android 13 之前不是运行时权限、相册在 13 起换了新的媒体权限：
     * 低版本返回空表（查到 0 → 不出声），不拿读存储权限冒充相册权限。
     */
    private fun permissionNames(permission: PermissionHolders.Permission): List<String> = when (permission) {
        PermissionHolders.Permission.NOTIFICATION ->
            if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        PermissionHolders.Permission.LOCATION -> listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        PermissionHolders.Permission.CAMERA -> listOf(Manifest.permission.CAMERA)
        PermissionHolders.Permission.MICROPHONE -> listOf(Manifest.permission.RECORD_AUDIO)
        PermissionHolders.Permission.CONTACTS -> listOf(Manifest.permission.READ_CONTACTS)
        PermissionHolders.Permission.PHOTOS ->
            if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.READ_MEDIA_IMAGES)
            else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
}
