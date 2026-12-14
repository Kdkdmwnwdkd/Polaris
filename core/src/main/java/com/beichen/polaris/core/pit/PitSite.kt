package com.beichen.polaris.core.pit

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 坑图的**位置键**：工具名 + 锚点（文案 / 资源 id / 坐标网格）。
 *
 * ## 为什么不能直接用 `FailureGuard.fingerprint`
 *
 * 指纹的用途是「同一个调用」，它把参数**逐字**折进去——`{"x":540,"y":1200}` 与
 * `{"x":541,"y":1201}` 是两个指纹。这对熔断是对的（同参打转才拦），对坑图是致命的：
 *
 * - 同一行代码每次算出的坐标都会差几个像素，于是「同一个按钮」永远攒不到第二次；
 * - 列表项里「订单 20261127001」与「订单 20261127002」是同一个位置，但指纹不同；
 * - `PitBook.WARN_HITS = 3` 于是成了永远够不到的门槛——**坑图看着能用，实际一条都不会响**。
 *
 * 所以这里换一套口径，只回答一个问题：**用户眼里的「这里」是哪里。**
 *
 * | 优先级 | 来源 | 例 |
 * |---|---|---|
 * | 1 | 文案（`text`/`label`/`target`/…） | `ui_tap#确认` |
 * | 2 | 资源 id（`id`/`resource_id`/…） | `ui_tap#@btn_ok` |
 * | 3 | 坐标网格（100px） | `ui_tap#@500,1200` |
 * | 4 | 工具本身（无参工具） | `ui_tree#` |
 *
 * ## 抹掉变量
 *
 * 文案里的数字大多是**变量**：订单号、金额、验证码、日期。留着它们，同一位置会因为
 * 「这次订单号不同」变成新坑——这正是坑攒不起来的第二个原因。所以：
 *
 * - 整串就是金额 / 日期 / 时刻 → 整个换成 `#`（除了「是个数」看不出别的）；
 * - 连续 ≥4 位数字 → `#`（订单号、手机号、验证码；`2026` 这种年份也会被抹掉，
 *   对「这里容易错」这件事没有损失）；
 * - 4 位以下保留（「确认 3 项」里的 3 有辨识意义，且不会天天变）。
 *
 * ## 为什么坐标要按网格，而不是干脆不认
 *
 * 有些工具只能按坐标点（`ui_tap` 的兜底路径），这时没有任何文案可用。完全不用坐标
 * 会把「左上角的按钮」和「右下角的按钮」合并成一个坑，预警就会指向错误的地方；
 * 用精确坐标又会退化成指纹。100px 网格是这两者之间唯一稳的刻度：手指误差、
 * 分辨率缩放的量级都在这个尺度以下，而两个不同按钮很少落进同一格。
 *
 * ## 为什么还要带包名（2026-12-11）
 *
 * 「确认」这种文案每个 App 都有。不带包名时，微信里的「确认」与淘宝里的「确认」
 * 会并成同一个坑：坏处不是多记了几次，而是**预警指错地方**——在淘宝点「确认」时
 * 被告知「这里历史上错过 5 次」，而它其实是在微信里错的。用户一旦发现提示说的是
 * 别处，就会学会忽略全部提示，坑图也就白攒了。
 *
 * 所以碰屏的工具把**前台包名**拼在键前面：`com.tencent.mm/ui_tap#确认`。
 *
 * 三条边界：
 *  - **只拼碰屏的工具**（`ui_*`）。`write_file` 的坑与前台是哪个 App 无关，
 *    拼上去反而会让同一路径在切 App 后变成两个坑。`app_launch` 也不拼——
 *    它失败时前台还是**启动前那个**应用，拼上去等于把坑记到别人家门口。
 *  - **包名不合法就当没有**。包名来自窗口事件，脏值是可能的（类名、空串、
 *    带空白的怪字符串）。宁可退回不带包名的键，也不要让一个脏串把键撑坏。
 *  - **北辰自己的包名不算**。前台是自家对话页/悬浮球时，点到的按钮属于我们，
 *    与用户的 App 无关；记进来只会让「自家界面」变成高频坑。注入方先过 [withoutOwner]，
 *    「前台是哪个 App」属于数据源的责任，本类只管拼键。
 *
 * 代价要说清：升级前攒下的坑没有包名，**拿到包名之后就查不到了**，等于重新攒。
 * 这不是遗漏——那些记录无法归属到任何一个 App，硬拿来用就是上面那种「指错地方」。
 * 拿不到包名时（窗口事件丢了、超过 60 秒）仍然按老键查，老记录继续有效。
 *
 * ## 为什么还要带页面（2026-12-12）
 *
 * 带上包名之后，微信的「确认」与淘宝的「确认」分开了；但**同一个 App 的首页与支付页
 * 仍然是一条记录**。用户在支付页被告知「这里历史上错过 5 次」，其中 3 次其实在首页——
 * 坑图越攒越厚，预警越指越偏。
 *
 * 所以键再加一段**页面段**（归一与过滤在 [PitPage]）：
 *
 * ```
 * com.tencent.mm/a:Pay/ui_tap#确认
 * ```
 *
 * 页面段**必须依附包名**（同名 Activity 跨 App 会重名），且只有碰屏工具才拼。
 * 加这一段会让升级前攒的坑查不到，所以查询走 [ancestors] 的回退链：
 * 由细到粗、**永不跨 App**——少查一层等于升级即失忆，多跨一步等于指错门牌。
 *
 * ## 为什么还要带结构指纹（2026-12-14）
 *
 * 带上页面段之后，多 Activity 的 App 分开了；但**单 Activity 架构**（Flutter /
 * ReactNative / Compose / 单 Activity+Fragment）全应用只有一个类名，页面段退化成一个
 * 固定值，首页与支付页仍是一条记录。`PitStamp` 从无障碍树的资源 id 算出这一屏的
 * 结构指纹，作为第四段拼进键：
 *
 * ```
 * com.tencent.mm/a:Pay/s:1a2b3c4d/ui_tap#确认
 * ```
 *
 * 指纹段同样**必须依附包名**且只在碰屏工具上拼（与页面段同一条理由），并且只在
 * 「这一屏至少有 3 个可辨认地标」时才发——拿不到证据就不拼，键退回上一版形态。
 * 查询回退链相应多一级：页面+指纹 → 页面 → 指纹 → App → 无 App。
 */
