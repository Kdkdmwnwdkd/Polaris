package com.beichen.polaris.core.pit

/**
 * 坑图的**页面段**：从窗口事件里的 Activity 类名算出「这是哪一页」（总表 §11.21.2）。
 *
 * ## 要解决的问题
 *
 * 补上包名之后，键是 `com.tencent.mm/ui_tap#确认`——两个 App 的「确认」分开了，
 * 但**同一个 App 里的首页与支付页仍然是一个坑**。用户被告知「这里历史上错过 5 次」，
 * 而它其实是在另一个页面错的。坑图越攒越厚，预警却越指越偏。
 *
 * ## 为什么只认 Activity 类名，不用屏幕文本
 *
 * 屏幕文本看起来更贴切（「这一屏写了什么」），但它有一个致命的时序：
 * `UiScreenText` 在**每个动作执行后都会 `invalidate()`**。于是同一页上连着点两次，
 * 第一次的键带页面、第二次不带——**同一个位置在两种键之间来回跳**，
 * `PitBook.WARN_HITS = 3` 永远够不到。这正是本模块最怕的那种坏法：
 * 代码齐全、数据为零、不报错、不崩溃。
 *
 * Activity 类名由窗口切换事件驱动，用户在同页停留期间恒定；换页才变。它是单调的。
 *
 * 代价说清：单 Activity 架构（大量 Flutter / ReactNative / 单 Activity+Fragment 的 App）
 * 全应用只有一个类名，页面段退化成一个固定值，**等价于 App 级**——不会指错，只是不区分。
 * 这一半只能等以后有可靠的页面证据（根节点结构指纹）再补，现在硬做就是编。
 *
 * ## 为什么通用名要拒
 *
 * `MainActivity` / `BaseActivity` / `ConfirmDialog` 这类名字**不区分页面**。
 * 把它们当页面段有两种坏处：
 *
 *  - 用户看到「按页面分了」，其实首页和我的页还是同一个坑——**错误的分组比不分更误导**；
 *  - 每条记录的键都多一段无意义前缀，App 级的老记录要多查一层才命中。
 *
 * 所以通用名一律返回空串 = 退回 App 级，键与改造前逐字相同。
 *
 * ## 为什么页面段必须依附包名
 *
 * `ChatActivity` 这种名字在不同 App 里完全可能重名。没有包名时拼页面段，
 * 等于把两个 App 的页面并成一个坑——比不拼更坏。所以 [of] 只负责归一，
 * 「要不要拼」由 [PitSite] 判（没有合法包名就没有页面段）。
 *
 * ## 为什么带 `a:` 前缀
 *
 * 键格式是 `pkg/page/tool#anchor`。要做「由细到粗」的查询回退（页面级 → App 级），
 * 就必须能把「页面段」与「包名段」区分开——锚点文案里完全可能出现斜杠
 * （「转账/收款」），只按 `/` 切会切错。`a:` 开头不可能是包名（包名必须点分），
 * 于是成了无歧义的分隔标记。
 */
object PitPage {

    /** 页面段前缀。见类注释「为什么带 `a:` 前缀」。 */
    const val PREFIX = "a:"

    /** 页面段长度上限（不含前缀）。够认出 `orderdetail`，又不至于把整段内部类名塞进键。 */
    const val MAX_PAGE = 24

    /**
     * 通用末段：不区分页面，命中即视为「没有页面证据」。
     *
     * 判定在**去后缀之后**做，所以表里存的是归一形态（`main` / `base` / `dialog`…）。
     */
    private val GENERIC = setOf(
        "main", "base", "activity", "fragment", "screen", "page",
        "dialog", "dialogfragment", "popup", "popupwindow", "window",
        "view", "viewgroup", "container", "layout", "root", "home", "launcher"
    )

    /**
     * 归一后的形状：字母开头，其余字母/数字/下划线。
     *
     * **保留原始大小写**：`Pay` 在键里一眼能认，`pay` 只能猜；而类名在 Android 上
     * 本来就是固定写法，不存在「同一页两种大小写」的抖动。通用名表按小写比对。
     */
    private val SHAPE = Regex("""^[A-Za-z][A-Za-z0-9_]*$""")

    /** 视为「类名」的全限定名：至少一段点分，段内允许 `$`（内部类）。 */
    private val FQCN = Regex("""^[A-Za-z_][\w$]*(\.[\w$]+)+$""")

    /** 裸类名（部分 ROM 的窗口事件只给简名）：`ChattingUI`。见类注释。 */
    private val BARE = Regex("""^[A-Za-z_][\w$]*$""")

