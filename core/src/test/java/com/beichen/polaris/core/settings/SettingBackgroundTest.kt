package com.beichen.polaris.core.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 背景图的撤销判定（§11.21.3 未做项 ⑤，2026-12-13）。
 *
 * 背景是设置里唯一一项「旧值是指针」的：写回 `#FF8800` 一定成功，写回一个
 * `content://` URI 却可能指向已删除的照片、或权限被收回的文件。所以这一组守的
 * 不是「能不能撤」，而是**撤的时候说不说实话**：
 *
 *  - 把空串与 null 当成两个值 → 用户清两次背景，界面却弹一个没意义的撤销；
 *  - 撤「清除」与撤「换图」用同一句话 → 用户不知道按下去是放回一张图还是找回旧的；
 *  - 失败文案仍是通用的「现在仍是 X」 → 用户不知道旧图已经没了，只会反复点；
 *  - 文案里露出 `content://...` → 用户看不懂，也验证不了撤的对不对。
 */
class SettingBackgroundTest {

    private val a = "content://media/picker/0/photo/a"
    private val b = "content://media/picker/0/photo/b"

    @Test
    fun `换了一张图，撤销文案说回原来那张`() {
        val r = SettingUndo.plan(
            SettingId.CHAT_BACKGROUND,
            SettingValue.Background(a),
            SettingValue.Background(b)
        ) as SettingRevert.Allow
        assertEquals("把背景图调回原来那张", r.label)
        assertEquals("撤的是旧 URI", SettingValue.Background(a), r.value)
    }

    @Test
    fun `清除背景之后能把旧图放回来`() {
        val r = SettingUndo.plan(
            SettingId.CHAT_BACKGROUND,
            SettingValue.Background(a),
            SettingValue.Background(null)
        ) as SettingRevert.Allow
        assertEquals("把背景图调回原来那张", r.label)
        assertEquals(SettingValue.Background(a), r.value)
    }

    @Test
    fun `第一次设背景，撤销就是清除（一定成功的那一边）`() {
        val r = SettingUndo.plan(
            SettingId.CHAT_BACKGROUND,
            SettingValue.Background(null),
            SettingValue.Background(a)
        ) as SettingRevert.Allow
        assertEquals("清除背景图", r.label)
        assertEquals(SettingValue.Background(null), r.value)
    }

    @Test
    fun `同一张图再选一次不算改动`() {
        assertEquals(
            SettingRevert.Unchanged,
            SettingUndo.plan(
                SettingId.CHAT_BACKGROUND,
                SettingValue.Background(a),
                SettingValue.Background("  $a  ")
            )
        )
    }

    @Test
    fun `空串与 null 是同一个状态`() {
        assertTrue(SettingUndo.same(SettingValue.Background(null), SettingValue.Background("")))
        assertTrue(SettingUndo.same(SettingValue.Background("  "), SettingValue.Background(null)))
        assertFalse(SettingUndo.same(SettingValue.Background(a), SettingValue.Background(null)))
    }

    @Test
    fun `失败文案告诉用户旧图可能没了、要重新选`() {
        val s = SettingUndo.failure(SettingId.CHAT_BACKGROUND, "无背景")
        assertTrue("必须说清原因：$s", "删除" in s || "权限" in s)
        assertTrue("必须给出下一步：$s", "重新选" in s)
        // 通用句式「现在仍是 X」在这里没有信息量：用户要知道的是为什么没撤回来。
        assertFalse("不要退回通用文案：$s", "现在仍是" in s)
    }

    @Test
    fun `文案里不出现 content 地址`() {
        val label = (SettingUndo.plan(
            SettingId.CHAT_BACKGROUND,
            SettingValue.Background(a),
            SettingValue.Background(b)
        ) as SettingRevert.Allow).label
        assertFalse("用户看不懂 URI：$label", "content://" in label)
    }

    @Test
    fun `失败时描述现值：无背景与原来那张`() {
        val book = SettingUndoBook()
        assertEquals("无背景", book.describe(SettingValue.Background(null)))
        assertEquals("原来那张图", book.describe(SettingValue.Background(a)))
    }

    @Test
    fun `撤销成功的提示按结果说，不拼动作句`() {
        // 「已恢复：把背景图调回原来那张」读起来像「恢复了『调回』这个动作」。
        assertEquals(
            "把图放回来",
            "背景已换回",
            SettingUndo.undoneText("把背景图调回原来那张", SettingValue.Background(a))
        )
        assertEquals(
            "撤『设图』的结果是清除",
            "背景已清除",
            SettingUndo.undoneText("清除背景图", SettingValue.Background(null))
        )
        assertEquals(
            "其余项仍说清回到什么值",
            "已恢复：关闭「自动续跑」",
            SettingUndo.undoneText("关闭「自动续跑」", SettingValue.Flag(false))
        )
    }

    @Test
    fun `浓度不登记为可撤销项`() {
        // 连续滑杆每一格都写盘；若登记，撤销撤的是上一格（差 1%），
        // 点下去看不见变化，却顶掉了真正需要的那次机会（刚换的图不想要了）。
        assertFalse(
            "背景浓度不该出现在撤销项里",
            SettingId.entries.any { it.name.contains("ALPHA") || it.name.contains("OPACITY") }
        )
    }

    @Test
    fun `背景项不是外观三项，端口分派不能混`() {
        assertEquals(SettingKind.BACKGROUND, SettingId.CHAT_BACKGROUND.kind)
        // 混进 LOOK 会让 applyRaw 把它交给外观端口，写进一个不存在的主题键。
        assertNotEquals(SettingKind.LOOK, SettingId.CHAT_BACKGROUND.kind)
        assertNull("空白 URI 归一为无背景", SettingUndo.bgUri(" "))
    }
}
