/**
 * 「权限人格化」harness（§11.19.4，纯 JVM）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：三角色归一/默认档、看客只读白名单、跑腿不碰支付、守门不拦；
 *  - 接线：审批链里角色硬边界先于档位、force 判高危词、设置页三张角色卡与开关、
 *    持久化键、契约与 ViewModel 的 override；
 *  - 边界：core 零 Android。
 */
import com.beichen.polaris.core.agent.ApprovalGrouping
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.agent.PermissionRole
import java.io.File

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("期望 $expected，实际 $actual")
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun assertNull(value: Any?) {
    if (value != null) throw AssertionError("期望 null，实际 $value")
}

private fun assertNull(msg: String, value: Any?) {
    if (value != null) throw AssertionError("$msg：期望 null，实际 $value")
}

private fun assertNotNull(msg: String, value: Any?) {
    if (value == null) throw AssertionError("$msg：期望非 null，实际 null")
}

private fun read(path: String): String = File(path).readText()

fun main() {
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("R-01 旧配置与脏值退到跑腿，不会把人变成看客") {
        assertEquals(PermissionRole.RUNNER, PermissionRole.normalize(null))
        assertEquals(PermissionRole.RUNNER, PermissionRole.normalize(""))
        assertEquals(PermissionRole.RUNNER, PermissionRole.normalize("跑腿"))
        assertEquals(PermissionRole.LOOKER, PermissionRole.normalize(PermissionRole.LOOKER))
        assertEquals(PermissionRole.RUNNER, PermissionRole.normalize(PermissionRole.RUNNER))
        assertEquals(PermissionRole.GATEKEEPER, PermissionRole.normalize(PermissionRole.GATEKEEPER))
    }

    check("R-02 三角色的默认档位与中文名") {
        assertEquals(ApprovalTier.AUTO, PermissionRole.defaultTier(PermissionRole.LOOKER))
        assertEquals(ApprovalTier.STANDARD, PermissionRole.defaultTier(PermissionRole.RUNNER))
        assertEquals(ApprovalTier.STRICT, PermissionRole.defaultTier(PermissionRole.GATEKEEPER))
        assertEquals("看客", PermissionRole.title(PermissionRole.LOOKER))
        assertEquals("跑腿", PermissionRole.title(PermissionRole.RUNNER))
        assertEquals("守门", PermissionRole.title(PermissionRole.GATEKEEPER))
    }

    check("R-03 看客只放行只读四组") {
        val expected = setOf(
            ApprovalGrouping.GROUP_UI_READ,
            ApprovalGrouping.GROUP_UI_SCREENSHOT,
            ApprovalGrouping.GROUP_SHELL_READ,
            ApprovalGrouping.GROUP_GIT_READ
        )
        assertEquals("只读白名单必须正好是这四组", expected, PermissionRole.READ_ONLY_GROUPS)
        for (g in expected) assertNull("看客应放行只读组 $g", PermissionRole.block(PermissionRole.LOOKER, g, false))
    }

    check("R-04 看客挡下写组与未知新组") {
        for (g in listOf(
            ApprovalGrouping.GROUP_UI_ACTION,
            ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
            ApprovalGrouping.GROUP_FILE_WRITE,
            ApprovalGrouping.GROUP_SHELL,
            ApprovalGrouping.GROUP_APP_MANAGE,
            ApprovalGrouping.GROUP_NETWORK,
            ApprovalGrouping.GROUP_PRIVATE_READ,
            ApprovalGrouping.GROUP_DEVICE_OUTPUT,
            "brand_new_group"
        )) {
            val b = PermissionRole.block(PermissionRole.LOOKER, g, false)
            assertNotNull("看客不该放行 $g", b)
            assertTrue("拒绝文案要说清是看客：${b!!.message}", "看客" in b.message)
            assertTrue("hint 要说怎么改角色：${b.hint}", "角色" in b.hint)
        }
    }

    check("R-05 跑腿默认全放行；开了不碰支付只挡转账付款那档") {
        assertNull("默认不该拦", PermissionRole.block(PermissionRole.RUNNER, ApprovalGrouping.GROUP_UI_DESTRUCTIVE, false))
        assertNull("普通点击不挡", PermissionRole.block(PermissionRole.RUNNER, ApprovalGrouping.GROUP_UI_ACTION, true))
        assertNull("文件写入不挡", PermissionRole.block(PermissionRole.RUNNER, ApprovalGrouping.GROUP_FILE_WRITE, true))
        val b = PermissionRole.block(PermissionRole.RUNNER, ApprovalGrouping.GROUP_UI_DESTRUCTIVE, true)
        assertNotNull("UI_DESTRUCTIVE 必须挡", b)
        assertTrue("文案要说清跑腿不碰支付：${b!!.message}", "跑腿" in b.message && "支付" in b.message)
        assertTrue("hint 要给出路（守门）：${b.hint}", "守门" in b.hint)
    }

    check("R-06 守门不在角色层拦，交给逐步确认档") {
        assertNull(PermissionRole.block(PermissionRole.GATEKEEPER, ApprovalGrouping.GROUP_UI_DESTRUCTIVE, true))
        assertNull(PermissionRole.block(PermissionRole.GATEKEEPER, ApprovalGrouping.GROUP_UI_ACTION, false))
    }

    // ---------------------------------------------------------------- 接线（源码）
    println("\n--- 接线（源码）---")
    val role = "core/src/main/java/com/beichen/polaris/core/agent/PermissionRole.kt"
    val vm = "app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"
    val danger = "app/src/main/java/com/beichen/polaris/ui/ApprovalDangerStep.kt"
    val facade = "app/src/main/java/com/beichen/polaris/ui/SettingsFacade.kt"
    val contracts = "app/src/main/java/com/beichen/polaris/ui/contract/SettingsContracts.kt"
    val config = "core/src/main/java/com/beichen/polaris/core/ConfigStore.kt"
    val screen = "app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt"

    check("R-07 ChatViewModel：角色硬边界在档位判定之前，且 force 判高危词") {
        val v = read(vm)
        val blockAt = v.indexOf("PermissionRole.block(perm.role, group, noPay)")
        val skipAt = v.indexOf("ApprovalTier.shouldSkipDialog(mode, group, grant.memorizable")
        assertTrue("审批链缺 PermissionRole.block 调用", blockAt >= 0)
        assertTrue("审批链缺档位判定", skipAt > 0)
        assertTrue("角色硬边界必须先于档位判定（先拦再问）", blockAt < skipAt)
        assertTrue("缺 force = noPay", "ApprovalDangerStep.detect(mode, toolName, args, force = noPay)" in v)
        assertTrue("缺被角色挡下直接拒绝", "return@withLock false" in v)
        assertTrue("缺权限配置读取", "val perm = settingsFacade.permission.value" in v)
        assertTrue("被挡时没留日志", "被角色「" in v)
    }

    check("R-08 ApprovalDangerStep.detect 支持 force：AUTO 档也判词") {
        val d = read(danger)
        assertTrue("detect 缺 force 参数", "force: Boolean = false" in d)
        assertTrue("AUTO 档必须条件放宽", "if (tier == ApprovalTier.AUTO && !force) return null" in d)
    }

    check("R-09 SettingsFacade：切角色同步档位，任务进行中放宽冻结") {
        val f = read(facade)
        assertTrue("缺 permission StateFlow", "val permission: StateFlow<PermissionConfig>" in f)
        assertTrue("缺 setPermissionRole", "fun setPermissionRole(role: String)" in f)
        assertTrue("缺 setRunnerNoPay", "fun setRunnerNoPay(on: Boolean)" in f)
        assertTrue("切角色要同步默认档", "PermissionRole.defaultTier(next)" in f)
        assertTrue("任务中放宽冻结", "ApprovalRelax.blocked(_approvalTier.value, tier, isTaskRunning())" in f)
        assertTrue("要落盘角色", "configStore.setPermissionRole(next)" in f)
        assertTrue("要落盘开关", "configStore.setRunnerNoPay(on)" in f)
        assertTrue("恢复备份后要重读", "_permission.value = PermissionConfig(" in f)
    }

    check("R-10 ConfigStore：两个持久化键与四个存取方法") {
        val c = read(config)
        assertTrue("缺角色键", "KEY_PERMISSION_ROLE = \"permission_role\"" in c)
        assertTrue("缺开关键", "KEY_RUNNER_NO_PAY = \"runner_no_pay\"" in c)
        assertTrue("缺 permissionRole()", "fun permissionRole(): String" in c)
        assertTrue("缺 setPermissionRole", "fun setPermissionRole(role: String)" in c)
        assertTrue("缺 runnerNoPay()", "fun runnerNoPay(): Boolean" in c)
        assertTrue("缺 setRunnerNoPay", "fun setRunnerNoPay(on: Boolean)" in c)
    }

    check("R-11 契约与 ViewModel：三成员都要抽象声明 + override") {
        val c = read(contracts)
        assertTrue("契约缺 permission", "val permission: StateFlow<PermissionConfig>" in c)
        assertTrue("契约缺 setPermissionRole", "fun setPermissionRole(role: String)" in c)
        assertTrue("契约缺 setRunnerNoPay", "fun setRunnerNoPay(on: Boolean)" in c)
        val v = read(vm)
        assertTrue("ViewModel 缺 permission override",
            "override val permission: StateFlow<PermissionConfig> get() = settingsFacade.permission" in v)
        assertTrue("ViewModel 缺 setPermissionRole override",
            "override fun setPermissionRole(role: String) = settingsFacade.setPermissionRole(role)" in v)
        assertTrue("ViewModel 缺 setRunnerNoPay override",
            "override fun setRunnerNoPay(on: Boolean) = settingsFacade.setRunnerNoPay(on)" in v)
    }

    check("R-12 设置页：三张角色卡 + 跑腿不碰支付开关") {
        val s = read(screen)
        assertTrue("没 collect permission", "val permission by vm.permission.collectAsStateWithLifecycle()" in s)
        assertTrue("缺角色卡标题", "\"权限角色：\" + PermissionRole.title(role)" in s)
        assertTrue("缺角色说明", "PermissionRole.description(role)" in s)
        assertTrue("角色卡没接 setPermissionRole", "vm.setPermissionRole(role)" in s)
        assertTrue("缺跑腿不碰支付开关", "\"跑腿不碰支付\"" in s)
        assertTrue("开关没接 setRunnerNoPay", "vm.setRunnerNoPay(it)" in s)
        assertTrue("角色卡也要走放宽冻结", "ApprovalRelax.hintOf(approvalTier, roleTier, isTaskRunning)" in s)
        // 角色卡排在「审批档位」区块前面，而 approvalTier / isTaskRunning 原先只在档位区块里声明；
        // 若两个区块各 collect 一次会编译报「变量已声明」，只声明一次又必须在使用之前——这里钉住。
        val tierCollect = "val approvalTier by vm.approvalTier.collectAsStateWithLifecycle()"
        assertTrue("approvalTier 必须只声明一次（多处重复 collect 会编译失败）",
            s.split(tierCollect).size - 1 == 1)
        assertTrue("approvalTier 声明必须在角色卡使用之前",
            s.indexOf(tierCollect) in 0 until s.indexOf("\"权限角色：\" + PermissionRole.title(role)"))
    }

    check("R-13 core 零 Android：PermissionRole 不得引 Android") {
        val src = read(role)
        assertTrue("PermissionRole 引了 Android", "import android" !in src && "import androidx" !in src)
        assertTrue("缺包名", "package com.beichen.polaris.core.agent" in src)
    }

    println("\nROLE: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
