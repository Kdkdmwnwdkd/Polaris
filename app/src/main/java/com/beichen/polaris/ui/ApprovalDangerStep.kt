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
 * ## 为什么不直接写在 ViewModel 里
 *
 * 判定与展示必须同源：弹窗里写「当前界面出现『转账』」，用的就是判定命中的那个词。
 * 两处各算一次，迟早一处改了另一处没改。放在一起，改词表只改一个地方。
 */
object ApprovalDangerStep {

    /**
     * 命中的高危词；未命中、工具不是界面写操作、或处于全自动档时返回 null。
     *
     * 读屏失败（无障碍未开）时 [UiScreenText.current] 返回空串，这里按「未知」处理：
     * 不升级为高危，保持原档位行为——宁可少问一次，也不让点击因为判高危而卡住。
     *
     * 档位是 `ApprovalTier` 里的字符串常量（不是枚举），与设置项的存储值同源。
     */
    suspend fun detect(tier: String, toolName: String, args: JsonObject): String? {
        if (tier == ApprovalTier.AUTO) return null
        val textArg = (args["text"] as? JsonPrimitive)?.contentOrNull
        return UiDangerWords.hit(toolName, textArg, UiScreenText.current())
    }

    /**
     * 审批弹窗的预览。
     *
     * 高危时把命中的词放在最前面：用户看到一对坐标根本不知道自己批准的是什么，
     * 先给理由、再给参数。参数部分仍走 [ApprovalPreview.of]，与判定输入同源。
     */
    fun preview(dangerWord: String?, toolName: String, args: JsonObject): String {
        val body = ApprovalPreview.of(toolName, args)
        if (dangerWord == null) return body
        return "⚠ 当前界面出现「$dangerWord」，这一步可能是转账或付款\n$body"
    }
}
