package com.beichen.polaris.ui

import com.beichen.polaris.automation.UiScreenText
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.agent.ApprovalPreview
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.agent.UiDangerWords
import com.beichen.polaris.core.effects.Effects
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
    suspend fun detect(tier: String, toolName: String, args: JsonObject, force: Boolean = false): String? {
        // force：跑腿开了「不碰支付」时，即使档位是全自动也要判高危词——否则「不碰支付」
        // 这条硬边界在 AUTO 下被这一行直接跳过，形同虚设。
        if (tier == ApprovalTier.AUTO && !force) return null
        val textArg = (args["text"] as? JsonPrimitive)?.contentOrNull
            ?: (args["target"] as? JsonPrimitive)?.contentOrNull
            ?: (args["label"] as? JsonPrimitive)?.contentOrNull
        val snap = UiScreenText.snapshot()
        val word = UiDangerWords.hit(toolName, textArg, snap.text)
        val uiWrite = UiDangerWords.isUiWrite(toolName)

        // —— 留痕（2026-12-01）：这里以前一行日志都没有 ——
        //
        // 真机上点转账没弹窗，回头看日志只有「读屏 24 条」「点击成功」两行，
        // 既不知道读到了什么，也不知道是不是吃了 8 秒缓存、读的是不是浮在上面的输入法。
        // 缺证据就只能猜；猜完改一版，还是不知道有没有修好。
        //
        // 现在界面写操作**一律**留一行（命中与否都记），其它工具只在命中时记，避免刷屏。
        // 这条规则有个副作用是特意留的：**点了却没这行日志 = 根本没走到审批**，
        // 那是另一类故障（旁路），与「判了但没拦住」必须能分开。
        if (uiWrite || word != null) {
            // 坐标是唯一能和「屏幕上哪个按钮」对上的东西：事后查「那次点的到底是不是
            // 转账按钮」，只能拿它去比。文本参数（ui_click）另记，两者不冲突。
            val xy = listOfNotNull(
                (args["x"] as? JsonPrimitive)?.contentOrNull,
                (args["y"] as? JsonPrimitive)?.contentOrNull,
            ).joinToString(",").ifEmpty { "-" }
            AgentLogger.i(
                "Approval",
                "判定 tier=$tier tool=$toolName arg=${textArg ?: "-"} xy=$xy " +
                    "读屏=${snap.text.length}字 来源=${if (snap.fromCache) "缓存${snap.ageMs}ms" else "新读"} " +
                    "前台=${snap.describeForeground()} 命中=${word ?: "-"} 片段「${head(snap.text)}」"
            )
        }

        word?.let { return it }
        // 看不见的界面写操作，在第 2 档一律当高危：这一档正是「只问危险的」，
        // 而「不知道危不危险」必须落在问的那一侧。
        if (tier == ApprovalTier.STANDARD && snap.text.isEmpty() && uiWrite) {
            AgentLogger.w(
                "Approval",
                "读屏为空 → 按高危处理（BLIND）tool=$toolName tier=$tier 前台=${snap.describeForeground()}"
            )
            return BLIND
        }
        return null
    }

    /** 正则只编译一次：这条日志每点一下就写一次，别在热路径上新建对象。 */
    private val SPACE = Regex("\\s+")

    /**
     * 日志用的屏幕片段：压掉换行与连续空白，截断到 60 字。
     *
     * 60 字够看出「读的是哪一屏」——转账页的按钮文案普遍在开头几十字内；
     * 再长就淹了同一行里的其它字段，而日志是按行看的东西。
     */
    private fun head(text: String): String = SPACE.replace(text, " ").trim().take(60)

    /**
     * 审批弹窗的预览。
     *
     * 高危时把命中的词放在最前面：用户看到一对坐标根本不知道自己批准的是什么，
     * 先给理由、再给参数。参数部分仍走 [ApprovalPreview.of]，与判定输入同源。
     */
    fun preview(
        dangerWord: String?,
        toolName: String,
        args: JsonObject,
        pkg: String = "",
        /** §11.21.4 ④：用户自定义语义依赖规则（由调用方从 `DependencyStore` 读出）。 */
        extraRules: List<Effects.Rule> = emptyList()
    ): String {
        val body = ApprovalPreview.of(toolName, args, pkg = pkg, extraRules = extraRules)
        return when (dangerWord) {
            null -> body
            BLIND -> "⚠ 读不到屏幕内容，无法判断这一步是不是转账或付款——按高危处理\n$body"
            else -> "⚠ 当前界面出现「$dangerWord」，这一步可能是转账或付款\n$body"
        }
    }
}
