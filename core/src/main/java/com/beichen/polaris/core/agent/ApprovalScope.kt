package com.beichen.polaris.core.agent

import com.beichen.polaris.core.effects.CommandReview
import com.beichen.polaris.core.llm.primOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * R-08：审批放行的**作用域**——「本次会话不再询问」到底记住了什么。
 *
 * ## 修的是什么
 *
 * 修前 `approveAlways()` 把 `ApprovalGrouping.groupOf(toolName)` 写进 `sessionAllowed`，
 * `shell_run` 的组键只有一个 `shell`。于是：用户为了不再被 `npm install` 打断而勾选，
 * **之后所有 shell 命令都不再确认**，包括 `rm -rf`、`pm uninstall`、`git reset --hard`。
 *
 * 根因不是「少了一个判断」，而是审批键与风险的粒度对不上：组键描述的是**工具类别**，
 * 而用户同意的是**这一次的风险**。两者混在一起，勾选框就成了一个范围远大于字面意思的授权。
 *
 * ## 修法
 *
 * 把「键 / 展示名 / 能否记住」打包成一次授权，按命令内容分档：
 *  - 普通 shell（`npm install`、`gradle build`）→ 组键 `shell`，可记住；
 *  - 不可逆命令（`rm`、`dd`、`pm uninstall`…）→ 独立键，**永不可记住**，每次单独确认。
 *
 * 「永不可记住」是刻意的：一旦允许 `rm` 被记住，就等于允许了「之后任意路径的 rm」，
 * 而路径才是风险的主要变量。用户真要批量删除，多点两次的成本远低于误删一次。
 */
data class ApprovalGrant(
    /** 可记忆的授权键；不可记忆时只用于日志与去重，不会写进会话白名单。 */
    val key: String,
    /** 弹窗里的类别名，如「shell 命令」「界面点击与输入」。 */
    val label: String,
    /** 这一次能不能被「本次会话不再询问」记住。 */
    val memorizable: Boolean
) {
    /**
     * 勾选框那一行的文案。
     *
     * 不可记忆时不写「本次会话不再询问」——那会明确骗人：用户勾了，下一次照样问。
     */
    val memoLabel: String
        get() = if (memorizable) {
            "本次会话不再询问" + label.ifBlank { "同类操作" }
        } else {
            // 不写「删除/破坏类」：提权 shell、MCP 工具、重定向写文件都不是「删除类」，
            // 用一句通用文案，避免文案与实际判据再次漂移（R-08 的老毛病）。
            "该操作每次都会单独确认"
        }
}

/** 把「工具 + 本次入参」映射成一次授权。纯函数，无 Android 依赖。 */
object ApprovalScope {

    /** 走命令内容判定的工具。将来接新 shell 通道时加在这里，别在调用点 if-else。 */
    private val SHELL_TOOLS = setOf("shell_run", "shell_background")

    /** 网络外发通道（审计 F1）：唯一能把任意内容发到任意地址的工具。 */
    private const val NETWORK_TOOL = "http_request"

    /**
     * 「本回合读过私有内容之后，必须回到每次都问」的审批组。
     *
     * ## 为什么不止网络组
     *
     * `http_request` 按**域名**记忆：用户上周给 `example.com` 点过「始终允许」，
     * 这次同域 POST 就被静默放行，而它发的正是刚用 `read_file` 读完的那份东西。
     * `github_commit` 是同一类问题，只是通道不同——它按 `GIT_WRITE` 组记忆，
     * 用户点过一次之后，`read_file → commit → push` 就是零弹窗外发链。
     *
     * ## 为什么不在 EgressGuard 里再加一道
     *
     * 守卫链只管**没有审批**的通道（`web_*` / `web_search`）。这两个工具本身就
     * `needsApproval = true`，再加一道门会让同一次提交弹两个框——重复确认比不确认
     * 更危险（用户会学会闭眼点允许）。正确的位置是审批层：**同一次弹窗**，
     * 只是把「可记忆」降级为「一次性」。
     */
    val EGRESS_GROUPS: Set<String> = setOf(
        ApprovalGrouping.GROUP_NETWORK,
        ApprovalGrouping.GROUP_GIT_WRITE,
    )

    /** 剪贴板工具（审计 F9）：`get` 是读取，`set` 是写入。 */
    private const val CLIPBOARD_TOOL = "clipboard"

    /** 通知读取工具（审计 F9）。 */
    private const val NOTIFICATIONS_TOOL = "device_notifications"

