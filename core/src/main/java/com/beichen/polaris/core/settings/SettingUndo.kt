package com.beichen.polaris.core.settings

import com.beichen.polaris.core.agent.ApprovalTier

/**
 * 设置类改动的回滚（总表 §11.21.3 未做项 ②）。
 *
 * ## 这一格和「撤文件」不是同一件事
 *
 * 文件撤销的兜底是**备份**：撤不回来时旧版还在磁盘上，最坏也就是「没变」。
 * 设置没有备份——每项只有一个现值，`ConfigStore` 的 setter 直接覆盖。所以这里
 * 不引入备份体系，而是**在写入的那一刻把旧值留在内存里**，给 15 秒窗口。
 *
 * 三条口径，每条都对着一种「不报错、只是把事做反」的坏法：
 *
 * 1. **撤销不能放宽权限**。审批档位从「逐步确认」调到「完全放权」是可以的，但如果
 *    反过来——用户刚收紧到「逐步确认」，撤销把它调回「完全放权」——撤销就成了
 *    绕过档位的一条旁路。所以**目标值比当前更宽松时不给撤销**，并告诉他去哪改。
 * 2. **撤销不覆盖第二次改动**。15 秒内用户又手动改了同一项（或从备份恢复了一次），
 *    此时按撤销写回旧值，会把用户刚做的事悄悄抹掉。窗口记下「改动之后的值」，
 *    按下时先比对；不等就不撤，并说清原因。
 * 3. **撤不回来要说清现状**。写盘失败 / 档案已删时只说「撤销失败」等于没说——
 *    用户要知道现在这一项是什么值。
 *
 * ## 为什么背景图单独一类
 *
 * 别的设置项旧值是**值**，背景的旧值是**指针**（SAF URI）。写回 `#FF8800` 一定成功；
 * 写回 `content://.../1234` 可能指向一个已被删除的照片、或一个权限已被收回的 URI。
 * 不验证就写，用户看到的是「撤销成功」，屏幕上是白板——比不给按钮更坏。
 * 所以这一类在写入之前必须由调用方验「还读得到吗」，读不到就写失败，文案专门说
 * 「原来那张可能已被删除或权限被收回，要换回去请重新选一次」（见 [failure]）。
 *
 * **浓度（alpha）刻意不登记**：连续滑杆每一格都写盘，撤销撤的是上一格（差 1%），
 * 看不见变化却顶掉了真正需要的机会。
 *
 * ## 为什么密钥不在 [SettingId] 里
 *
 * API Key、媒体 Key、GitHub PAT 都不登记。撤销会把旧 Key 写回去，而旧 Key 可能
 * 已经在服务商那边作废——用户看到的是「撤销成功」，下一次请求 401，且这个 401
 * 长得像「中转站挂了」。密钥的正确处置是重填，不是回滚。
 *
 * 纯 Kotlin、零 Android、时间由调用方传入——「15 秒」因此能在 JVM 里被断言。
 */

/** 设置项的类型。决定撤销时能不能判「放宽」，以及气泡文案怎么说。 */
enum class SettingKind {
    /** 布尔开关。 */
    FLAG,

    /** 审批档位（有宽严次序，见 [ApprovalTier.rankOf]）。 */
    TIER,

    /** 指向某个档案（任务模型）。空 id = 跟随主配置。 */
    PROFILE,

    /**
     * 外观类（明暗 / 强调色 / 动态取色）。
     *
     * 与 [FLAG] 分开不是为了判宽严（外观没有宽严），而是为了「写入口」：
     * 这三项不在 `ConfigStore` 里，写回要经注入的外观端口。混进 [FLAG] 会让
     * `applyRaw` 按类型分派时把它们当成普通开关，写进一个根本不存在的配置键。
     */
    LOOK,

