package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审批档位的决策表（2026-12-01 重写）。
 *
 * ## 为什么这张表值得单独钉住
 *
 * `shouldSkipDialog` 是「问不问」的唯一开关。每一个格子的错误方向都是**单向的安全降级**：
 * 本该弹窗的静默放行，用户不会有任何感知。而 harness 里对它的覆盖原来只是
 * `grep 'STRICT -> false'`——把 `false` 改成 `true` 照样绿。
 *
 * ## 三档的语义（与 KDoc 一致，改实现前先改这里）
 *
 * | 档位 | 白名单命中 | 低风险组 | 不可记忆的授权 |
 * |---|---|---|---|
 * | STRICT 逐步确认 | 仍弹窗 | 仍弹窗 | 仍弹窗 |
 * | STANDARD 智能审核 | 免弹窗 | **免弹窗**（仅 `SMART_ALLOW_GROUPS` 内 且 可记忆） | 弹窗 |
 * | AUTO 完全放权 | 免弹窗 | **免弹窗** | **弹窗**（这一档唯一保留的底线） |
 *
 * ## 两条最容易写错的（各自有专门的用例）
 *
 * 1. **把 `SHELL_DESTRUCTIVE` 塞进 `SMART_ALLOW_GROUPS`**：`shell_run` 的归组键永远是
 *    `shell`，真正的危险性在 `ApprovalGrant` 里（`SHELL_DESTRUCTIVE:rm`，`memorizable=false`）。
 *    只按组放行 = `rm -rf` 静默执行。所以第 2 档必须 `memorizable && group in SET`。
 * 2. **把第 3 档写成无条件 `true`**：那等于把删文件、提权、读了私有内容之后的外发
 *    一起放掉，而这三类在设计上就不可记忆。
 */
class ApprovalTierTest {

    private val ui = ApprovalGrouping.GROUP_UI_ACTION
    private val shell = ApprovalGrouping.GROUP_SHELL
    private val destructive = ApprovalGrouping.GROUP_SHELL_DESTRUCTIVE
    private val appManage = ApprovalGrouping.GROUP_APP_MANAGE

    // ------------------------------------------------------------ STRICT：一律问

    @Test
    fun `STRICT 任何组合都弹窗`() {
        for (group in listOf(ui, shell, destructive, appManage)) {
            for (memorizable in listOf(true, false)) {
                for (allowed in listOf(true, false)) {
                    assertFalse(
                        "STRICT 下 group=$group memorizable=$memorizable allowed=$allowed 不该免弹窗",
                        ApprovalTier.shouldSkipDialog(ApprovalTier.STRICT, group, memorizable, allowed)
                    )
                }
            }
        }
    }

    // ------------------------------------------------- STANDARD：只问危险的

