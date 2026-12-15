package com.beichen.polaris.core.effects

/**
 * 后果预演：一个动作还会**顺带**弄坏什么（总表 §11.21.4）。
 *
 * ## 为什么不交给模型推理
 *
 * 「退这一单会怎样」这种问题，模型答得又顺又像样，但那是编的：它会说「优惠券可能
 * 会退回」——实际不退。总表判断得干脆：这类连带影响**只能查表**，不能推理。
 * 所以这里是一张人工维护的确定性映射，`of(action) -> [受影响对象]`，同输入同输出。
 *
 * ## 表最容易烂的方式：写了永远不响
 *
 * 上一轮坑图踩过一次——落盘、聚合、阈值代码全在，因为匹配键选错，一条都不会响，
 * 不报错、不崩溃。后果预演有同样的病：规则词写偏一个字，整条就是死规则，而页面上
 * 看不出来。所以：
 *
 * - 每条规则必须在 [RULES] 里，且在 `EffectsTest` 的**独立例句表**里有一句人话
 *   （不是拿规则自己的词拼出来的）——新增规则不写例句，测试直接红；
 * - 匹配用「必须同时出现主词与对象」的双条件，`搜索卸载教程` 不会被当成卸载。
 *
 * ## 宁可少报，不可乱报
 *
 * 提示疲劳是这个功能唯一的死法：报三次假的，第四次真的也没人看。所以：
 *
 * | 做法 | 原因 |
 * |---|---|
 * | 不做宽泛同义词（「卸了」不认） | 认错一次就是假提示 |
 * | 排除词（记录/详情/教程/规则） | 点「退款详情」不是退款 |
 * | 最具体优先（长词赢） | 「清空聊天记录」不该报成清缓存 |
 * | 只读动作不查 | 搜索框里打「退款」没有后果 |
 *
 * 漏报的代价是「用户不知道 B 被弄坏了」，误报的代价是「用户以后不看提示」。
 * 后者更贵，因为它把这个功能本身废掉了。
 *
 * ## 为什么规则要带包名（2026-12-15，§11.21.4 未做项 ②）
 *
 * 原来键只有规则 id：「卸载」「退款」这类按钮每个 App 都有，微信卸载会带走本机
 * 聊天记录，淘宝卸载不会——共用一条规则要么全报、要么全不报。现在 [Rule.app]
 * 可以写包名：**同 id 的 App 专属规则顶掉通用那条**（不同 App 各用各的），
 * 拿不到包名、脏包名就回退通用表；自家界面由调用方先过 `PitSite.withoutOwner`。
 * 核心模块互不依赖，包名形状校验与 `PitSite.isPackage` 同一口径（[appOf]）。
 *
 * ## 为什么规则还能由用户自己加（2026-12-15，§11.21.4 未做项 ④）
 *
 * 内置表只收通用事实 + 两条能说清事实的 App 专属规则；「卸载微信 → 小程序登录态
 * 没了」这类语义依赖系统里没有可查的事实，只能靠人写。用户写的规则走
 * [DependencyRules]（校验 / 净化 / 转成 [Rule]），从 [of] 的 `extra` 传进来，
 * **只补充不替换**内置规则。三处落点（审批卡 / 计划卡片 / 执行日志）同一份来源，
 * 避免某一处报了、另一处不报。
 *
 * 纯函数、零 Android。
 */
object Effects {

    /**
     * 包名口径与 `PitSite.isPackage` / `ApprovalScope` 一致：核心模块间不互相依赖，
     * 各自保留一份；测试用同一组样本钉住它们不分叉。
     */
    private const val MAX_PACKAGE = 128
    private val PACKAGE = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

    /** 后果的种类。顺序即 [note] 里的展示顺序：先说要坏的，再说要花的，最后说丢的。 */
    enum class Kind {
        /** 别的东西不能用了。 */
        BREAKS,