    /** 归一后至少要这么长。两个字符的名字（`ui` / `ok`）分辨力不够，且多半是简写脏值。 */
    private const val MIN_PAGE = 3

    /**
     * 归一成页面段：`com.tencent.mm.plugin.wallet.PayActivity` → `a:Pay`。
     *
     * 纯函数：同输入同输出，不看环境、不含随机、不含时间。
     *
     * @param className 窗口事件里的类名（可空、可为脏值）。
     * @return `a:<name>` 或空串（没有可用证据）。
     */
    fun of(className: String?): String {
        val raw = className?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        // 超长必然是脏数据（整段日志或序列化串），与包名同一口径：宁可不认。
        if (raw.length > MAX_RAW) return ""
        // 只收「全限定名」或「裸类名」。斜杠、空白、冒号都说明这不是类名
        // （窗口事件偶尔给窗口类型或日志行），塞进键里会把键撑坏。
        if (!FQCN.matches(raw) && !BARE.matches(raw)) return ""

        // 内部类（`Foo$Bar` / `Foo$1`）只取外层：页面身份由外层决定，
        // 内部类名往往是 `$ComposeView` / `$1` 这类实现细节，换实现就变。
        val dollar = raw.indexOf('$')
        val outer = if (dollar > 0) raw.substring(0, dollar) else raw

        val last = outer.substringAfterLast('.')
        // 对话框整类视为「不区分页面」：`ConfirmDialog` / `AlertDialog` / `XxxDialogFragment`
        // 去后缀后会剩下 `Confirm` / `Alert`，看起来像个页面名——但它只是这个弹窗的类名，
        // 与「用户在哪一页」是两件事。当成页面只会让同一个 App 里几十个弹窗各占一个坑。
        val lastLower = last.lowercase()
        if (lastLower.endsWith("dialog") || lastLower.endsWith("dialogfragment")) return ""
        val base = stripSuffix(last)
        if (base.length < MIN_PAGE) return ""
        val lower = base.lowercase()
        if (lower in GENERIC) return ""
        // 以 `Main` 收尾的名字也是「主容器」：`TBMainActivity` → `TBMain`。
        // 它不区分页面，却会造出一个用户看不懂的分组名（「TBMain」页），
        // 还把每条 App 级老记录多绕一层回退。宁可退回 App 级。
        if (lower.endsWith("main")) return ""
        // 容器 / 控件类不是页面：窗口事件在少数 ROM 上会把根容器的类名当 className，
        // 认了就会让整屏共用一个假页面段。
        //
        // 用白名单而不是 `endsWith("view")`：真实页面名 `ReviewActivity` 去后缀后是
        // `Review`，按「view 结尾」会把它误杀成一个不出页面的名字——不报错，只是那一页
        // 永远算 App 级。宁可列全几个容器类，也不要一条宽规则误伤。
        if (WIDGET_SUFFIX.any { lower.endsWith(it) }) return ""
        if (!SHAPE.matches(base)) return ""
        return PREFIX + base.take(MAX_PAGE)
    }

    /** 这段是不是页面段（供键解析用）。 */
    fun isPage(segment: String): Boolean =
        segment.startsWith(PREFIX) && segment.length > PREFIX.length

    /**
     * 去掉一个页面类后缀。
     *
     * 只去一个、且去完至少 [MIN_PAGE] 个字符：`PayActivity` → `pay`（与 `Pay` 归一），
     * 而 `Activity` 去完是空串——那种本来就该被通用名表拒掉。
     */
    private fun stripSuffix(last: String): String {
        val lower = last.lowercase()
        for (s in SUFFIXES) {
            if (lower.length > s.length && lower.endsWith(s)) {
                val trimmed = last.substring(0, last.length - s.length)
                if (trimmed.length >= MIN_PAGE) return trimmed
            }
        }
        return last
    }

    /**
     * 类名后缀，长的在前（`dialogfragment` 不能被 `fragment` 先啃掉一半）。
     *
     * 不含 `dialog`：对话框在 [of] 里整类拒掉了（去后缀会得到 `Confirm` 这种假页面名），
     * 留着它只会让下一个人以为「对话框也走后缀归一」。
     */
    private val SUFFIXES = listOf("activity", "fragment", "screen", "page")

    /** 控件 / 容器类名的后缀（白名单）。见 [of]。 */
    private val WIDGET_SUFFIX = listOf(
        "layout", "viewgroup", "recyclerview", "textview", "imageview",
        "webview", "button", "edittext", "scrollview", "toolbar"
    )

    /** 原始类名长度上限。见 [of]。 */
    private const val MAX_RAW = 128
}
