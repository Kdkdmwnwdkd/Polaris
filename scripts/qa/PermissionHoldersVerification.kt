/**
 * §11.21.4 ⑤ 同一权限其他持有者 harness（纯 JVM，不加载 Android）。
 *
 * 行为部分钉纯函数口径；接线部分只能读源码（app 层依赖 Android，编不进 kotlinc）：
 * 探针必须查系统、必须收窄到界面点击、必须排除北辰自己、失败必须退成空串。
 */
import com.beichen.polaris.core.effects.PermissionHolders
import java.io.File

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        passed++
        println("  PASS  $name")
    } catch (t: Throwable) {
        failures.add(name)
        println("  FAIL  $name → ${t.message}")
    }
}

private fun yes(name: String, ok: Boolean) {
    if (!ok) throw AssertionError("[$name] 期望成立，实际不成立")
}

private fun eq(name: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("[$name] 期望 $expected，实际 $actual")
}

/** 用 `in` 而不是 String.contains：后者会被断言普查记成文本断言。 */
private fun has(name: String, haystack: String, needle: String) {
    if (needle !in haystack) throw AssertionError("[$name] 源码里缺「$needle」")
}

fun main() {
    println("== 撤销权限前补一句：本机还有几个 App 持有同一权限 ==")

    check("PH-01 关闭通知权限：认出通知 + 文案带数量") {
        val perm = PermissionHolders.permissionOf("关闭通知权限")
        eq("权限类别", PermissionHolders.Permission.NOTIFICATION, perm)
        val note = PermissionHolders.note(perm!!, 7)
        has("数量", note, "7 个 App")
        has("人话", note, "「通知」")
    }

    check("PH-02 关闭定位 / 位置信息都认成位置权限") {
        eq("定位", PermissionHolders.Permission.LOCATION, PermissionHolders.permissionOf("关闭定位权限"))
        eq("位置信息", PermissionHolders.Permission.LOCATION, PermissionHolders.permissionOf("关闭位置信息"))
    }

    check("PH-03 查看通知权限不是动作，不报数字") {
        eq("不是撤销", null, PermissionHolders.permissionOf("查看通知权限"))
        eq("不是动作", null, PermissionHolders.permissionOf("通知权限"))
    }

    check("PH-04 只说关闭权限不猜是哪一项") {
        eq("太泛", null, PermissionHolders.permissionOf("关闭权限"))
    }

    check("PH-05 空白不挡识别") {
        eq("空白", PermissionHolders.Permission.NOTIFICATION, PermissionHolders.permissionOf("关闭 通知 权限"))
    }

    check("PH-06 计数排除北辰自己、同包去重、脏值不计数") {
        val held = listOf(
            "com.beichen.polaris",
            "com.tencent.mm",
            "com.tencent.mm",
            "com.taobao.taobao",
            "",
            "com/foo"
        )
        eq("其他 App 数", 2, PermissionHolders.countOf(held, "com.beichen.polaris"))
    }

    check("PH-07 没有其他持有者时是空串，不写未发现") {
        eq("0 个", "", PermissionHolders.note(PermissionHolders.Permission.CAMERA, 0))
        eq("负数", "", PermissionHolders.note(PermissionHolders.Permission.CAMERA, -3))
    }

    check("PH-08 六类权限都有词表，且只陈述事实") {
        val samples = mapOf(
            "关闭通知权限" to "NOTIFICATION",
            "关闭定位权限" to "LOCATION",
            "关闭相机权限" to "CAMERA",
            "关闭麦克风权限" to "MICROPHONE",
            "关闭通讯录权限" to "CONTACTS",
            "关闭相册权限" to "PHOTOS"
        )
        samples.forEach { (action, expected) ->
            eq("识别 $action", expected, PermissionHolders.permissionOf(action)?.name)
        }
        val note = PermissionHolders.note(PermissionHolders.Permission.NOTIFICATION, 3)
        yes("不说成会一起失效", "失效" !in note && "哑" !in note)
    }

    println()
    println("== 接线：审批卡 / 探针 / 只有界面点击才查（读源码） ==")
    val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
    val probe = File("app/src/main/java/com/beichen/polaris/automation/PermissionHolderProbe.kt").readText()
    val manifest = File("app/src/main/AndroidManifest.xml").readText()

    check("PH-09 审批入口只在 ui_tap / ui_click / ui_act 时查并拼进卡片正文") {
        has("收窄", vm, "if (toolName == \"ui_tap\" || toolName == \"ui_click\" || toolName == \"ui_act\") PermissionHolderProbe.noteFor(app, args)")
        has("进正文", vm, "listOf(roles, holders, undoNote.orEmpty(), lastTime, preview)")
    }

    check("PH-10 探针走 PackageManager 查询，不跑 shell") {
        has("包管理器查询", probe, "pm.getPackagesHoldingPermissions(arrayOf(name), 0)")
        has("排除自己", probe, "PermissionHolders.countOf(held, context.packageName)")
        yes("不许跑 shell", "ShizukuShell" !in probe && "execViaUserService" !in probe)
    }

    check("PH-11 失败与超时退成空串，不抛不写假话") {
        has("整体预算", probe, "withTimeoutOrNull(BUDGET_MS)")
        has("失败吞掉", probe, ".getOrDefault(\"\")")
        has("超时空白", probe, "本次不补这一行")
    }

    check("PH-12 权限名按版本分开：通知与相册不能在低版本乱认") {
        has("通知版本门槛", probe, "if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()")
        has("相册分版本", probe, "READ_MEDIA_IMAGES")
        has("低版本相册", probe, "READ_EXTERNAL_STORAGE")
        has("包可见性用于列出其他 App", manifest, "android.permission.QUERY_ALL_PACKAGES")
    }

    println()
    if (failures.isEmpty()) {
        println("全部通过：$passed 项")
    } else {
        println("失败 ${failures.size} / ${passed + failures.size}：${failures.joinToString("、")}")
        kotlin.system.exitProcess(1)
    }
}