    @Test
    fun `STANDARD 低风险组直接放行`() {
        // 这一条是「智能审核」名实的全部：不放行它，第 2 档就等于第 1 档。
        for (group in ApprovalTier.SMART_ALLOW_GROUPS) {
            assertTrue(
                "STANDARD 下低风险组 $group 应免弹窗",
                ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, group, memorizable = true, sessionAllowed = false)
            )
        }
    }

    @Test
    fun `读屏放行、截图仍问`() {
        // 2026-12-02 拆分。真机证据：两者共用一组时，第 2 档每轮第一次看屏幕都弹一张
        // 「ui_tree / {}」——参数空、卡片无信息量，用户只能盲点允许。
        // 拆开的判据是「只读文本 vs 整屏像素」，不是风险高低：读屏是本机 OCR，不出设备。
        assertTrue(
            "读屏只读，第 2 档不该每轮弹一次",
            ApprovalTier.shouldSkipDialog(
                ApprovalTier.STANDARD, ApprovalGrouping.GROUP_UI_READ,
                memorizable = true, sessionAllowed = false
            )
        )
        assertFalse(
            "截图会看到整屏（含密码框与余额），第 2 档仍要问",
            ApprovalTier.shouldSkipDialog(
                ApprovalTier.STANDARD, ApprovalGrouping.GROUP_UI_SCREENSHOT,
                memorizable = true, sessionAllowed = false
            )
        )
    }

    @Test
    fun `STANDARD 高风险组必须弹窗`() {
        val highRisk = listOf(
            destructive,
            appManage,
            ApprovalGrouping.GROUP_GIT_WRITE,
            ApprovalGrouping.GROUP_PRIVATE_READ,
            ApprovalGrouping.GROUP_NETWORK,
            ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
            ApprovalGrouping.GROUP_UI_SCREENSHOT,
        )
        for (group in highRisk) {
            assertFalse(
                "STANDARD 下 $group 不该免弹窗",
                ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, group, memorizable = true, sessionAllowed = false)
            )
        }
    }

    @Test
    fun `STANDARD 不可记忆的普通 shell 也要问`() {
        // 提权 / 带不可记忆标记的命令，归组仍是 shell，但 grant.memorizable = false。
        // 没有这条 `memorizable &&`，第 2 档会把 `sudo …` 静默放掉。
        assertFalse(
            ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, shell, memorizable = false, sessionAllowed = false)
        )
    }

    @Test
    fun `STANDARD 破坏性 shell 即使在放行组里也要问`() {
        // 钉住「组」和「记忆」是两道独立的门：把 destructive 加进 SMART_ALLOW_GROUPS
        // 也必须照样弹窗，否则一次「少弹窗」的顺手改动就变成 rm -rf 静默执行。
        // （集合本身不含它另有一条测试钉着，两条一起才闭合。）
        assertFalse(
            "破坏性 shell 不该被第 2 档放行",
            ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, destructive, memorizable = true, sessionAllowed = false)
        )
    }

    @Test
    fun `STANDARD 白名单对任何组仍然有效`() {
        // 用户显式勾过「本次会话始终允许」，第 2 档不该反过来更严。
        for (group in listOf(ui, appManage, ApprovalGrouping.GROUP_GIT_WRITE)) {
            assertTrue(
                "STANDARD 下 group=$group 已授权应免弹窗",
                ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, group, memorizable = true, sessionAllowed = true)
            )
        }
    }

    // ------------------------------------------------ AUTO：只留不可记忆的底线

    @Test
    fun `AUTO 可记忆的授权一律不问`() {
        val groups = listOf(
            ui,
            ApprovalGrouping.GROUP_UI_SCREENSHOT,
            ApprovalGrouping.GROUP_DEVICE_OUTPUT,
            ApprovalGrouping.GROUP_FILE_WRITE,
            shell,
            appManage,
            ApprovalGrouping.GROUP_GIT_WRITE,
            ApprovalGrouping.GROUP_NETWORK,
            ApprovalGrouping.GROUP_GIT_READ,
            ApprovalGrouping.GROUP_SHELL_READ,
        )
        for (group in groups) {
            assertTrue(
                "AUTO 下 group=$group 应免弹窗",
                ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, group, memorizable = true, sessionAllowed = false)
            )
        }
    }

    @Test
    fun `AUTO 不可记忆的授权仍要问`() {
        // 删文件 / 提权 / 读了私有内容后的外发 / MCP 工具：这些 grant 都标了不可记忆。
        // 第 3 档放的是重复动作，不是不可逆动作。
        val unmemorizable = listOf(
            destructive,
            ApprovalGrouping.GROUP_SHELL_ELEVATED,
            ApprovalGrouping.GROUP_SHELL_UNMEMORIZABLE,
            ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
            "mcp:some_tool",
        )
        for (group in unmemorizable) {
            assertFalse(
                "AUTO 下 $group 不该免弹窗",
                ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, group, memorizable = false, sessionAllowed = false)
            )
        }
    }

    @Test
    fun `AUTO 的放行面不含任何不可记忆的组`() {
        // 防「为了少弹窗往放行清单里加一组」——加进去就等于永久自动放行。
        val forbidden = listOf(
            destructive,
            ApprovalGrouping.GROUP_SHELL_ELEVATED,
            ApprovalGrouping.GROUP_SHELL_UNMEMORIZABLE,
            ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
            ApprovalGrouping.GROUP_APP_MANAGE,
            ApprovalGrouping.GROUP_GIT_WRITE,
            ApprovalGrouping.GROUP_PRIVATE_READ,
            ApprovalGrouping.GROUP_NETWORK,
            ApprovalGrouping.GROUP_UI_SCREENSHOT,
        )
        for (group in forbidden) {
            assertFalse("$group 不该出现在 SMART_ALLOW_GROUPS", group in ApprovalTier.SMART_ALLOW_GROUPS)
        }
    }

    // ----------------------------------------------------------------- normalize

    @Test
    fun `normalize 非法值退到 STANDARD`() {
        assertEquals(ApprovalTier.STANDARD, ApprovalTier.normalize(null))
        assertEquals(ApprovalTier.STANDARD, ApprovalTier.normalize(""))
        assertEquals(ApprovalTier.STANDARD, ApprovalTier.normalize("AUTO_PLEASE"))
        assertEquals(ApprovalTier.STANDARD, ApprovalTier.normalize("strict"))  // 大小写不能放宽
    }

    @Test
    fun `normalize 合法值原样返回`() {
        for (mode in ApprovalTier.ALL_MODES) assertEquals(mode, ApprovalTier.normalize(mode))
    }

    @Test
    fun `未归一化的档位字符串会落进 STANDARD 分支`() {
        // 调用方忘了 normalize 时的行为：未知值走 else（= STANDARD 语义），
        // 比「抛异常」安全，比「当 STRICT」诚实——这条把该假设写成断言，别让它靠运气。
        assertFalse(ApprovalTier.shouldSkipDialog("WHAT", appManage, memorizable = true, sessionAllowed = false))
        assertTrue(ApprovalTier.shouldSkipDialog("WHAT", appManage, memorizable = true, sessionAllowed = true))
    }

    @Test
    fun `三档文案互不相同且非空`() {
        val texts = ApprovalTier.ALL_MODES.map { ApprovalTier.descriptionOf(it) }
        assertTrue(texts.all { it.isNotBlank() })
        assertNotEquals(texts[0], texts[1])
        assertNotEquals(texts[1], texts[2])
    }

    @Test
    fun `智能审核文案必须点名转账`() {
        // 这一档放行 GROUP_UI_ACTION，但 GROUP_UI_DESTRUCTIVE 仍会问。副标题若只写
        // 「界面操作不再问」，用户会理解成付款也不问——正好反了，而付款是这个产品里
        // 唯一「点错就没」的界面动作。把「转账」钉进断言，谁再简化文案谁就红。
        val text = ApprovalTier.descriptionOf(ApprovalTier.STANDARD)
        assertTrue("智能审核文案没提转账：$text", text.contains("转账"))
    }
}