    /**
     * 背景图（一个 SAF URI，null = 无背景）。
     *
     * 单列一类，因为它和前面所有项有一处本质不同：**旧值是一个「指针」，不是一个值**。
     * 写回 `#FF8800` 一定成功，写回 `content://.../1234` 却可能指向一个已被删除的文件、
     * 或一个权限已被收回的 URI——写进去不报错，只是背景变成白板。
     * 所以这一类在写入前必须验一次「还读得到吗」，见 [SettingUndo.failure] 的专用文案。
     */
    BACKGROUND
}

/**
 * 参与撤销的设置项。
 *
 * **新增设置项必须在这里显式登记**：漏登记的表现是「改完没有撤销气泡」，
 * 而不是「撤销了错的东西」——两种坏法里选轻的那个。密钥类永不登记，见文件注释。
 */
enum class SettingId(val title: String, val kind: SettingKind) {
    AUTOMATION("自动化总开关", SettingKind.FLAG),
    COMPLETION_NOTIFY("完成提醒", SettingKind.FLAG),
    PLAN_MODE("计划模式", SettingKind.FLAG),
    AUTO_RESUME("自动续跑", SettingKind.FLAG),
    APPROVAL_TIER("审批档位", SettingKind.TIER),
    TASK_PROFILE("任务模型", SettingKind.PROFILE),

    // —— 外观三项（2026-12-13）——
    // 之前「外观类撤销」一直空缺，理由是它在 `AppearanceState` 这个独立单例里，
    // 不在 ConfigStore。可用户不关心存储在哪：在设置页点错了颜色，一样想撤。
    THEME_MODE("明暗模式", SettingKind.LOOK),
    ACCENT("强调色", SettingKind.LOOK),
    DYNAMIC_COLOR("动态取色", SettingKind.LOOK),

    /**
     * 背景图（2026-12-13）。
     *
     * **浓度刻意不登记**：它是一个连续滑杆，用户拖动时每一格都会写盘。若也开窗，
     * 撤销撤的是「上一格」——差 1%，按下去没有任何可见变化，却顶掉了真正需要的
     * 那次撤销机会（「刚换的图不想要了」）。连续调节没有「改错了一个值」这回事，
     * 用户是调到满意为止，不是选了一个再后悔。
     */
    CHAT_BACKGROUND("背景图", SettingKind.BACKGROUND)
}

/** 一项设置的取值。null 不出现——「未设置」由具体类型自己表达（如 [Profile] 的空 id）。 */
sealed interface SettingValue {
    data class Flag(val on: Boolean) : SettingValue

    data class Tier(val tier: String) : SettingValue

    /** 档案 id；空串 = 跟随主配置。 */
    data class Profile(val id: String) : SettingValue

    /**
     * 明暗模式。
     *
     * 存字符串而不是枚举：`ThemeMode` 在 app 模块（Compose 侧），core 不能依赖它。
     * 归一见 [SettingUndo.themeMode]，认不出的值一律当「跟随系统」——与
     * `AppearanceState.load` 的兜底同一口径。
     */
    data class Theme(val mode: String) : SettingValue

    /**
     * 强调色；null = 默认品牌色。
     *
     * 这里破例允许字段为 null（其余类型都用空值表达「未设置」）：外观的「默认色」
     * 本身就是一个**有意义的取值**，而不是「没设过」。用空串表达会让
     * `label`/`describe` 分不清「调回默认色」与「值坏了」。
     */
    data class Accent(val hex: String?) : SettingValue

    /**
     * 背景图；[uri] 为 null = 无背景。
     *
     * 与 [Accent] 一样允许字段为 null：这里的「没有背景」是一个**有意义的取值**
     * （用户主动清除过），而撤销它就是把旧图放回来——恰好是这一项最常被按的按钮。
     */
    data class Background(val uri: String?) : SettingValue
}

/** 一次撤销的判定结果。 */
sealed interface SettingRevert {
    /** 可以撤：[label] 进气泡，[value] 是要写回的值。 */
    data class Allow(val label: String, val value: SettingValue) : SettingRevert

