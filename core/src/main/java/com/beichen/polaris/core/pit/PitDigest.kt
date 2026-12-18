package com.beichen.polaris.core.pit

/**
 * 坑图的**人话版**：把 `Pit` 翻译成「谁 · 在哪 · 干了什么 · 为什么错」。
 *
 * ## 为什么这层要单独存在
 *
 * 坑图 §11.21.2 落地时只做了「记」与「在熔断文案里提一句」，用户看不到自己踩过哪些坑。
 * 要开一页给他看，第一件事就是把机器键 `com.tencent.mm/ui_tap#确认` 翻成人话——
 * 直接把键印在界面上，等于让用户读我们的内部编码。
 *
 * 这层刻意放在 core、且全是纯函数：措辞与解析是「错了不报错、只是读着别扭」的那类规则，
 * 只有 JVM 判据能钉住（`PitDigestTest` + harness）。
 *
 * ## 三条口径
 *
 * 1. **不显示原始 `code`**。`click_not_found` 对用户没有意义；但**也不吞掉**——未知 code
 *    原样显示（它来自我们自己的代码，不是模型编的），宁可露出一个陌生的英文词，
 *    也不要显示「出错了」这种什么都没说的句子。
 * 2. **时间是「多久以前」，不是时间戳**。坑是长期数据，精确到分钟只会让人以为要马上处理。
 * 3. **分组按应用，不按工具**。用户的心理单位是「微信老出错」，不是「第 7 条 ui_tap」。
 */
object PitDigest {

    /**
     * 一个位置键拆出来的五段。键里没有应用时 [pkg] 为空串，没有页面证据时 [page] 为空串。
     *
     * [page] 不带 `a:` 前缀（那是键里的分隔标记，不该给用户看）。
     * [stamp] 是结构指纹（不带 `s:` 前缀）；它**只用于证明「这一段被认出来了」**，
     * 界面上不展示——8 位十六进制对用户没有任何意义，印出来只是内部编码。
     */
    data class Site(
        val pkg: String,
        val tool: String,
        val anchor: String,
        val page: String = "",
        val stamp: String = ""
    )

    /** 界面上的一行。 */
    data class PitLine(
        /** 做了什么，如「点了「确认」」。不含应用名——应用名在组标题上。 */
        val title: String,
        /**
         * 纯动作，不含「「Pay」页 ·」前缀。
         *
         * 为什么两样都要：平铺列表（一个应用只有一种页面）里需要前缀区分同名动作；
         * 一旦按页面分了小节，小节标题已经说了「Pay 页」，行里再写一遍就是噪音。
         * 让 UI 解析 `title` 去前缀是下策——那等于把展示层拼出来的字符串再读回去。
         */
        val action: String,
        /** 页面段（不含 `a:`）；空串 = 不属于任何具体页面（老键 / 单 Activity / 没拿到类名）。 */
        val page: String,
        /** 为什么错，如「没找到那个按钮」。 */
        val reason: String,
        val hits: Int,
        val lastAt: Long,
        /** 上次失败是多久以前，已翻成人话。 */
        val age: String,
        /** 是否已到「下次动手前会提醒」的门槛。 */
        val warns: Boolean
    )

    /** 界面上的一组：一个应用下的全部坑。 */
    data class PitGroup(
        /** 包名；空串表示「通用」（升级前的老记录、或拿不到前台应用）。 */
        val appKey: String,
        val appLabel: String,
        val lines: List<PitLine>,
        /** 组内次数之和，用于组间排序。 */
        val hits: Int
    )

    /**
     * 一个应用内部按页面切出来的小节（§11.21.2 未做项：坑图页按页面筛选）。
     *
     * 页面特征落地之后，同一个应用的首页与支付页各自有坑；平铺在一张卡片里，
     * 用户看到五行「点了「确认」」，分不清哪一行在哪个页面——只能靠每行前缀猜。
     */
    data class PageSection(
        /** 页面段；空串 = 「这个应用整体」。 */
        val page: String,
        /** 小节标题，如「「Pay」页」「这个应用整体」。 */
        val label: String,
        val lines: List<PitLine>,
        /** 小节内次数之和，用于小节排序。 */
        val hits: Int
    )

    /** 没有包名的那一组用的名字。 */
    const val GENERIC_LABEL = "通用"