    /** 读用户私有数据的工具。两者都**没有路径**可判——内容本来就在内存里。 */
    private val PRIVATE_READ_TOOLS = setOf(CLIPBOARD_TOOL, NOTIFICATIONS_TOOL)

    /** 剪贴板写入不算隐私读：它把内容**放到**用户手上，不把用户的秘密带进上下文。 */
    private const val CLIPBOARD_SET = "set"

    /** MCP 工具命名前缀，见 [com.beichen.polaris.core.mcp.mcpWireName]。 */
    private const val MCP_PREFIX = "mcp_"

    /** `identity` 参数的默认值：应用自身 uid。其余取值都算提权。 */
    private const val IDENTITY_USER = "user"

    /**
     * 一次工具调用的授权语义。
     *
     * 分档顺序即风险顺序，先命中的先返回：
     *  1. 网络外发 → 按**域名**记忆（同域只问一次，换域重问）；
     *  2. MCP 工具 → 外部服务器提供，**永不记忆**（目录注释写的就是「每次调用都需确认」）；
     *  3. 提权 shell（`identity=shizuku`）→ **永不记忆**：命令没变、权限变了；
     *  4. 不可逆命令 → 永不记忆；
     *  5. 首词安全但整体不可记忆（包装器 / 命令替换 / 重定向 / 解释器 / `cp`）→ 永不记忆；
     *  6. 读工作区外的受保护目录（`cat /sdcard/DCIM/…`）→ 按**目录**记忆，换目录重问；
     *  7. 读用户私有数据（剪贴板 / 通知）→ 剪贴板按**工具**记忆；
     *     通知按**应用集合**记忆（审计 F15：不点名应用的全量读取永不可记忆）；
     *  8. 其余 → 可记忆（`npm install`、`gradle build`、`ls`…）。
     */
    fun of(toolName: String, args: JsonObject, dangerousUi: Boolean = false): ApprovalGrant {
        val group = ApprovalGrouping.groupOf(toolName)
        val label = ApprovalGrouping.labelOf(group)

        // 界面高危（屏幕上写着转账/付款/确认支付）：这一次点击的后果是钱出去了。
        // 与 shell 的不可逆档同一条纪律——**永不可记忆**，第 1、2 档每次都问。
        // 判据来自 `dangerousUi`（调用方读屏后传入），不来自工具名：同一个 ui_tap，
        // 点「返回」和点「确认支付」在参数上完全一样（都只有 x/y）。
        if (dangerousUi) {
            return ApprovalGrant(
                key = ApprovalGrouping.GROUP_UI_DESTRUCTIVE,
                label = ApprovalGrouping.labelOf(ApprovalGrouping.GROUP_UI_DESTRUCTIVE),
                memorizable = false
            )
        }

        if (toolName == NETWORK_TOOL) {
            val host = hostOf(args)
            return if (host == null) {
                ApprovalGrant(ApprovalGrouping.GROUP_NETWORK, label, memorizable = true)
            } else {
                ApprovalGrant(
                    key = "${ApprovalGrouping.GROUP_NETWORK}:$host",
                    label = "网络请求（$host）",
                    memorizable = true
                )
            }
        }

        if (toolName.startsWith(MCP_PREFIX)) {
            return ApprovalGrant("mcp:$toolName", label, memorizable = false)
        }

        // 审计 F9：剪贴板与通知没有「路径」可判——内容本来就在内存里，PathGuard 一类
        // 判据够不着。能做的只有让用户看见。粒度按工具：同意读剪贴板不等于同意读通知
        // （一个是「我刚复制的那段」，一个是「此刻手机在响什么」，后者的范围用户很难想象）。
        if (toolName in PRIVATE_READ_TOOLS) {
            val isRead = toolName != CLIPBOARD_TOOL || actionOf(args) != CLIPBOARD_SET
            if (isRead) {
                // 审计 F15：通知还要再细一层——「读通知」不是一个范围，是几十个应用。
                // 键编入本次要读的包名集合；不点名（读全部）的授权不可记忆。
                // 判据与工具过滤共用 NotificationScope.parse：同一个 args 得到同一个范围，
                // 从构造上排除「弹窗按 A 算、实际按 B 读」。
                if (toolName == NOTIFICATIONS_TOOL) {
                    val filter = NotificationScope.parse(args)
                    return ApprovalGrant(
                        key = NotificationScope.keyOf(filter),
                        label = NotificationScope.labelOf(filter),
                        memorizable = NotificationScope.memorizable(filter)
                    )
                }
                return ApprovalGrant(
                    key = "${ApprovalGrouping.GROUP_PRIVATE_READ}:$toolName",
                    label = privateReadLabel(toolName),
                    memorizable = true
                )
            }
        }

        if (toolName !in SHELL_TOOLS) return ApprovalGrant(group, label, memorizable = true)

        val command = args["command"]?.primOrNull()?.contentOrNull.orEmpty()
        val prefix = ShellCommandRules.prefixOf(command).ifBlank { "命令" }

        // 审计 F1：只读白名单是给「应用自身 uid」定的。换个身份执行，`ls` 能看的范围
        // 完全不同——权限才是风险变量，命令文本不是。提权一律单独确认。
        val identity = args["identity"]?.primOrNull()?.contentOrNull?.trim()
        if (!identity.isNullOrEmpty() && identity != IDENTITY_USER) {
            return ApprovalGrant(
                key = "${ApprovalGrouping.GROUP_SHELL_ELEVATED}:$identity:$prefix",
                label = "提权 shell（$identity）",
                memorizable = false
            )
        }

        if (ShellCommandRules.isDestructive(command)) {
            return ApprovalGrant(
                key = "${ApprovalGrouping.GROUP_SHELL_DESTRUCTIVE}:$prefix",
                label = "shell 命令（$prefix）",
                memorizable = false
            )
        }

        // 审计 F2：首词无害不代表可以被记住（`busybox rm`、`$(rm -rf)`、`cp`、`>`）。
        val memorizable = ShellCommandRules.isMemorizable(command)
        if (!memorizable) {
            return ApprovalGrant(
                key = "${ApprovalGrouping.GROUP_SHELL_UNMEMORIZABLE}:$prefix",
                label = "shell 命令（$prefix）",
                memorizable = false
            )
        }

        // F7 路径边界：只读命令不弹窗，但「读的是谁的文件」是另一件事——
        // `cat /sdcard/DCIM/x.jpg` 把文件工具的工作区沙箱整条绕开了。
        // 只在**本来可记忆**的命令上取这一档：带重定向 / 包装器的命令已在上一步
        // 落进「每次都问」，若在这里再给一个可记忆的读键，`echo x > /sdcard/a`
        // 就能复用「读 /sdcard/a」的授权，等于把写入洗白了。
        val readScope = CommandReview.of(command).readRoot
        if (readScope != null) {
            return ApprovalGrant(
                key = "${ApprovalGrouping.GROUP_SHELL_READ}:$readScope",
                // 文案带上具体目录：用户要知道自己同意的是「相册」还是「下载」。
                label = "读取 $readScope",
                memorizable = true
            )
        }

        return ApprovalGrant(group, label, memorizable = true)
    }