    /**
     * 不提供撤销：[reason] 必须告诉用户「那要怎么办」。
     *
     * 不是「不能撤销」四个字——用户改错了却被告知没有退路，只会更慌。
     */
    data class Refuse(val reason: String) : SettingRevert

    /** 值没变（用户点了当前已选中的那一项）：不开窗，也不提示。 */
    data object Unchanged : SettingRevert
}

object SettingUndo {

    /**
     * 判定这次改动能不能给撤销。
     *
     * 顺序即判据：先排除「没变」，再排除「撤销会放宽权限」，剩下的才放行。
     * 把放宽判定放到后面，一个 `before == after` 的脏输入会先走到档位分支里算出
     * 一个莫名其妙的拒绝理由。
     *
     * @param before 改动前的值
     * @param after 改动后的值（也就是此刻生效的值）
     */
    fun plan(
        id: SettingId,
        before: SettingValue,
        after: SettingValue,
        beforeText: String = ""
    ): SettingRevert {
        if (same(before, after)) return SettingRevert.Unchanged

        if (id.kind == SettingKind.TIER &&
            before is SettingValue.Tier && after is SettingValue.Tier
        ) {
            // 撤销 = 写回 before。before 更宽松 = 撤销会放宽权限。
            if (ApprovalTier.rankOf(before.tier) > ApprovalTier.rankOf(after.tier)) {
                return SettingRevert.Refuse(
                    "这次不提供撤销：撤销会把「${id.title}」从「${ApprovalTier.shortNameOf(after.tier)}」" +
                        "调回「${ApprovalTier.shortNameOf(before.tier)}」，等于借一次撤销放宽权限。" +
                        "要放宽，请到设置里手动改。"
                )
            }
        }
        return SettingRevert.Allow(label(id, before, beforeText), before)
    }

    /** 两个值是不是同一个值（档位先归一，档案 id 去空白，外观先归一）。 */
    fun same(a: SettingValue, b: SettingValue): Boolean = when {
        a is SettingValue.Flag && b is SettingValue.Flag -> a.on == b.on
        a is SettingValue.Tier && b is SettingValue.Tier ->
            ApprovalTier.normalize(a.tier) == ApprovalTier.normalize(b.tier)
        a is SettingValue.Profile && b is SettingValue.Profile -> a.id.trim() == b.id.trim()
        // 大小写与 # 前缀不算改动：用户把 #ffffff 重新粘一遍，不该弹「可撤销」。
        // 认不出的值按「跟随系统 / 默认色」比——与读盘时的兜底一致，
        // 否则一个坏值会被当成一次真实改动，撤销后写回的还是同一个坏值。
        a is SettingValue.Theme && b is SettingValue.Theme ->
            themeMode(a.mode) == themeMode(b.mode)
        a is SettingValue.Accent && b is SettingValue.Accent ->
            accentHex(a.hex) == accentHex(b.hex)
        // 空串与 null 是同一个状态（ConfigStore 写入时 `isNullOrBlank` 走 remove）。
        // 不归一的话，用户清两次背景会被当成一次「真实改动」并弹一个没意义的撤销。
        a is SettingValue.Background && b is SettingValue.Background ->
            bgUri(a.uri) == bgUri(b.uri)
        else -> false
    }

