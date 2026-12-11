package com.beichen.polaris.core.agent

/**
 * 「这个应用里的屏幕内容不许进模型」——App 级隐身的名单与判定。
 *
 * ## 为什么需要它
 *
 * 读屏与截图会把整屏文字/像素交给模型，而模型请求发往云端供应商。在微信里这是
 * 用户自己选的代价；在银行 App 里不是——那一屏可能有余额、卡号后四位、转账对象。
 * 用户没有同意把这些发出去，档位也不该成为「同意」的同义词。
 *
 * 所以这条规则**与档位无关**：第 1/2/3 档都拦。它的位置在「读之前」，不是
 * 「弹窗时」——弹窗预览本身也要贴屏幕片段，等于已经读进来了。
 *
 * ## 名单怎么选
 *
 * 按包名的**段**匹配（`.` 分隔），不用整串包含：`com.example.bankruptcy` 这种
 * 游戏名不该被当成银行。两类规则：
 *
 *  - 通用段：`bank`（含 bankof / mobilebank 等形态）/ `alipay*` / `unionpay*` /
 *    `wallet*` / 密码管理器；
 *  - 具体银行缩写：`icbc` / `ccb` / `boc*` / `cmbchina` 等——它们的包名里没有
 *    「bank」这个词。
 *
 * 宁可宽一点：误拦的代价是「这个 App 里只能自己动手」，漏拦的代价是账单外泄。
 *
 * ## 为什么不判「微信」
 *
 * 微信既聊天也转账。整体隐身会让「读一下这条消息」也做不了；转账风险交给
 * 高危词 + 审批（[UiDangerWords]）那一层。名单只放**整机都是金融**的应用。
 *
 * 纯函数、零 Android 依赖，JVM 单测可直接断言。
 */
object SensitiveApps {

    /**
     * 段前缀名单。顺序无关紧要；命中的那个词会进日志，方便解释「为什么这次被拦」。
     *
     * 维护提醒：新增一家银行时，先确认真实包名（`adb shell pm list packages | grep 关键字`），
     * 再取它最独特的那一段。不要加「abc」「boc」这种两三个字母还会撞车的词——
     * 这里已经有的 `boc` 是因为中行的包名段是 `bocmbci`，`boc` 单独成段的应用极少。
     */
    private val SEGMENT_PREFIXES: List<String> = listOf(
        // 银行（包名里通常没有 bank 这个词）
        "icbc", "ccb", "boc", "abchina", "cmbchina", "psbc", "spdb",
        "citic", "cebbank", "cmbc", "pingan", "hxb", "cib", "bosc", "nbcb",
        "chinamworld", "csii",
        // 支付 / 钱包
        "alipay", "unionpay", "tenpay", "wallet", "paypal",
        // 密码管理器
        "1password", "onepassword", "bitwarden", "keepass", "lastpass", "dashlane",
    )

    /**
     * 「bank」这一段的判定比其它词窄：`com.example.bankruptcy` 是游戏，不是银行。
     *
     * 真银行不只有 `bank` 一段，还有 `bankofbeijing` / `bankcomm` / `mobilebank`
     * 这些形态，所以按「等于 / 以 bankof、bankcomm 开头 / 以 bank 结尾」判，
     * 而不是简单的 `startsWith("bank")`。
     */
    private fun isBankSegment(segment: String): Boolean =
        segment == "bank" ||
            segment.startsWith("bankof") ||
            segment.startsWith("bankcomm") ||
            segment.endsWith("bank")

    /**
     * @return 命中的规则词；null = 不是敏感应用（空包名也算「不是」——不知道就不拦，
     *   否则无障碍没连上时所有读屏都会被挡掉）
     */
    fun matchedRule(pkg: String): String? {
        val normalized = pkg.trim().lowercase()
        if (normalized.isEmpty()) return null
        for (segment in normalized.split('.')) {
            if (segment.isEmpty()) continue
            if (isBankSegment(segment)) return "bank"
            for (rule in SEGMENT_PREFIXES) {
                if (segment.startsWith(rule)) return rule
            }
        }
        return null
    }

    /** 是否敏感应用。 */
    fun isSensitive(pkg: String): Boolean = matchedRule(pkg) != null

    /** 仅供 harness / 诊断：当前名单（含单独判定的 bank）。 */
    fun rules(): List<String> = SEGMENT_PREFIXES + "bank"
}
