package com.beichen.polaris.core.agent

/**
 * 「现在这棵树是不是北辰自己的界面」（总表 §7 第 4 条）。
 *
 * ## 为什么需要它
 *
 * 用户说「打开设置，把字体调大」时，Agent 第一步 `ui_tree`，此刻前台的**正是北辰的对话页**
 * （用户刚在这里说完话）。原实现只判 `rootInActiveWindow == null`，于是把自家界面原样交给
 * 模型：一排「新建对话 / 会话列表 / 设置」按钮，模型照着点，任务从第一步就跑偏。
 *
 * 更贵的是它不报错：模型拿到一份**看起来完全正常**的树，会认为「当前就在目标页面」，
 * 后面每一步都建立在错的页面上。跟 `ScreenChangeReceipt` 里「点空了但返回 true」同类。
 *
 * ## 判定口径
 *
 * - 只认**完全相等**：`com.beichen.polaris` 与 `com.beichen.polaris.debug` 是不同包。
 *   宁可漏判（多给一份自家树）也不误判——误判的代价是「明明在目标 App 里却读不到界面」，
 *   用户只会觉得工具坏了。
 * - 包名为空一律**不判**：拿不到包名时按「不知道」处理，与 `SensitiveScreenGuard` 同一取舍
 *   （把「不知道」当成「是自己」，会让所有读屏都不可用）。
 * - 自身包名由调用方传入，本模块不依赖 `Context`——否则这条规则只能靠真机验证。
 */
object SelfWindow {

    /** 命中自身界面时的结果码（工具文案与日志据此识别）。 */
    const val CODE: String = "ui_tree_self_window"

    /**
     * 兜底自身包名：无障碍服务不在线时（正好是走调试通道的场景）拿不到 `Context.packageName`。
     *
     * 与 `app/build.gradle` 的 `applicationId` 一致，且该项目**刻意不用 `applicationIdSuffix`**
     * 隔离 debug（理由见 build.gradle 注释），所以 debug / release 包名相同，常量不会失效。
     */
    const val FALLBACK_OWN_PACKAGE: String = "com.beichen.polaris"

    /**
     * @param rootPackage 当前界面根节点的包名（拿不到传 null）
     * @param ownPackage 北辰自己的包名（`Context.packageName`）
     */
    fun isSelf(rootPackage: String?, ownPackage: String): Boolean {
        val root = rootPackage?.trim().orEmpty()
        val own = ownPackage.trim()
        if (root.isEmpty() || own.isEmpty()) return false
        return root == own
    }

    /**
     * 给模型看的说明。必须同时说清三件事：**这是什么**、**为什么没给节点**、**下一步怎么办**。
     * 少任何一件，模型都会把「空结果」当成「界面是空的」然后乱点。
     */
    fun message(): String = buildString {
        append("当前前台是北辰自己的界面，没有返回任何节点——")
        append("在这份界面上点击只会点到北辰自己的按钮（新建对话、会话列表等），与任务无关。")
        append("下一步：若任务是操作别的应用，先用 ui_launch 启动目标应用再 ui_tree；")
        append("若用户本意就是操作北辰自身，请让用户手动完成，这类操作不通过界面自动化进行。")
    }
}