    /** 背景 URI 的规范形态：去空白，空串 = 无背景。 */
    fun bgUri(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 明暗模式的规范值：只认 SYSTEM / LIGHT / DARK，其余（含空串、大小写混写）→ SYSTEM。
     *
     * 兜底到「跟随系统」而不是「原样保留」：这个值最终交给 `ThemeMode.valueOf`，
     * 一个认不出的字符串在那里会抛异常——外观设置崩掉比外观回默认严重得多。
     */
    fun themeMode(raw: String?): String {
        val s = raw?.trim()?.uppercase().orEmpty()
        return when (s) {
            "LIGHT", "DARK" -> s
            else -> "SYSTEM"
        }
    }

    /**
     * 强调色的规范值：`#RRGGBB`（大写）；非法 / 空 → null（= 默认色）。
     *
     * 只认 6 位：`AppearanceState` 写入时已经把 8 位 ARGB 压成 6 位再存，
     * 这里若接受 8 位，撤销就会写回一个与现状永不相同的值（`same` 永远 false），
     * 表现为「撤销点了没反应」。
     */
    fun accentHex(raw: String?): String? {
        val s = raw?.trim()?.removePrefix("#")?.uppercase().orEmpty()
        if (s.length != 6 || s.any { it !in "0123456789ABCDEF" }) return null
        return "#$s"
    }

    /**
     * 气泡文案：「把「审批档位」调回「智能审核」」。
     *
     * 说的是**要恢复成什么**，不是「撤销上次操作」——后者在设置页太含糊：
     * 用户刚在同一页点过好几个开关，得一眼看出这一条撤的是哪一项。
     *
     * @param beforeText 档案类才有用：core 不知道档案叫什么，由调用方把名字传进来；
     *   传空时退回「之前那套」（含糊，但比露出一个 UUID 好）。
     */
    fun label(id: SettingId, before: SettingValue, beforeText: String = ""): String = when (before) {
        is SettingValue.Flag -> (if (before.on) "打开" else "关闭") + "「${id.title}」"
        is SettingValue.Tier -> "把「${id.title}」调回「${ApprovalTier.shortNameOf(before.tier)}」"
        is SettingValue.Profile -> {
            val name = beforeText.trim()
            if (name.isEmpty()) "把「${id.title}」调回之前那套"
            else "把「${id.title}」调回「$name」"
        }
        // 外观说「调回什么」，不说「撤销」——设置页上用户刚连点了几下，
        // 得一眼看出这一条撤的是哪一项、回到哪个值。
        is SettingValue.Theme -> "把「${id.title}」调回「${themeName(before.mode)}」"
        is SettingValue.Accent -> {
            val hex = accentHex(before.hex)
            if (hex == null) "把「${id.title}」调回默认色" else "把「${id.title}」调回 $hex"
        }
        // 背景的两种「撤销」方向完全不同：撤「清除」是**放回一张图**，撤「换图」
        // 才是把旧图找回来。都写成「撤销背景图」，用户按下去才知道会发生什么。
        is SettingValue.Background ->
            if (bgUri(before.uri) == null) "清除背景图" else "把背景图调回原来那张"
    }

    /** 明暗模式的中文名（气泡与失败文案用）。 */
    fun themeName(mode: String?): String = when (themeMode(mode)) {
        "LIGHT" -> "浅色"
        "DARK" -> "深色"
        else -> "跟随系统"
    }

    /**
     * 撤销成功后的那句提示。
     *
     * 不能一律「已恢复：${label}」——背景的 label 是「把背景图调回原来那张」，
     * 拼出来是「已恢复：把背景图调回原来那张」，像在说「恢复了『调回』这个动作」。
     * 背景按**结果**说（换回 / 清除），其余项按「哪一项回到什么值」说。
     *
     * @param value 撤销之后生效的值（null = 调用方拿不到，退回通用句式）
     */
    fun undoneText(label: String, value: SettingValue?): String = when (value) {
        is SettingValue.Background ->
            if (bgUri(value.uri) == null) "背景已清除" else "背景已换回"
        else -> "已恢复：$label"
    }

    /**
     * 撤销没成功时的一句话。
     *
     * 必须回答「现在是什么值」，不能只说「撤销失败」——那句话用户还得自己去设置页翻。
     */
    fun failure(id: SettingId, nowText: String): String = when (id.kind) {
        // 背景的失败几乎只有一种：旧图读不到了（文件被删 / 权限被收回 / SD 卡拔了）。
        // 这时不能只说「没撤回来」——用户要的是「那我现在怎么办」，答案是重选一张。
        // 也不能把旧 URI 硬写回去充数：背景会变成白板，而用户以为撤回来了。
        SettingKind.BACKGROUND ->
            "没撤回来：背景仍是现在这张。原来那张图可能已被删除或访问权限被收回，" +
                "要换回去请重新选一次"
        else ->
            "没撤回来：「${id.title}」现在仍是${nowText.trim().ifEmpty { "改过之后的值" }}"
    }

    /**
     * 撤销之前这一项又被改过：不覆盖，并说清楚。
     *
     * 这是本模块最容易漏的一条：窗口还开着、按钮还在，按下去却把用户 5 秒前
     * 手动作的第二次修改顶掉——不报错，用户只会觉得「设置自己变回去了」。
     */
    fun stale(id: SettingId): String =
        "没撤回来：「${id.title}」在撤销之前又被改过，这次不覆盖它"

    /** 连现值都读不出来：不写（写下去就是在不知道现状的前提下覆盖）。 */
    fun unreadable(id: SettingId): String =
        "没撤回来：读不到「${id.title}」的当前值，请到设置里确认"
}

/**
 * 设置撤销的窗口。同一时刻只有一个（与文件撤销同一纪律：按撤销必须撤最近那件事）。
 *
 * 不复用 `UndoWindow`：它的 `offer` 契约是**备份 id**，「没副本不给按钮」那条判据
 * 靠 id 是否为空来守。设置没有备份，硬塞一个伪 id 会让那条判据失效（任何非空串
 * 都能开窗）。这里换成携带 [SettingValue] 的窗口，判据仍然是「有没有真的旧值」。
 *
 * @param spanMs 窗口时长，默认 15 秒（与文件撤销一致，用户不用记两套时间）。
 */
class SettingUndoBook(private val spanMs: Long = DEFAULT_SPAN_MS) {