        /** 花掉 / 用掉，回不来但不算损失。 */
        SPENDS,

        /** 东西没了。 */
        LOSES
    }

    /** 一条后果。[what] 写成结果短语，能直接接在「还会顺带：」后面读。 */
    data class Effect(val what: String, val kind: Kind)

    /**
     * 一条规则。
     *
     * @param anyOf 主词，必须命中其一（取最长命中词作「具体度」）。
     * @param with 对象词，非空时必须命中其一——「卸载」+「应用」都在才算卸载。
     * @param notWith 排除词，命中任一则整条规则不成立（「退款详情」不是退款）。
     */
    data class Rule(
        val id: String,
        val anyOf: List<String>,
        val with: List<String> = emptyList(),
        val notWith: List<String> = emptyList(),
        val effects: List<Effect>,
        /** 适用包名；null = 通用规则。同一 id 的 App 专属规则会顶掉通用那条。 */
        val app: String? = null
    )

    /** 一条命中：[rule] 是规则 id。不记命中的词——它只用来算「具体度」，记下来没人读。 */
    data class Hit(val rule: String, val effect: Effect)

    /**
     * 规则表。**新增一条必须同时在 `EffectsTest.FIXTURES` 里写一句自然例句**，
     * 否则「每条规则都有例句」的判据会红——那张例句表就是防死规则的。
     */
    val RULES: List<Rule> = listOf(
        Rule(
            id = "uninstall",
            // 不要求对象词：按钮上就印着两个字「卸载」，微信/淘宝这些名字在标题栏。
            // 要求「卸载」+「应用」同时出现，会把最常见的那种按钮全漏掉——而漏报
            // 的后果正是这个功能要防的「我把 B 弄坏了」。宽度靠排除词收：
            // 带「教程/记录/怎么」的是查询页，不是动作。
            anyOf = listOf("卸载"),
            notWith = listOf("教程", "说明", "记录", "列表", "帮助", "攻略", "怎么", "如何", "残留"),
            effects = listOf(
                Effect("登录态失效", Kind.BREAKS),
                Effect("本地草稿丢失", Kind.LOSES),
                Effect("桌面小组件消失", Kind.BREAKS),
                Effect("离线数据要重新下载", Kind.LOSES)
            )
        ),
        Rule(
            id = "logout",
            anyOf = listOf("退出登录", "登出", "退出账号"),
            effects = listOf(
                Effect("这台设备上该账号的会话结束", Kind.BREAKS),
                Effect("下次要重新输密码或验证码", Kind.SPENDS)
            )
        ),
        Rule(
            id = "delete_account",
            anyOf = listOf("注销账号", "注销账户", "删除账号", "销户"),
            effects = listOf(
                Effect("账号下的数据不可恢复", Kind.LOSES),
                Effect("用同一账号登录的其他 App 一起失效", Kind.BREAKS)
            )
        ),
        Rule(
            id = "clear_data",
            anyOf = listOf("清除数据", "清空数据", "清除应用数据", "清除全部数据", "清除app数据"),
            effects = listOf(
                Effect("账号与设置一并清空", Kind.LOSES),
                Effect("离线内容要重新下载", Kind.LOSES)
            )
        ),
        Rule(
            id = "clear_cache",
            anyOf = listOf("清除缓存", "清理缓存", "清空缓存"),
            effects = listOf(
                Effect("其他 App 的离线内容可能一起没", Kind.BREAKS),
                Effect("首次打开会变慢", Kind.SPENDS)
            )
        ),
        Rule(
            id = "refund",
            anyOf = listOf("退款", "退货", "退这单", "退订单"),
            notWith = listOf("记录", "详情", "进度", "规则", "说明", "客服", "政策"),
            effects = listOf(
                Effect("运费险用掉", Kind.SPENDS),
                Effect("优惠券不退", Kind.LOSES),
                Effect("积分扣回", Kind.LOSES)
            )
        ),
        Rule(
            id = "cancel_order",
            anyOf = listOf("取消订单", "取消这单"),
            effects = listOf(
                Effect("锁定的优惠券不一定退回", Kind.LOSES),
                Effect("运费险可能失效", Kind.BREAKS)
            )
        ),
        Rule(
            id = "revoke_permission",
            anyOf = listOf("关闭", "拒绝", "禁用"),
            with = listOf("权限", "定位", "位置信息", "通知", "推送", "麦克风", "相机", "通讯录", "相册"),
            effects = listOf(
                Effect("其他依赖这项权限的 App 一起失效", Kind.BREAKS),
                Effect("后台任务可能被系统掐断", Kind.BREAKS)
            )
        ),
        Rule(
            id = "unbind",
            anyOf = listOf("解绑", "解除绑定"),
            effects = listOf(
                Effect("依赖这个绑定的服务停用", Kind.BREAKS)
            )
        ),
        // ---- App 专属规则：同 id 顶掉上面那条通用规则 ----
        // 只写能说清事实的：微信卸载 / 清数据会连本机聊天记录一起带走（没有云端可找回）。
        // 不为了演示编造淘宝、美团等 App 的「退款差异」——那是在猜别人的政策。
        Rule(
            id = "uninstall",
            app = "com.tencent.mm",
            anyOf = listOf("卸载"),
            // 这行注释让 App 专属规则与通用规则在源码里可分辨（变异锚点不共用）。
            notWith = listOf("教程", "说明", "记录", "列表", "帮助", "攻略", "怎么", "如何", "残留"),
            effects = listOf(
                Effect("登录态失效", Kind.BREAKS),
                Effect("本地草稿丢失", Kind.LOSES),
                Effect("桌面小组件消失", Kind.BREAKS),
                Effect("离线数据要重新下载", Kind.LOSES),
                Effect("本机聊天记录一并删除", Kind.LOSES)
            )
        ),
        Rule(
            id = "clear_data",
            app = "com.tencent.mm",
            anyOf = listOf("清除数据", "清空数据", "清除应用数据", "清除全部数据", "清除app数据"),
            effects = listOf(
                Effect("账号与设置一并清空", Kind.LOSES),
                Effect("离线内容要重新下载", Kind.LOSES),
                Effect("本机聊天记录一并清空", Kind.LOSES)
            )
        )
    )