object PitSite {

    /** 无文案无 id 时，坐标按这个像素网格粗化。见类注释。 */
    const val GRID = 100

    /**
     * 包名长度上限。Android 的包名规范没写死，但 128 已远超任何真实包名；
     * 超过它的一定是脏数据（比如把整段类名或日志行塞进来了）。
     */
    const val MAX_PACKAGE = 128

    /** 合法包名：至少两段、点分隔、每段以字母开头。见 [packagePrefix]。 */
    private val PACKAGE = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

    /** 锚点保留长度。够认出按钮（「确认支付」四个字），又不至于把整段正文塞进键里。 */
    const val MAX_ANCHOR = 24

    /** 文案类字段，按「人怎么认这个控件」的顺序。 */
    private val ANCHORS = listOf("text", "label", "target", "title", "name", "query", "keyword", "desc")

    /** 资源 id 类字段。 */
    private val IDS = listOf("id", "resource_id", "resId", "key")

    private val XS = listOf("x", "startX", "fromX")
    private val YS = listOf("y", "startY", "fromY")

    /** 整串是金额：`￥89.00` / `$1,299` / `89 元`。 */
    private val MONEY = Regex("""^[¥￥$]?\s?\d{1,3}(,\d{3})*(\.\d+)?\s?元?%?$""")

    /** 整串是日期：`2026-12-09` / `2026/12/9` / `2026年12月9日`。 */
    private val DATE = Regex("""^\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?$""")

    /** 整串是时刻：`09:30` / `09:30:15`。 */
    private val CLOCK = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")

    /** 连续 ≥4 位数字：订单号 / 手机号 / 验证码 / 年份。 */
    private val LONG_DIGITS = Regex("""\d{4,}""")

    /**
     * 算位置键。纯函数：同输入同输出，不含时间、不含随机、不看环境。
     *
     * 键的形态是**三段式**（页面段可缺）：
     *
     * ```
     * com.tencent.mm/a:ChattingUI/ui_tap#确认     ← 带包名 + 页面
     * com.tencent.mm/ui_tap#确认                   ← 带包名，没有页面证据
     * ui_tap#确认                                  ← 老记录 / 拿不到前台
     * ```
     *
     * @param tool 工具名（`ui_tap` / `write_file` / …）。
     * @param args 该次调用的原始参数。
     * @param pkg 调用发生时的前台包名（拿不到传空串）。只在碰屏工具上生效，见类注释。
     * @param activity 调用发生时的 Activity 类名（窗口事件给的，拿不到传空串）。
     *   归一与过滤在 [PitPage]；**页面必须依附包名**——没有合法包名时不拼，
     *   否则两个 App 的同名 Activity 会并成一个坑。
     * @param stamp 调用发生时的**这一屏结构指纹**（`PitStamp.of` 的输出，拿不到传空串）。
     *   只认 `s:` + 8 位十六进制；形态不对一律当没有证据（不抛异常）。
     *   同样必须依附包名，且只在碰屏工具上拼。
     */
    fun of(
        tool: String,
        args: JsonObject,
        pkg: String = "",
        activity: String = "",
        stamp: String = ""
    ): String =
        packagePrefix(tool, pkg) + pagePrefix(tool, pkg, activity) +
            stampPrefix(tool, pkg, stamp) + bareSite(tool, args)