    init {
        require(spanMs > 0L) { "设置撤销窗口必须为正数毫秒，收到 $spanMs" }
    }

    /**
     * 一个开着的窗口。
     *
     * @param after 改动**之后**的值。按下撤销时先比对现值：不相等说明这一项
     *   在 15 秒内又被改过，此时不能写回 [value]（见 [SettingUndo.stale]）。
     */
    data class Offer(
        val id: SettingId,
        val label: String,
        val value: SettingValue,
        val after: SettingValue,
        val openedAtMs: Long,
        val expiresAtMs: Long
    ) {
        /** 剩余毫秒；已过期返回 0（不返回负数，免得界面显示「-3 秒」）。 */
        fun remainingMs(nowMs: Long): Long = (expiresAtMs - nowMs).coerceAtLeast(0L)
    }

    /** 按一次「撤销」的结果。调用方必须逐档处理，不许只判成功与否。 */
    sealed interface Take {
        data class Undone(val label: String) : Take

        /** 窗口已关（超时 / 被新改动顶掉 / 已经撤过）——按「已经接受」处理。 */
        data object TooLate : Take

        /** 当前根本没有窗口。 */
        data object Nothing : Take

        /** 按了但没成：[reason] 是给用户看的一句话。 */
        data class Failed(val reason: String) : Take
    }

    private var current: Offer? = null
    private var closed = false

    /**
     * 开一个新窗口（旧窗口一律作废）。
     *
     * 注意与文件撤销的一处**刻意不同**：那里「不认识的工具不动现有窗口」，
     * 因为 `ui_tap` 与「刚写了文件」无关；这里是同一页的另一项设置，
     * 用户会以为撤销撤的是刚动的那一项。所以任何一次设置改动都先顶掉旧窗口——
     * 宁可少给一次撤销机会，也不让用户撤错对象。
     */
    fun offer(id: SettingId, label: String, before: SettingValue, after: SettingValue, nowMs: Long): Offer {
        val text = label.trim()
        val o = Offer(
            id = id,
            // 文案为空时用通用说法兜底：空字符串会让气泡显示成「· 12 秒内可撤」。
            label = text.ifEmpty { "恢复「${id.title}」" },
            value = before,
            after = after,
            openedAtMs = nowMs,
            expiresAtMs = nowMs + spanMs
        )
        current = o
        closed = false
        return o
    }