    /** 不属于任何具体页面的那一小节用的名字。 */
    const val APP_WIDE_LABEL = "这个应用整体"

    /**
     * 拆分位置键。
     *
     * 格式由 [PitSite.of] 保证，四种前缀段都认：
     *
     * ```
     * pkg/page/s:stamp/tool#anchor  ← 页面 + 结构指纹
     * pkg/page/tool#anchor          ← 带页面（或指纹没拿到）
     * pkg/s:stamp/tool#anchor       ← 只有结构指纹（单 Activity / 窗口事件没给类名）
     * pkg/tool#anchor               ← 加页面段之前攒的
     * tool#anchor                   ← 没有前台证据
     * ```
     *
     * **不能只按第一个 `/` 切**：那样页面段会被当成工具名的一部分，界面上显示成
     * 「点了「确认」」的工具叫 `a:Pay/ui_tap`——不报错，只是每一行都读不懂。
     *
     * 解析失败一律当「通用 + 整个键就是工具名」，不抛异常——键来自磁盘，
     * 老版本写下的格式可能与现在不同，读不了就原样展示，不能因此让整页打不开。
     */
    fun site(key: String): Site {
        var rest = key
        var pkg = ""
        var page = ""
        var stamp = ""
        val first = rest.indexOf('/')
        if (first > 0) {
            val head = rest.substring(0, first)
            // 只认「合法包名」：锚点文案里可能出现斜杠（「转账/收款」），
            // 无条件切会把 `ui_tap#转账/收款` 切成两段。
            if (PitSite.isPackage(head)) {
                pkg = head
                rest = rest.substring(first + 1)
            }
        }
        val second = rest.indexOf('/')
        if (second > 0) {
            val head = rest.substring(0, second)
            if (PitPage.isPage(head)) {
                page = head.removePrefix(PitPage.PREFIX)
                rest = rest.substring(second + 1)
            }
        }
        // 指纹段必须显式跳过：不跳的话它会被当成工具名的一部分（`s:1a2b3c4d/ui_tap`），
        // 界面上每一行动作都读不懂——与页面段当初那个坑同构。
        val third = rest.indexOf('/')
        if (third > 0) {
            val head = rest.substring(0, third)
            if (PitStamp.isStamp(head)) {
                stamp = head.removePrefix(PitStamp.PREFIX)
                rest = rest.substring(third + 1)
            }
        }
        val hash = rest.indexOf('#')
        return if (hash < 0) {
            Site(pkg, rest, "", page, stamp)
        } else {
            Site(pkg, rest.substring(0, hash), rest.substring(hash + 1), page, stamp)
        }
    }

    /**
     * 工具 + 锚点 → 一句「用户能看懂自己在干什么」的话。
     *
     * 锚点三种形态要分开说，因为用户对它们的感知完全不同：
     *  - 文案（`确认`）→ 他真看得见那几个字；
     *  - 资源 id（`@btn_ok`）→ 他看不见，但至少能对上「那个按钮」；
     *  - 坐标（`@500,1200`）→ 只能描述成「屏幕上的某个位置」。
     */
    fun action(tool: String, anchor: String): String {
        val named = anchor.isNotEmpty() && !anchor.startsWith("@")
        val label = if (named) "「$anchor」" else ""
        return when (tool) {
            "ui_tap", "ui_click", "ui_act", "web_click" ->
                if (named) "点了$label" else "点了" + spot(anchor)
            "ui_long_press" ->
                if (named) "长按了$label" else "长按了" + spot(anchor)
            "ui_input", "ui_type", "web_type" ->
                if (named) "在${label}里输入文字" else "输入了文字"
            "ui_swipe" -> "滑了一下屏幕"
            "ui_key" ->
                if (named) "按了「$anchor」键" else "按了一个键"
            "ui_tree", "ui_screenshot", "ui_batch" ->
                if (tool == "ui_screenshot") "截了一张图" else "读了一次屏幕"
            "write_file", "edit_file" -> "改文件"
            "read_file" -> "读文件"
            "shell_run", "shell_background" -> "跑了条命令"
            "app_launch" -> "打开应用"
            "app_install" -> "装应用"
            "app_uninstall" -> "卸载应用"
            "app_stop" -> "强制停止应用"
            "web_open" -> "打开网页"
            "ocr_image" -> "识别图片上的字"
            // 工具名可能因键损坏而为空：空标题会让整行只剩原因，读起来像「没找到那个按钮」
            // 却不知道在哪儿。宁可说一句泛的，也不要给一个没有主语的句子。
            else -> tool.ifBlank { "做了一次操作" }
        }
    }