    /**
     * 页面段（`a:ChattingUI/` 或空串）。
     *
     * 三条拒绝，任一命中就当「没有页面证据」，键与上一版逐字相同：
     *  - 非碰屏工具（写文件与在哪一页无关）；
     *  - 没有合法包名（同名 Activity 跨 App 会撞）；
     *  - [PitPage] 判不出页面（空类名 / 通用名 / 脏值）。
     */
    fun pagePrefix(tool: String, pkg: String, activity: String): String {
        if (packagePrefix(tool, pkg).isEmpty()) return ""
        val page = PitPage.of(activity)
        return if (page.isEmpty()) "" else "$page/"
    }

    /**
     * 结构指纹段（`s:1a2b3c4d/` 或空串）。
     *
     * 三条拒绝，任一命中都当「这一屏没有结构证据」，键退回上一版形态：
     *  - 非碰屏工具（写文件与屏幕长什么样无关）；
     *  - 没有合法包名（指纹的 id 集合跨 App 完全可能重名）；
     *  - 不是 [PitStamp.of] 产出的合法形态（空串、脏值、被锚点斜杠切出来的半截）。
     *
     * 只校验形态、不重算指纹：指纹由数据源算出，这里只管「能不能进键」。
     * 校验与拼接共用 [PitStamp.isStamp] 一处——两边口径分叉就会出现
     * 「写得进去、查不出来」，坑照攒、预警永远不响。
     */
    fun stampPrefix(tool: String, pkg: String, stamp: String): String {
        if (packagePrefix(tool, pkg).isEmpty()) return ""
        val s = stamp.trim()
        if (!PitStamp.isStamp(s)) return ""
        return "$s/"
    }

    /**
     * 键的解析结果（包名 / 页面 / 指纹 / 剩余 `tool#anchor`）。
     *
     * 解析与回退、粒度说明、界面拆键共用这一处：同一套「什么算一段」的规则
     * 只写一遍，才不会出现「查得到但拆不开」或「拆得开但查不到」。
     */
    internal data class Parts(
        val pkg: String = "",
        val page: String = "",
        val stamp: String = "",
        val rest: String
    )

    /**
     * 按段校验解析键：只有合法包名 / `a:` 页面 / `s:` 指纹才算前缀段。
     *
     * **不能按 `/` 全切**：锚点文案里可能出现斜杠（「转账/收款」），
     * 全切会把 `ui_tap#转账/收款` 切成两段。顺序固定为包名 → 页面 → 指纹；
     * 缺页面的键（只有包名+指纹）也能解析，因为页面段不是指纹段的前置条件。
     */
    internal fun parse(key: String): Parts {
        var rest = key
        var pkg = ""
        var page = ""
        var stamp = ""
        fun head(t: String): Pair<String, String>? {
            val i = t.indexOf('/')
            if (i <= 0) return null
            return t.substring(0, i) to t.substring(i + 1)
        }
        head(rest)?.let { (h, t) ->
            if (isPackage(h)) {
                pkg = h
                rest = t
            }
        }
        head(rest)?.let { (h, t) ->
            if (PitPage.isPage(h)) {
                page = h
                rest = t
            }
        }
        head(rest)?.let { (h, t) ->
            if (PitStamp.isStamp(h)) {
                stamp = h
                rest = t
            }
        }
        return Parts(pkg, page, stamp, rest)
    }