    /** 关掉当前窗口（不放气泡：不可撤销的改动走这里，免得旧按钮留在屏幕上）。 */
    fun close() {
        if (current != null) {
            current = null
            closed = true
        }
    }

    /** 当前还活着的窗口（顺带推进时钟）；没有则 null。 */
    fun peek(nowMs: Long): Offer? {
        val o = current ?: return null
        // `>=`：正好第 15.000 秒时窗口已经结束（与 `UndoWindow.tick` 同一口径）。
        if (nowMs >= o.expiresAtMs) {
            current = null
            closed = true
            return null
        }
        return o
    }

    /**
     * 用户按下「撤销」。
     *
     * @param read 读某一项此刻的值（用于发现「15 秒内又被改过」）
     * @param apply 真正写回旧值；返回 true 才算撤回来了（不是「调过了」）
     */
    fun take(
        nowMs: Long,
        read: (SettingId) -> SettingValue,
        apply: (SettingId, SettingValue) -> Boolean
    ): Take {
        val o = peek(nowMs) ?: return if (closed) Take.TooLate else Take.Nothing

        // 先比对现值：不相等就不写。否则会把用户刚手动作的第二次修改顶掉。
        val now = runCatching { read(o.id) }.getOrNull()
            ?: run {
                // 读不出来就别写：在不知道现值的前提下覆盖，正是「悄悄抹掉用户刚做的事」。
                close()
                return Take.Failed(SettingUndo.unreadable(o.id))
            }
        if (!SettingUndo.same(now, o.after)) {
            close()
            return Take.Failed(SettingUndo.stale(o.id))
        }

        // 写盘失败 / 抛异常都必须落到 Failed：异常逃出去会变成一次崩溃，
        // 而用户看到的是气泡消失——比明说「没撤回来」更糟。
        val ok = runCatching { apply(o.id, o.value) }.getOrDefault(false)
        close()
        return if (ok) {
            Take.Undone(o.label)
        } else {
            Take.Failed(SettingUndo.failure(o.id, describe(now)))
        }
    }

    /** 用户点「不用」= 接受，之后不可再撤。 */
    fun dismiss() {
        close()
    }

    /** 清空（页面销毁 / 换账号）。 */
    fun reset() {
        current = null
        closed = false
    }

    /**
     * 值的一句话描述（失败文案用）。
     *
     * 只说得出「开 / 关」与档位名；档案只给「另一套模型」——core 不知道档案叫什么，
     * 而露出一个 UUID 比含糊更糟。
     */
    fun describe(v: SettingValue): String = when (v) {
        is SettingValue.Flag -> if (v.on) "开" else "关"
        is SettingValue.Tier -> ApprovalTier.shortNameOf(v.tier)
        is SettingValue.Profile -> if (v.id.isBlank()) "跟随主配置" else "另一套模型"
        // 失败文案是「现在仍是 X」。外观必须说得出「仍在 #FF8800」或「仍是默认色」，
        // 否则用户还得自己回外观页看一眼。
        is SettingValue.Theme -> SettingUndo.themeName(v.mode)
        is SettingValue.Accent -> SettingUndo.accentHex(v.hex) ?: "默认色"
        is SettingValue.Background ->
            if (SettingUndo.bgUri(v.uri) == null) "无背景" else "原来那张图"
    }

    companion object {
        /** 与文件撤销同一个窗口：15 秒。用户不该在两个页面记两套时间。 */
        const val DEFAULT_SPAN_MS: Long = 15_000L
    }
}