    /** 坐标锚点说成「屏幕上的某个位置」；没有锚点就什么都不加。 */
    private fun spot(anchor: String): String = when {
        anchor.startsWith("@") && ',' in anchor -> "屏幕上的某个位置"
        anchor.startsWith("@") -> "一个没名字的按钮"
        else -> "一下"
    }

    /**
     * 结果码 → 人话。
     *
     * 未知码原样返回：宁可显示一个陌生的 `xxx_failed`，也不要统一成「出错了」。
     * 后者会让所有不同原因看起来像同一个问题，用户没法判断要不要管。
     */
    fun reason(code: String): String = when (code) {
        "click_not_found", "element_not_found", "not_found", "node_not_found" -> "没找到那个按钮"
        "timeout" -> "等太久没反应"
        "approval_denied", "denied" -> "你拒绝了这次操作"
        "permission_denied", "no_permission" -> "没有权限"
        "service_not_ready", "service_down" -> "无障碍服务没起来"
        "parse_error", "bad_args" -> "参数不对"
        "interrupted", "cancelled" -> "被中断了"
        "unknown" -> "原因不明"
        else -> code.ifBlank { "原因不明" }
    }

    /**
     * 多久以前。
     *
     * **不按日历日算**（不引 `LocalDate`）：那样结果依赖设备时区，测试要在不同 TZ 下
     * 各跑一遍才可信，而「1 天」与「昨天」对用户的差别远小于「3 天」与「上个月」。
     *
     * 时钟回拨（`at > now`，设备时间被改过）不单独判：差值为负自然落进 `min < 1`，
     * 说「刚刚」。为它多写一个分支只会得到一个永远杀不死的守卫——那种「写了但没人验证」
     * 的代码看着更安全，实际只是让变异门禁多一条必然 SURVIVED 的记录。
     */
    fun age(now: Long, at: Long): String {
        val min = (now - at) / 60_000
        if (min < 1) return "刚刚"
        if (min < 60) return "$min 分钟前"
        val hour = min / 60
        if (hour < 24) return "$hour 小时前"
        val day = hour / 24
        if (day < 30) return "$day 天前"
        val month = day / 30
        return if (month < 12) "$month 个月前" else "很久以前"
    }

    /**
     * 按应用分组。
     *
     * @param appName 包名 → 用户认得的名字；返回 null 表示查不到（应用已卸载、包名来自
     *   别处）。查不到就显示**包名本身**：显示「未知应用」会让三组看起来一样，
     *   而包名至少还能让懂的人对上号。
     *
     * 排序：组按次数之和降序；**「通用」组永远排最后**——它归不到具体应用，
     * 混在前面只会让用户不知道去哪修。
     */
    fun group(pits: List<Pit>, now: Long, appName: (String) -> String?): List<PitGroup> {
        val groups = LinkedHashMap<String, MutableList<Pit>>()
        pits.forEach { groups.getOrPut(site(it.key).pkg) { mutableListOf() }.add(it) }

        return groups.map { (pkg, list) ->
            val rawLines = list.map { p ->
                val s = site(p.key)
                val act = action(s.tool.ifEmpty { p.tool }, s.anchor)
                // 键损坏时 site.tool 可能为空，退回记录里的 tool 字段（PitBook 一直有存）
                PitLine(
                    // 同一 App 里两页的「确认」现在是两条记录。不标页面的话，
                    // 用户看到两行一模一样的「点了「确认」」，会以为是重复。
                    title = if (s.page.isEmpty()) act else "「${s.page}」页 · $act",
                    action = act,
                    page = s.page,
                    reason = reason(p.code),
                    hits = p.hits,
                    lastAt = p.lastAt,
                    age = age(now, p.lastAt),
                    warns = p.hits >= PitBook.WARN_HITS
                )
            }
            PitGroup(
                appKey = pkg,
                appLabel = if (pkg.isEmpty()) GENERIC_LABEL else appName(pkg) ?: pkg,
                lines = mergeLines(rawLines, now),
                hits = list.sumOf { it.hits }
            )
        }.sortedWith(
            compareBy<PitGroup> { it.appKey.isEmpty() } // false(0) 在前，通用(true=1) 在后
                .thenByDescending { it.hits }
        )
    }

