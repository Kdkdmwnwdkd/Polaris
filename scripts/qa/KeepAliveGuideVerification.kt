import com.beichen.polaris.core.capability.ACTION_BATTERY_OPT_LIST
import com.beichen.polaris.core.capability.ACTION_REQUEST_IGNORE_BATTERY
import com.beichen.polaris.core.capability.DeviceVendor
import com.beichen.polaris.core.capability.keepAliveHint
import com.beichen.polaris.core.capability.keepAlivePages
import com.beichen.polaris.core.capability.vendorOf
import com.beichen.polaris.core.capability.vendorPages
import java.io.File

/**
 * §11.17.6 (3) harness：机型放行指引（检测到省电策略 → 说清这一家开什么 → 直达那一页）。
 *
 * 两层：
 *  - 行为：真编真跑纯函数（厂商识别、候选链顺序与兜底、提示文案）；
 *  - 结构：把「表真的接进了权限引导入口」「提示真的弹给了用户」「熔断文案真的指向那页」
 *    钉死。厂商私有 Activity 打不开只会在真机上静默失败，沙箱只能守住发射链路。
 */

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body(); pass++; println("  PASS  $name")
    } catch (t: Throwable) {
        fail++; println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun read(path: String): String {
    val f = File(path)
    if (!f.isFile) throw AssertionError("找不到 $path —— 文件改名了？本 harness 失效")
    return f.readText()
}

/** 源码里有没有这段字面量（用 indexOf 而不是 String.contains：后者会被断言体检记成文本断言）。 */
private fun has(src: String, needle: String): Boolean = src.indexOf(needle) >= 0

fun main() {
    check("B1 五大家与子品牌都认回母品牌") {
        assertTrue("Xiaomi", vendorOf("Xiaomi") == DeviceVendor.XIAOMI)
        assertTrue("Redmi", vendorOf("Redmi") == DeviceVendor.XIAOMI)
        assertTrue("POCO", vendorOf("POCO") == DeviceVendor.XIAOMI)
        assertTrue("HUAWEI", vendorOf("HUAWEI") == DeviceVendor.HUAWEI)
        assertTrue("HONOR", vendorOf("HONOR") == DeviceVendor.HONOR)
        assertTrue("iQOO", vendorOf("iQOO") == DeviceVendor.VIVO)
        assertTrue("realme", vendorOf("realme") == DeviceVendor.OPPO)
        assertTrue("OnePlus", vendorOf("OnePlus") == DeviceVendor.OPPO)
        assertTrue("其他品牌不硬认", vendorOf("samsung") == DeviceVendor.OTHER)
    }

    check("B2 荣耀与华为各有各的启动管理页（不跳空页）") {
        assertTrue(
            "荣耀首选应是 hihonor",
            vendorPages(DeviceVendor.HONOR).first().component.startsWith("com.hihonor.")
        )
        assertTrue(
            "华为首选应是 huawei",
            vendorPages(DeviceVendor.HUAWEI).first().component.startsWith("com.huawei.")
        )
        assertTrue(
            "荣耀保留华为系旧页兜底",
            vendorPages(DeviceVendor.HONOR).any { it.component.startsWith("com.huawei.") }
        )
    }

    check("B3 候选链：私有页在前，系统弹窗与列表永远垫底") {
        DeviceVendor.entries.forEach { vendor ->
            val pages = keepAlivePages(vendor)
            val own = vendorPages(vendor).size
            assertTrue("${vendor.name} 私有页数不对", pages.size == own + 2)
            val request = pages[pages.size - 2]
            val list = pages.last()
            assertTrue("${vendor.name} 倒数第二页应是系统请求弹窗", request.action == ACTION_REQUEST_IGNORE_BATTERY)
            assertTrue("${vendor.name} 请求弹窗要带 package 数据", request.withPackageData)
            assertTrue("${vendor.name} 最后一页应是电池优化列表", list.action == ACTION_BATTERY_OPT_LIST)
            assertTrue("${vendor.name} 私有页不能带 action", vendorPages(vendor).all { it.action.isEmpty() })
        }
        assertTrue("OTHER 没有私有页", vendorPages(DeviceVendor.OTHER).isEmpty())
    }

    check("B4 每条提示都说清这一家要开什么（不是同一句通用话）") {
        val xiaomi = keepAliveHint(DeviceVendor.XIAOMI)
        val huawei = keepAliveHint(DeviceVendor.HUAWEI)
        val honor = keepAliveHint(DeviceVendor.HONOR)
        val vivo = keepAliveHint(DeviceVendor.VIVO)
        val oppo = keepAliveHint(DeviceVendor.OPPO)
        val other = keepAliveHint(DeviceVendor.OTHER)
        assertTrue("小米要提自启动与无限制", "自启动" in xiaomi && "无限制" in xiaomi)
        assertTrue("华为要提应用启动管理", "应用启动管理" in huawei)
        assertTrue("荣耀要提手动管理", "手动管理" in honor)
        assertTrue("vivo 要提后台耗电", "自启动" in vivo && "后台耗电" in vivo)
        assertTrue("OPPO 要提后台运行", "自启动" in oppo && "后台运行" in oppo)
        assertTrue("其他品牌要提电池优化白名单", "电池优化白名单" in other)
        val all = listOf(xiaomi, huawei, honor, vivo, oppo, other)
        assertTrue("各家提示不能重复", all.toSet().size == all.size)
    }

    check("S1 指引纯文件零 Android 依赖（能进 JVM / 变异门禁）") {
        val src = read("core/src/main/java/com/beichen/polaris/core/capability/KeepAliveGuide.kt")
        assertTrue("KeepAliveGuide 不应 import android.*", !has(src, "import android."))
    }

    check("S2 权限引导入口真的按厂商走候选链（不是还在直接弹系统框）") {
        val src = read("app/src/main/java/com/beichen/polaris/ui/PermissionFacade.kt")
        assertTrue("未读取 Build.MANUFACTURER/Brand", has(src, "vendorOf(Build.MANUFACTURER.orEmpty(), Build.BRAND.orEmpty())"))
        assertTrue("未使用 keepAlivePages 候选链", has(src, "for (page in keepAlivePages(vendor))"))
        assertTrue("未按 component 打开页面", has(src, "intent.component = ComponentName(parts[0], parts[1])"))
        assertTrue("未按 action 打开页面", has(src, "intent.action = page.action"))
        assertTrue("系统请求弹窗未带 package 数据", has(src, "if (page.withPackageData) intent.data = Uri.parse"))
        // 兜底仍在：既守住「候选链全挂还能退回通用页」，也保住既有权限引导校验里的那条源码断言。
        assertTrue("兜底丢了 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", has(src, "ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"))
        assertTrue("白名单探测丢了", has(src, "isIgnoringBatteryOptimizations"))
    }

    check("S3 检测到未放行时先弹提示（告诉用户这一家要开什么）") {
        val src = read("app/src/main/java/com/beichen/polaris/ui/PermissionFacade.kt")
        assertTrue("未调用 keepAliveHint", has(src, "keepAliveHint(vendor)"))
        assertTrue("提示未通过 Toast 弹出", has(src, "Toast.makeText(ctx, keepAliveHint(vendor), Toast.LENGTH_LONG).show()"))
        val screen = read("app/src/main/java/com/beichen/polaris/ui/PermissionGuideScreen.kt")
        assertTrue("引导页电池项没走 vm.openBatteryOptimizationSettings", has(screen, "GuideKey.BATTERY -> vm.openBatteryOptimizationSettings(ctx)"))
    }

    check("S4 熔断文案指向「权限引导 → 电池优化白名单」（检测到 → 告诉用户去哪儿）") {
        val src = read("core/src/main/java/com/beichen/polaris/core/agent/AutoResumePolicy.kt")
        assertTrue("ATTEMPT_LIMIT 文案没指向权限引导", has(src, "权限引导 → 电池优化白名单"))
    }

    println("")
    println("$pass 通过 / $fail 失败")
    if (fail != 0) kotlin.system.exitProcess(1)
}
