package com.beichen.polaris.ui

import com.beichen.polaris.automation.UiScreenText
import com.beichen.polaris.core.agent.ApprovalPreview
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.agent.UiDangerWords
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 「这一次界面点击是不是转账」——第 1、2 档的判定入口。
 *
 * ## 为什么单独一道
 *
 * `ui_tap` 的参数只有一对坐标。「这一步是转账」从调用本身看不出来，
 * 判据只能是点之前那一屏写着什么（详见 [UiDangerWords]）。
 *
 * ## 为什么不在全自动档判
 *
 * 那一档的语义就是「完全不问」，读屏只会白花开销，判出来也没人看。
 * 用户在设置页显式选了最高信任档，这里再加例外，三档就退化成两档。
 *
 * ## 读屏失败为什么在第 2 档要升级（2026-12-01）
 *
 * 旧注释写「读不到屏幕就按未知处理，宁可少问一次」——那在第 1 档无害（反正都问），
 * 但第 2 档放行界面操作之后，这句话变成**「读屏失败 = 转账不问」**：
 * 无障碍被系统掐掉、或当前页没有可读文本时，模型点付款码也能静默通过。
 *
 * 现在的规则：**看不见就不替你猜**。第 2 档 + 界面写操作 + 读不到屏幕 → 按高危处理
 * （[BLIND]），弹窗文案直说「读不到屏幕」。误报的代价是一次点击，漏报的代价是钱。
 *
 * ## 为什么不直接写在 ViewModel 里
 *
 * 判定与展示必须同源：弹窗里写「当前界面出现『转账』」，用的就是判定命中的那个词。
 * 两处各算一次，迟早一处改了另一处没改。放在一起，改词表只改一个地方。
 */
object ApprovalDangerStep {

    /**
     * 「不是高危词，而是压根看不见」的哨兵。
     *
     * 用不可见字符开头，保证它不会与 [UiDangerWords] 里任何真实词条撞上；
     * 调用方只判 `!= null`（升组、必问），文案由 [preview] 单独处理。
     */
    const val BLIND = "\u0000blind"

    /**
     * 命中的高危词；未命中、工具不是界面写操作、或处于全自动档时返回 null。
     * 第 2 档读屏失败且是界面写操作时返回 [BLIND]。
     *
     * 档位是 `ApprovalTier` 里的字符串常量（不是枚举），与设置项的存储值同源。
     */
    suspend fun detect(tier: String, toolName: String, args: JsonObject): String? {
        if (tier == ApprovalTier.AUTO) return null
        val textArg = (args["text"] as? JsonPrimitive)?.contentOrNull
        val screen = UiScreenText.current()
        UiDangerWords.hit(toolName, textArg, screen)?.let { return it }
        // 看不见的界面写操作，在第 2 档一律当高危：这一档正是「只问危险的」，
        // 而「不知道危不危险」必须落在问的那一侧。
        if (tier == ApprovalTier.STANDARD && screen.isEmpty() && UiDangerWords.isUiWrite(toolName)) {
            return BLIND
        }
        return null
    }

    /**
     * 审批弹窗的预览。
     *
     * 高危时把命中的词放在最前面：用户看到一对坐标根本不知道自己批准的是什么，
     * 先给理由、再给参数。参数部分仍走 [ApprovalPreview.of]，与判定输入同源。
     */
    fun preview(dangerWord: String?, toolName: String, args: JsonObject): String {
        val body = ApprovalPreview.of(toolName, args)
        return when (dangerWord) {
            null -> body
            BLIND -> "⚠ 读不到屏幕内容，无法判断这一步是不是转账或付款——按高危处理\n$body"
            else -> "⚠ 当前界面出现「$dangerWord」，这一步可能是转账或付款\n$body"
        }
    }
}
