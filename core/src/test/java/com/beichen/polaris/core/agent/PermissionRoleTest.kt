package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.19.4 权限人格化纯口径。
 *
 * 每条对应一种「安静地坏掉」的错法：
 * - 旧配置没角色字段 → 默认给看客：升级后突然什么都写不了；
 * - 看客白名单写反：只读能看、写操作反而放行；
 * - 未知新组放行：以后加一个工具，看客就能用它改东西；
 * - 不碰支付把普通点击也拦了：跑腿连返回都点不了；
 * - 守门在角色层多拦一次：同一件事弹两张卡。
 */
class PermissionRoleTest {

    @Test
    fun `旧配置与脏值都退到跑腿，不会把人变成看客`() {
        assertEquals(PermissionRole.RUNNER, PermissionRole.normalize(null))
        assertEquals(PermissionRole.RUNNER, PermissionRole.normalize(""))
        assertEquals(PermissionRole.RUNNER, PermissionRole.normalize("看客"))
        assertEquals(PermissionRole.LOOKER, PermissionRole.normalize(PermissionRole.LOOKER))
        assertEquals(PermissionRole.GATEKEEPER, PermissionRole.normalize(PermissionRole.GATEKEEPER))
    }

    @Test
    fun `三角色默认档位与名字`() {
        assertEquals(ApprovalTier.AUTO, PermissionRole.defaultTier(PermissionRole.LOOKER))
        assertEquals(ApprovalTier.STANDARD, PermissionRole.defaultTier(PermissionRole.RUNNER))
        assertEquals(ApprovalTier.STRICT, PermissionRole.defaultTier(PermissionRole.GATEKEEPER))
        assertEquals("看客", PermissionRole.title(PermissionRole.LOOKER))
        assertEquals("跑腿", PermissionRole.title(PermissionRole.RUNNER))
        assertEquals("守门", PermissionRole.title(PermissionRole.GATEKEEPER))
    }

    @Test
    fun `看客只放行只读组`() {
        for (g in PermissionRole.READ_ONLY_GROUPS) {
            assertNull("只读组 $g 应放行", PermissionRole.block(PermissionRole.LOOKER, g, false))
        }
        assertEquals(
            setOf(
                ApprovalGrouping.GROUP_UI_READ,
                ApprovalGrouping.GROUP_UI_SCREENSHOT,
                ApprovalGrouping.GROUP_SHELL_READ,
                ApprovalGrouping.GROUP_GIT_READ
            ),
            PermissionRole.READ_ONLY_GROUPS
        )
    }

    @Test
    fun `看客挡下所有写组，连未知新组也挡`() {
        val writes = listOf(
            ApprovalGrouping.GROUP_UI_ACTION,
            ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
            ApprovalGrouping.GROUP_FILE_WRITE,
            ApprovalGrouping.GROUP_SHELL,
            ApprovalGrouping.GROUP_APP_MANAGE,
            ApprovalGrouping.GROUP_GIT_WRITE,
            ApprovalGrouping.GROUP_NETWORK,
            ApprovalGrouping.GROUP_PRIVATE_READ,
            ApprovalGrouping.GROUP_DEVICE_OUTPUT,
            "brand_new_group"
        )
        for (g in writes) {
            val b = PermissionRole.block(PermissionRole.LOOKER, g, false)
            assertNotNull("看客不该放行 $g", b)
            assertTrue("拒绝文案要说清是看客：${b!!.message}", "看客" in b.message)
            assertTrue("要告诉用户怎么改：${b.hint}", "角色" in b.hint)
        }
    }

    @Test
    fun `跑腿默认全放行，交给档位与审批`() {
        for (g in listOf(
            ApprovalGrouping.GROUP_UI_ACTION,
            ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
            ApprovalGrouping.GROUP_FILE_WRITE,
            ApprovalGrouping.GROUP_SHELL
        )) {
            assertNull("没开不碰支付时不该角色拦：$g", PermissionRole.block(PermissionRole.RUNNER, g, false))
        }
    }

    @Test
    fun `跑腿开了不碰支付只挡转账付款那一档`() {
        val blocked = PermissionRole.block(PermissionRole.RUNNER, ApprovalGrouping.GROUP_UI_DESTRUCTIVE, true)
        assertNotNull("UI_DESTRUCTIVE 必须挡", blocked)
        assertTrue("文案要说清是跑腿不碰支付：${blocked!!.message}", "跑腿" in blocked.message && "支付" in blocked.message)
        assertTrue("hint 要说出路：${blocked.hint}", "守门" in blocked.hint)
        assertNull(
            "普通界面点击不挡",
            PermissionRole.block(PermissionRole.RUNNER, ApprovalGrouping.GROUP_UI_ACTION, true)
        )
        assertNull(
            "文件写入不挡",
            PermissionRole.block(PermissionRole.RUNNER, ApprovalGrouping.GROUP_FILE_WRITE, true)
        )
    }

    @Test
    fun `守门不在角色层拦，走逐步确认档`() {
        assertNull(
            PermissionRole.block(
                PermissionRole.GATEKEEPER,
                ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
                true
            )
        )
        assertNull(
            PermissionRole.block(PermissionRole.GATEKEEPER, ApprovalGrouping.GROUP_UI_ACTION, false)
        )
    }
}
