package com.beichen.polaris.core.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 界面高危动作（转账 / 付款）的审批规则（2026-11-30）。
 *
 * ## 真机起因
 *
 * 全自动档下模型在微信里点转账，用户只能按停止。查下来是两件事叠在一起：
 *
 *  1. `AUTO_ALLOW_GROUPS` 含整个 `GROUP_UI_ACTION`，「点返回」和「点确认支付」在系统里
 *     是完全相同的两个动作——**根本没有「危险动作」这个概念**；
 *  2. `ui_tap` 的参数只有 x/y 坐标。就算想判，从调用本身也看不出点的是什么。
 *
 * 所以判据只能是「点之前屏幕上写着什么」，而且必须单独成档：`GROUP_UI_DESTRUCTIVE`，
 * 与 shell 的不可逆档（`GROUP_SHELL_DESTRUCTIVE`）同一套纪律——**永不进入会话白名单**。
 *
 * ## 三档语义（产品决策，2026-12-01 对齐档位重写）
 *
 * | 档位 | 普通点击 | 转账 / 付款 |
 * |---|---|---|
 * | 逐步确认 | 每次都问 | 每次都问 |
 * | 智能审核 | 不问 | **每次都问，记不住** |
 * | 完全放权 | 不问 | 不问（这一档**不判**高危，见 `ApprovalDangerStep.detect`） |
 *
 * 第 3 档不做例外是刻意的：它若在这里也弹窗，三档就退化成两档，
 * 用户选了「完全放心」却每次付款被拦一次。真机原话：
 * 「第 3 档是我完全放心让他搞……不放心就用第 2 档就行了。」
 *
 * 注意这不是「高危授权可以被第 3 档放行」：高危 grant 恒不可记忆，规则层
 * （`AUTO -> memorizable`）永远落在「问」的一侧。差别只在**判不判**，不在**判出来之后放不放**。
 */
class UiDangerApprovalTest {

    private fun args(vararg kv: Pair<String, String>): JsonObject =
        JsonObject(kv.associate { (k, v) -> k to JsonPrimitive(v) })

    private val tapArgs = args("x" to "540", "y" to "1200")

    // ------------------------------------------------------------ 词表命中

    @Test
    fun `屏幕上写着转账时命中`() {
        assertEquals("转账", UiDangerWords.hit("ui_tap", null, "转账给张三 请输入金额"))
    }

    @Test
    fun `微信聊天页不命中`() {
        assertNull(UiDangerWords.hit("ui_tap", null, "文件传输助手 昨天 19:20 好的"))
    }

    @Test
    fun `非界面写操作不判`() {
        // ui_tree 是只读的读屏工具：屏幕上有「转账」两个字不代表这次调用危险，
        // 对它读屏只会给每一次读取白发一次遍历开销。
        assertNull(UiDangerWords.hit("ui_tree", null, "确认转账"))
    }

    @Test
    fun `参数里的文本命中就不必读屏`() {
        // ui_click 按文本点：目标本身写着「转账」，这是最直接的证据。
        assertEquals("转账", UiDangerWords.hit("ui_click", "转账", ""))
    }

    @Test
    fun `拿不到屏幕文本时不升级`() {
        // 无障碍不可用 → 读屏为空。此时按原档位走，而不是把所有点击都当高危
        // （那会让第 1、2 档每点一下都弹窗，用户很快学会闭眼点允许）。
        assertNull(UiDangerWords.hit("ui_tap", null, ""))
    }

    // ------------------------------------------------------------ 三档行为

    @Test
    fun `转账在逐步确认档必问`() {
        assertFalse(
            ApprovalTier.shouldSkipDialog(
                ApprovalTier.STRICT, ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
                memorizable = false, sessionAllowed = false
            )
        )
    }

    @Test
    fun `转账在智能审核档必问`() {
        assertFalse(
            ApprovalTier.shouldSkipDialog(
                ApprovalTier.STANDARD, ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
                memorizable = false, sessionAllowed = false
            )
        )
    }

    @Test
    fun `转账在完全放权档不问——因为那一档根本不判高危`() {
        // 实际链路：AUTO 下 `ApprovalDangerStep.detect` 直接返回 null，组不会升到
        // UI_DESTRUCTIVE，普通点击按 UI_ACTION 放行。所以「第 3 档转账不问」仍然成立。
        assertTrue(
            ApprovalTier.shouldSkipDialog(
                ApprovalTier.AUTO, ApprovalGrouping.GROUP_UI_ACTION,
                memorizable = true, sessionAllowed = false
            )
        )
        // 但如果哪一天第 3 档也开始判高危，规则必须默认落在「问」的一侧：
        // 高危授权不可记忆，`AUTO -> memorizable` 自然不会放行它。
        assertFalse(
            ApprovalTier.shouldSkipDialog(
                ApprovalTier.AUTO, ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
                memorizable = false, sessionAllowed = false
            )
        )
    }

    // ------------------------------------------------------- 永不进入白名单

    @Test
    fun `高危授权产出的键是界面高危档`() {
        val grant = ApprovalScope.of("ui_tap", tapArgs, dangerousUi = true)
        assertEquals(ApprovalGrouping.GROUP_UI_DESTRUCTIVE, grant.key)
    }

    @Test
    fun `高危授权不可记忆`() {
        val grant = ApprovalScope.of("ui_tap", tapArgs, dangerousUi = true)
        assertFalse(grant.memorizable)
    }

    @Test
    fun `白名单里已有这个键也不放行`() {
        // 防御旧数据/别处写入：即便集合里有这个键，`allows` 也必须回 false。
        // 这是「勾了不再询问界面点击 ≠ 同意随便点转账」的执行面。
        val grant = ApprovalScope.of("ui_tap", tapArgs, dangerousUi = true)
        assertFalse(
            ApprovalScope.allows(grant, setOf(ApprovalGrouping.GROUP_UI_DESTRUCTIVE))
        )
    }

    @Test
    fun `同一次点击不加高危标记时仍是普通界面操作`() {
        // 反向对照：判据不能把普通点击也升档，否则第 2 档每点一下都弹窗。
        val grant = ApprovalScope.of("ui_tap", tapArgs, dangerousUi = false)
        assertEquals(ApprovalGrouping.GROUP_UI_ACTION, grant.key)
        assertTrue(grant.memorizable)
    }
}