    /**
     * 归一包名：空串、超长、带斜杠/空白这类脏值一律当「不知道是哪个 App」。
     *
     * 脏包名来自窗口事件（可能夹类名、换行），拿它去匹配只会把键撑坏；
     * 自家包名不在这里处理——「前台是不是北辰自己」是数据源的责任，调用方先过
     * `PitSite.withoutOwner`。
     */
    internal fun appOf(raw: String): String {
        val p = raw.trim()
        return if (p.length <= MAX_PACKAGE && PACKAGE.matches(p)) p else ""
    }

    /**
     * 这次真正生效的规则表：通用规则原样保留，同 id 的 App 专属规则替换对应那条，
     * App 独有的新 id 追加在末尾。拿不到包名（或这个 App 没有专属规则）→ 通用表。
     */
    internal fun activeRules(rules: List<Rule>, rawPkg: String): List<Rule> {
        val generic = rules.filter { it.app == null }
        val pkg = appOf(rawPkg)
        if (pkg.isEmpty()) return generic
        val own = rules.filter { it.app == pkg }
        if (own.isEmpty()) return generic
        val ownById = own.associateBy { it.id }
        val genericIds = generic.map { it.id }.toSet()
        return generic.map { ownById[it.id] ?: it } + own.filter { it.id !in genericIds }
    }

