package com.beichen.polaris.automation

import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.SensitiveApps

/**
 * App 级隐身：在银行 / 支付 / 密码类应用里，不读屏、不截图。
 *
 * ## 为什么拦在执行前，而不是在审批卡上
 *
 * 「弹窗时再遮」已经晚了：审批卡的预览要贴屏幕片段（`ApprovalPreview` 会写
 * 「点击屏幕上的 (x, y)」并附命中词），而读屏结果在进模型上下文的那一步就已经
 * 发出去了。真正的边界只能有一个——**读之前**。
 *
 * ## 为什么与档位无关
 *
 * 用户在设置页选「完全放权」，意思是「这些操作别问我」，不是「银行账单可以上传」。
 * 所以这里不看 `ApprovalTier`，三档都拦。要对某个应用放行，只能改名单，
 * 那一改动会留下 diff，而不是靠切档悄悄生效。
 *
 * ## 判定用哪来的包名
 *
 * [DeviceContextStore.foregroundPackageFresh]：窗口事件驱动，60 秒内有效。
 * 拿不到（服务没连、事件没来）就**不拦**——此时 `ui_tree` 本来也读不到东西，
 * 而且把「不知道」当成「敏感」会让所有读屏都不可用。这一取舍写在 P19 的判据里：
 * 先确认真机拿得到包名，再谈名单。
 */
internal object SensitiveScreenGuard {

    /** 拦截时返回的结果；null = 放行。 */
    fun blockIfSensitive(tool: String): ToolResult? {
        val pkg = DeviceContextStore.foregroundPackageFresh()
        val rule = SensitiveApps.matchedRule(pkg) ?: return null
        val label = DeviceContextStore.foregroundLabelFresh().ifEmpty { pkg }

        AgentLogger.i("Privacy", "读屏被拦 tool=$tool 前台=$label($pkg) 规则=$rule")

        return ToolResult.fail(
            code = "sensitive_app_blocked",
            message = "当前前台是「$label」，属于银行 / 支付 / 密码类应用。屏幕内容不读取、不上传——" +
                "这条规则与审批档位无关，换到「完全放权」也不解除。",
            // 必须明确说「不要重试」：否则模型会把 fail 当成偶发错误，连试三次才罢休，
            // 用户看到的是「它一直在动但什么也没读出来」。
            hint = "需要操作它时请直接在手机上完成；要让我读屏，先切到别的应用再调用。" +
                "不要重复调用本工具，也不要改用截图或 OCR 绕过——它们走同一道拦截。"
        )
    }
}
