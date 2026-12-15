package com.beichen.polaris.core.effects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「同一权限还有哪些 App 持有」（§11.21.4 ⑤）。
 *
 * 判据重点不是去查系统（那在 app 层，且结果随设备变），而是三条纯函数口径：
 *
 *  - 只有「撤销动词 + 具体权限词」才算，查看/搜索页面不能报数字；
 *  - 北辰自己不算「其他 App」，重复包名不能重复计数；
 *  - 查不到 / 0 个时什么都不说，不写「未发现」这种假承诺。
 */
class PermissionHoldersTest {

    @Test
    fun `关闭通知权限认出是通知权限`() {
        assertEquals(PermissionHolders.Permission.NOTIFICATION, PermissionHolders.permissionOf("关闭通知权限"))
        assertEquals(PermissionHolders.Permission.NOTIFICATION, PermissionHolders.permissionOf("拒绝推送"))
    }

    @Test
    fun `其余五类权限词都能认出`() {
        assertEquals(PermissionHolders.Permission.LOCATION, PermissionHolders.permissionOf("关闭定位权限"))
        assertEquals(PermissionHolders.Permission.LOCATION, PermissionHolders.permissionOf("关闭位置信息"))
        assertEquals(PermissionHolders.Permission.CAMERA, PermissionHolders.permissionOf("禁用相机权限"))
        assertEquals(PermissionHolders.Permission.MICROPHONE, PermissionHolders.permissionOf("关闭麦克风"))
        assertEquals(PermissionHolders.Permission.CONTACTS, PermissionHolders.permissionOf("拒绝通讯录权限"))
        assertEquals(PermissionHolders.Permission.PHOTOS, PermissionHolders.permissionOf("关闭相册权限"))
    }

    @Test
    fun `没有撤销动词不算动作：查看通知权限不报数字`() {
        assertNull(PermissionHolders.permissionOf("查看通知权限"))
        assertNull(PermissionHolders.permissionOf("通知权限设置"))
        assertNull(PermissionHolders.permissionOf("定位"))
    }

    @Test
    fun `只说关闭权限分不清哪一项，宁可不报`() {
        assertNull(PermissionHolders.permissionOf("关闭权限"))
        assertNull(PermissionHolders.permissionOf("禁用应用权限"))
    }

    @Test
    fun `空串与纯空白返回 null`() {
        assertNull(PermissionHolders.permissionOf(""))
        assertNull(PermissionHolders.permissionOf("   "))
    }

    @Test
    fun `空白不影响识别`() {
        assertEquals(PermissionHolders.Permission.NOTIFICATION, PermissionHolders.permissionOf("关闭 通知 权限"))
    }

    @Test
    fun `计数排除北辰自己、去重、滤掉脏值`() {
        val held = listOf(
            "com.beichen.polaris",
            "com.tencent.mm",
            "com.tencent.mm",
            "com.taobao.taobao",
            "",
            "com/foo",
            "  com.sogou.input  "
        )
        assertEquals("其他 App 只有微信、淘宝、搜狗三个", 3, PermissionHolders.countOf(held, "com.beichen.polaris"))
    }

    @Test
    fun `北辰包名为空时也照样计数`() {
        assertEquals(2, PermissionHolders.countOf(listOf("com.a", "com.b"), ""))
    }

    @Test
    fun `0 个或负数时什么都不说`() {
        assertEquals("", PermissionHolders.note(PermissionHolders.Permission.NOTIFICATION, 0))
        assertEquals("", PermissionHolders.note(PermissionHolders.Permission.CAMERA, -1))
    }

    @Test
    fun `有数字时文案带数量和权限人话，不替系统下结论`() {
        val note = PermissionHolders.note(PermissionHolders.Permission.NOTIFICATION, 7)
        assertTrue("要带数量，实际：$note", note.contains("7 个 App"))
        assertTrue("要说是哪项权限，实际：$note", note.contains("「通知」"))
        assertTrue("不要再说一遍会失效（后果那句已经说了）", !note.contains("失效"))
    }
}