    /** `action` 参数（小写）；缺省按工具自身语义处理。 */
    private fun actionOf(args: JsonObject): String? =
        args["action"]?.primOrNull()?.contentOrNull?.trim()?.lowercase()

    /** 弹窗里的类别名。写具体是哪个工具——用户要知道自己放行的是剪贴板还是通知。 */
    private fun privateReadLabel(toolName: String): String = when (toolName) {
        CLIPBOARD_TOOL -> "读取剪贴板"
        NOTIFICATIONS_TOOL -> "读取通知"
        else -> "读取本机数据"
    }

    /** 从 url 参数取主机名；解析失败返回 null（退化为整组记忆，仍然会弹窗）。 */
    private fun hostOf(args: JsonObject): String? {
        val url = args["url"]?.primOrNull()?.contentOrNull ?: return null
        return runCatching { java.net.URI(url).host?.lowercase() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * 这次调用是否落进「本回合读过私有内容之后必须重问」的范围。
     *
     * 单独暴露而不是让调用方自己写 `tainted && group in EGRESS_GROUPS`：判定与降级
     * 必须同源。两处各写一遍的结果不是「多一层保险」，而是迟早一处改了另一处没改——
     * 改的那处看起来更严格，实际却是**绕过免打扰通道的那半边**失效（弹窗照弹，
     * 但档位/白名单/截图缓存仍然放行，用户看到的是「问了但我没点它就过了」）。
     */
    fun isEgressTurn(toolName: String, taintedNow: Boolean): Boolean =
        taintedNow && ApprovalGrouping.groupOf(toolName) in EGRESS_GROUPS

    /**
     * 结合「本回合是否读过私有内容」给出**这次真正生效**的授权。
     *
     * 读过私有内容之后再外发，就不再是「同类操作」了：`http_request` 按域名记忆、
     * `github_commit` 按 GIT_WRITE 记忆，用户上周点过的「始终允许」不该替这一次签字。
     * 所以把 `memorizable` 降级为 false，并在文案里说明为什么又问了一遍
     * （不说明的话，用户会以为刚点过的允许丢了）。
     *
     * ## 为什么只降级外发组，而不是一刀切
     *
     * 把所有审批都变成「每次问」看着更安全，实际是把这套机制废掉：用户点一天
     * 「允许」之后就会闭眼点，那才是真正危险的时刻。降级的范围必须与风险同宽。
     *
     * ## 为什么本来就不可记忆时直接返回
     *
     * `rm -rf`、提权 shell、MCP 工具本来就是每次问。它们再叠一句「本回合读过私有内容」
     * 只是噪音，而且会让弹窗文案随上下文漂移——同一个命令在不同回合显示不同类别名，
     * 用户无法形成稳定预期。
     */
    fun effectiveGrant(
        toolName: String,
        args: JsonObject,
        taintedNow: Boolean,
        dangerousUi: Boolean = false,
    ): ApprovalGrant {
        val grant = of(toolName, args, dangerousUi = dangerousUi)
        if (!grant.memorizable) return grant
        if (!isEgressTurn(toolName, taintedNow)) return grant
        return grant.copy(
            memorizable = false,
            label = grant.label + " · 本回合读过私有内容",
        )
    }

    /**
     * 勾「本次会话不再询问」时，哪些组必须**绑到当前 App**上。
     *
     * ## 修的是什么
     *
     * 「界面点击与输入」按组记时，用户在某购物 App 里为了继续任务勾过一次，切到银行/支付
     * App 后同一组仍然免问——而弹窗承诺的只是「不再询问同类操作」。同类不等于同一个 App：
     * 在 A 里同意点「确认」不等于同意在 B 里点「确认」。DSH-Go 的做法是「同一 App × 同类
     * 动作」（§11.17.3），我们的键只差这一个维度。
     *
     * 读屏与截图同理：同意读某个 App 的屏幕文字，不代表允许读另一个 App 的屏幕文字。
     * 高危档（转账/付款）本来就不可记忆，不在表里也不需要表。
     */
    private val UI_SCOPED_GROUPS = setOf(
        ApprovalGrouping.GROUP_UI_ACTION,
        ApprovalGrouping.GROUP_UI_READ,
        ApprovalGrouping.GROUP_UI_SCREENSHOT,
    )

    /**
     * 包名形状（与 `PitSite.isPackage` 同一口径，但不依赖 pit 包）。
     * 包名来自窗口事件，脏值是可能的（类名、空白、换行）；不合法就退回不带 App 的旧键。
     */
    private const val MAX_PACKAGE = 128
    private val PACKAGE = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

    /**
     * 给界面类授权**绑上当前 App**：键变 `ui_action@com.tencent.mm`，文案写明是哪个应用。
     *
     * 三条边界各对一种「不报错、只是授权范围悄悄变大」：
     *  - 只绑界面类三组：shell / 文件 / 网络等键的描述里本来就没有 App 维度（文件路径、
     *    域名、命令本身才是范围），硬绑当前前台反而会让同一个 `npm install` 换个 App 就重问；
     *  - 不可记忆档原样返回：它本来就不会进白名单，改键只让日志难读；
     *  - 包名不合法/为空就退回旧键：宁可没有 App 维度，也不要把脏串拼进白名单键。
     *
     * 调用方负责先把自家包名抹掉（`PitSite.withoutOwner`）——前台是北辰自己时
     * 「北辰里的界面点击」与用户的 App 无关。
     */
    fun scopeToApp(grant: ApprovalGrant, pkg: String, appLabel: String = ""): ApprovalGrant {
        if (!grant.memorizable) return grant
        if (grant.key !in UI_SCOPED_GROUPS) return grant
        val p = pkg.trim()
        if (p.isEmpty() || p.length > MAX_PACKAGE || !PACKAGE.matches(p)) return grant
        val name = appLabel.trim().ifEmpty { p }
        val body = if (grant.key == ApprovalGrouping.GROUP_UI_READ) "屏幕文字读取"
            else ApprovalGrouping.labelOf(grant.key)
        return grant.copy(
            key = "${grant.key}@$p",
            label = "「$name」里的$body",
            memorizable = true
        )
    }

    /** 一次 granting 是否命中已有的会话白名单。不可记忆的档**永远不命中**（防御旧数据/别处写入）。 */
    fun allows(grant: ApprovalGrant, sessionAllowed: Set<String>): Boolean =
        grant.memorizable && grant.key in sessionAllowed
}