    /**
     * 把展示上分不出来的行合并成一行。
     *
     * 为什么需要：结构指纹让坑图按「屏」记（同一 App 的首页与支付页分开了），
     * 但指纹本身没有人类可读的名字。如果逐条展示，单 Activity App 里同一个按钮
     * 在三屏上各错一次会变成三行一模一样的「点了「确认」」——用户会以为是重复记录，
     * 真正该看的「这里总共错过 3 次」反而被拆散。所以界面按
     * **页面 + 动作 + 原因** 合并，次数相加、时间取最近。
     *
     * 合并只影响**展示**：坑图存储与预警查询仍按带指纹的完整键各自累积
     * （`PitBook.warnFor` 不看这一层）。把次数合在一起报，比显示三条重复行诚实。
     */
    private fun mergeLines(lines: List<PitLine>, now: Long): List<PitLine> {
        val merged = LinkedHashMap<String, PitLine>()
        for (l in lines) {
            val k = l.page + "\u0000" + l.action + "\u0000" + l.reason
            val old = merged[k]
            if (old == null) {
                merged[k] = l
            } else {
                val hits = (old.hits.toLong() + l.hits).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val last = maxOf(old.lastAt, l.lastAt)
                merged[k] = old.copy(
                    hits = hits,
                    lastAt = last,
                    age = age(now, last),
                    warns = hits >= PitBook.WARN_HITS
                )
            }
        }
        return merged.values.sortedWith(
            compareByDescending<PitLine> { it.hits }.thenByDescending { it.lastAt }
        )
    }

    /** 小节标题：有页面说「「Pay」页」，没有说「这个应用整体」。 */
    fun pageLabel(page: String): String =
        if (page.isEmpty()) APP_WIDE_LABEL else "「$page」页"

    /**
     * 把界面记着的筛选值收敛到「现在真的存在的页面」。
     *
     * 为什么需要它：筛选值存在 Compose 的 `remember` 里，而数据会变——用户点了
     * 「忘掉这些记录」，或者下一次记录换了页面（页面名没了），筛选还指着旧页名。
     * 直接按旧值过滤会得到空列表：卡片一片空白，用户会以为这个应用一条坑都没有，
     * 而真相是筛选条件失效了。**空白比不筛更误导**。
     *
     * @return 仍然存在的页面；`null` = 不筛（含 picked 为 null 或已失效两种情况）
     */
    fun resolvePick(sections: List<PageSection>, picked: String?): String? =
        picked?.takeIf { p -> sections.any { it.page == p } }

    /**
     * 把一组里的行按页面切成小节（§11.21.2 未做项：坑图页按页面筛选）。
     *
     * 两条排序口径：
     *
     * 1. **「这个应用整体」永远最后**。它装的是老键、单 Activity App、拿不到类名的记录——
     *    比「Pay 页」粗一级。按次数排的话，99 次的整体记录会顶到第一屏，用户点进
     *    「想看看支付页老错哪儿」的意图就被淹没了（与「通用组永远最后」同构）。
     * 2. **小节内按次数降序、同次数按最近时间降序**，与组内行序一致；
     *    不依赖调用方先排好——这个函数在 UI 上每帧都会调，输入顺序不该成为契约。
     *
     * 空输入返回空列表：界面上「没有坑」由调用方判空，这里不造一个空小节，
     * 否则卡片里会出现一条有标题没有内容的「这个应用整体」。
     */
    fun pages(lines: List<PitLine>): List<PageSection> {
        val buckets = LinkedHashMap<String, MutableList<PitLine>>()
        lines.forEach { buckets.getOrPut(it.page) { mutableListOf() }.add(it) }
        return buckets.map { (page, list) ->
            PageSection(
                page = page,
                label = pageLabel(page),
                lines = list.sortedWith(
                    compareByDescending<PitLine> { it.hits }.thenByDescending { it.lastAt }
                ),
                hits = list.sumOf { it.hits }
            )
        }.sortedWith(
            compareBy<PageSection> { it.page.isEmpty() } // false 在前，应用整体在后
                .thenByDescending { it.hits }
        )
    }
}