    /**
     * 查询回退链：由细到粗，**永不跨 App**。
     *
     * ```
     * com.tencent.mm/a:Pay/s:1a2b3c4d/ui_tap#确认   ← 页面 + 指纹
     * com.tencent.mm/a:Pay/ui_tap#确认              ← 同页、但这一屏没有指纹证据（或老记录）
     * com.tencent.mm/s:1a2b3c4d/ui_tap#确认         ← 同结构指纹、但窗口事件没给类名
     * com.tencent.mm/ui_tap#确认                    ← App 级（加页面段之前攒的）
     * ui_tap#确认                                   ← 无 App 的老记录
     * ```
     *
     * 为什么需要：每加一段都会让**升级前攒的坑查不到**（旧记录少一段）。
     * 没有回退，用户升一次级就失忆一次，而坑是暗的——丢了不会响。
     * 回退只用来看记录（预警文案），不参与任何拦截判定。
     *
     * 为什么不许跨 App（上一轮已钉）：同名按钮在别处错过，不代表这里会错；
     * 指错门牌的提示会让用户学会忽略全部提示。
     *
     * 实现按段校验而不是按 `/` 全切：锚点文案里可能出现斜杠（「转账/收款」）。
     * 候选列表**去重且不造不存在的中间态**：例如页面段必须带包名，
     * 所以不会出现 `a:Pay/ui_tap#确认` 这种永远不会被写进去的键。
     */
    fun ancestors(key: String): List<String> {
        if (key.isEmpty()) return emptyList()
        val p = parse(key)
        val out = LinkedHashSet<String>(5)
        out.add(key)
        // 去掉指纹：保留同页精度（页面级就是比结构指纹粗一级，但仍是这一页的账）
        if (p.stamp.isNotEmpty()) {
            out.add(buildParts(p.pkg, p.page, "", p.rest))
        }
        // 去掉页面但保留指纹：单 Activity App 常常拿不到有区分力的类名，
        // 但结构指纹仍然成立。少了这一级，这类 App 会直接掉到 App 级。
        if (p.page.isNotEmpty() && p.stamp.isNotEmpty()) {
            out.add(buildParts(p.pkg, "", p.stamp, p.rest))
        }
        if (p.pkg.isNotEmpty()) {
            out.add(buildParts(p.pkg, "", "", p.rest))
        }
        out.add(p.rest)
        return out.toList()
    }

    /** 按三段拼回键；空段自动略过。 */
    private fun buildParts(pkg: String, page: String, stamp: String, rest: String): String =
        buildString {
            if (pkg.isNotEmpty()) append(pkg).append('/')
            if (page.isNotEmpty()) append(page).append('/')
            if (stamp.isNotEmpty()) append(stamp).append('/')
            append(rest)
        }

    /**
     * 命中的回退记录比查询键粗在哪——给熔断文案补的一句「这是多大范围的账」。
     *
     * 修前只有一句「不区分页面」：加了指纹段之后，页面级命中与指纹级命中
     * 是两种不同的粗法，一律说「不区分页面」会让模型把「同一页的不同屏」听成
     * 「整个 App」——说错精度与不说明同样是误导。
     *
     * @return 括号内的人话；两键同级或无法判断时返回空串（调用方不附言）。
     */
    fun coarserNote(site: String, hit: String): String {
        if (site.isEmpty() || hit.isEmpty() || site == hit) return ""
        val q = parse(site)
        val h = parse(hit)
        if (q.pkg.isEmpty() || q.pkg != h.pkg) return "不区分应用的旧记录"
        val pageDiff = q.page.isNotEmpty() && h.page != q.page
        val stampDiff = q.stamp.isNotEmpty() && h.stamp != q.stamp
        return when {
            pageDiff && stampDiff -> "这个应用里的记录，不区分页面和具体界面"
            pageDiff && q.stamp.isNotEmpty() -> "这个应用里同一界面的记录，不区分页面"
            pageDiff -> "这个应用里的记录，不区分页面"
            stampDiff && q.page.isNotEmpty() -> "这个页面的记录，不区分具体界面"
            stampDiff -> "这个应用里的记录，不区分具体界面"
            else -> "这个应用里的记录，不区分页面"
        }
    }

    /**
     * 这个工具的失败该不该记在「某个 App」名下。
     *
     * 用前缀判而不是白名单：以后加 `ui_xxx` 自动就对了，不会因为忘改一张名单
     * 又退回「跨 App 并坑」——那种坏法不报错，只是预警开始指错地方。
     */
    fun usesScreen(tool: String): Boolean = tool.startsWith("ui_")

    /**
     * 键前缀（`com.x/` 或空串）。
     *
     * 两条拒绝：非碰屏工具、脏包名。自家包名由注入方先经 [withoutOwner] 抹掉——
     * 「前台是哪个 App」是数据源的责任，位置键只管「键怎么拼」。
     */
    fun packagePrefix(tool: String, pkg: String): String {
        if (!usesScreen(tool)) return ""
        val p = pkg.trim()
        if (!isPackage(p)) return ""
        return "$p/"
    }