    /**
     * 查这次动作的连带影响。
     *
     * @param action 这次要作用的对象（按钮文字 / 链接标题 / 命令），一般来自
     *   `Playbook.actionOf(args)`。
     * @param readOnly 只读调用没有外部效果——搜索框里打「退款」不该报「运费险用掉」。
     * @param pkg 当前前台包名（已抹掉自家）；空串 / 脏值回退通用规则。
     * @param extra 用户自定义的规则（§11.21.4 ④，来自 [DependencyRules.toRules]）。
     *   **只做补充，不替换内置规则**：用户写「卸载微信」是为了把「小程序登录态没了」
     *   补进来，不是要把内置的「登录态失效、草稿丢失」顶掉。自定义规则之间仍按
     *   「最具体优先」取（写了两条时长的赢）。
     * @return 命中项，按「最具体的规则优先」排列；没命中返回空表。
     */
    fun of(
        action: String,
        readOnly: Boolean = false,
        pkg: String = "",
        extra: List<Rule> = emptyList()
    ): List<Hit> {
        val base = hitsOf(action, readOnly, pkg, RULES)
        if (extra.isEmpty()) return base
        val custom = hitsOf(action, readOnly, pkg, extra)
        if (custom.isEmpty()) return base
        if (base.isEmpty()) return custom
        return (base + custom).distinctBy { it.effect.what }
    }

    /** 可注入规则表的内部入口：JVM 测试用它钉「两个 App 同名动作不共用一条规则」。 */
    internal fun hitsOf(
        action: String,
        readOnly: Boolean,
        pkg: String,
        rules: List<Rule>
    ): List<Hit> {
        if (readOnly) return emptyList()
        val text = normalize(action)
        if (text.isEmpty()) return emptyList()

        // 每条规则算一个「具体度」= 命中的最长主词长度。取最高分那一档的全部规则：
        // 同分可以并存（「关闭通知权限」既停通知又影响别的 App），低于最高分的丢掉
        // （「清空聊天记录」不该被「清除缓存」沾上）。
        //
        // 比长度，不比字符串：`maxOfOrNull { it.second }` 拿 String 会按**字典序**排，
        // 「清除应用数据」会输给「清除缓存」——看着在同一档，实际按的是拼音/Unicode。
        val scored = activeRules(rules, pkg).mapNotNull { r -> score(r, text)?.let { r to it } }
        val top = scored.maxOfOrNull { it.second.length } ?: return emptyList()

        return scored.asSequence()
            .filter { it.second.length == top }
            .flatMap { (rule, _) -> rule.effects.asSequence().map { Hit(rule.id, it) } }
            .distinctBy { it.effect.what }
            .toList()
    }

    /**
     * 给用户看的一行；没有后果时返回 `null`（不要产生一行空的「还会顺带：」）。
     *
     * 按 [Kind] 排序：先说会坏的，再说会花的，最后说会丢的。顺序不是审美——
     * 「什么不能用了」比「什么钱没了」更影响当下的决定。
     */
    fun note(hits: List<Hit>): String? {
        if (hits.isEmpty()) return null
        val parts = hits.sortedBy { it.effect.kind.ordinal }.map { it.effect.what }
        return "还会顺带：" + parts.joinToString("、")
    }

    /** 某条规则在文本里的具体度（最长命中主词长度）；不成立返回 null。 */
    private fun score(rule: Rule, text: String): String? {
        val main = rule.anyOf.filter { text.contains(it) }.maxByOrNull { it.length } ?: return null
        if (rule.with.isNotEmpty() && rule.with.none { text.contains(it) }) return null
        if (rule.notWith.any { text.contains(it) }) return null
        return main
    }

    /**
     * 归一：小写 + 去掉所有空白。
     *
     * 「卸载 App」「卸载App」「UNINSTALL APP」是同一个动作。只去空白不做别的——
     * 全角转半角看起来顺手，但「（」和「(」在按钮文案里都可能出现，转了反而让
     * 规则词要对两份；不动它，规则里写哪个就认哪个。
     */
    private fun normalize(raw: String): String =
        raw.lowercase().replace(Regex("""\s+"""), "")
}