    /**
     * 是不是一个能进键的包名。**键解析与键拼接共用这一处**：两边口径一旦分叉，
     * 出现的就是「写得进去、查不出来」——坑照攒，预警永远不响。
     */
    fun isPackage(pkg: String): Boolean =
        pkg.isNotEmpty() && pkg.length <= MAX_PACKAGE && PACKAGE.matches(pkg)

    /**
     * 自家界面不算坑：前台是北辰自己的对话页/悬浮球时，点到的是我们的按钮，
     * 与用户的 App 无关。注入前台包名时先过这一道，返回空串即「不拼包名」。
     *
     * 返回值去掉首尾空白：调用方拿到的就是能直接拼进键的包名，不必再 trim 一次。
     */
    fun withoutOwner(pkg: String, ownPackage: String): String {
        val p = pkg.trim()
        return if (p == ownPackage.trim()) "" else p
    }

    /** 不带包名的位置键（本类改造前的全部逻辑，原样保留）。 */
    private fun bareSite(tool: String, args: JsonObject): String {
        val anchor = ANCHORS.firstNotNullOfOrNull { k -> text(args, k)?.let(::scrub)?.takeIf { it.isNotEmpty() } }
        // 整串都是变量（金额/日期/验证码）时 scrub 返回单个 `#`：键里再拼一个 `#`
        // 就成了 `ui_tap##`，与「无锚点」的 `ui_tap#` 只差一个符号——两者在语义上
        // 本来也不该分开（都是「这个位置，但说不出它叫什么」），统一成一个。
        if (anchor != null) return if (anchor == "#") "$tool#" else "$tool#$anchor"

        val id = IDS.firstNotNullOfOrNull { k -> text(args, k)?.takeIf { it.isNotBlank() } }
        if (id != null) return "$tool#@${id.take(MAX_ANCHOR)}"

        coordSite(args)?.let { return "$tool#$it" }

        // 无参工具（`ui_tree` / `read_file` 用路径当锚点的情况已在 ANCHORS 里没有……
        // 路径不是控件锚点，落到这里就是「工具本身」一个位置：对它来说这是对的，
        // 同一个工具的失败原因（服务未就绪、权限不足）与「点了哪个按钮」无关。
        return "$tool#"
    }

    /**
     * 抹掉文案里的变量，保留辨识部分。
     *
     * 顺序有讲究：先判「整串是金额/日期/时刻」，再抹长数字。反过来的话
     * `2026-12-09` 会先被抹成 `#-#-#`，虽然也能区分，但同一位置在不同日期会得到
     * `#-#-#`（这倒是一致）……真正的问题是 `￥89.00` 会变成 `￥#.#`，
     * 看起来还像个金额，等于白抹。
     *
     * @param max 截断长度。默认 [MAX_ANCHOR]（按钮锚点只要认出是哪个按钮）；
     *   判据库要存整句（[com.beichen.polaris.core.agent.DoneLibrary] 传 60），
     *   所以这个长度必须是参数而不是常量——按锚点长度截，判据会被剪成半句，
     *   而「半句判据」比没有更误导。
     */
    fun scrub(raw: String, max: Int = MAX_ANCHOR): String {
        val s = raw.trim().replace(Regex("""\s+"""), " ")
        if (s.isEmpty()) return s
        if (MONEY.matches(s) || DATE.matches(s) || CLOCK.matches(s)) return "#"
        val scrubbed = LONG_DIGITS.replace(s, "#")
        // 连着的多个 # 折成一个：`订单 ## 号` 与 `订单 # 号` 是同一件事。
        val collapsed = scrubbed.replace(Regex("#+"), "#").trim()
        return if (collapsed.length <= max) collapsed else collapsed.take(max)
    }

    /** 连续 ≥4 位数字是否被抹成 `#`——判据用，别在业务里调。 */
    internal fun hasVariableDigits(raw: String): Boolean = LONG_DIGITS.containsMatchIn(raw)

    private fun coordSite(args: JsonObject): String? {
        val x = int(args, XS) ?: return null
        val y = int(args, YS) ?: return null
        // floorDiv 而不是 /：负坐标（多屏拼接时会出现）向下取整才与正数同侧一致。
        return "@${Math.floorDiv(x, GRID) * GRID},${Math.floorDiv(y, GRID) * GRID}"
    }

    private fun text(args: JsonObject, key: String): String? {
        val p = args[key] as? JsonPrimitive ?: return null
        if (!p.isString) return null
        return p.content
    }

    private fun int(args: JsonObject, keys: List<String>): Int? {
        for (k in keys) {
            val p = args[k] as? JsonPrimitive ?: continue
            p.content.toIntOrNull()?.let { return it }
        }
        return null
    }
}
