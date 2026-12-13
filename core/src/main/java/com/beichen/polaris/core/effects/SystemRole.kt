package com.beichen.polaris.core.effects

/**
 * 「这个应用还占着什么系统角色」（总表 §11.21.4 未做项 ①：依赖图的观察积累）。
 *
 * ## 为什么这条能自动积累，别的依赖不行
 *
 * 依赖图的原始设想是「人工表 + 观察积累」。但绝大多数连带影响**观测不到**：
 * 卸载 A 之后 B 要重新登录，那要等用户下次打开 B，中间隔着几天。
 *
 * 有一类例外：**系统角色**。默认输入法、默认桌面、正在跑的无障碍服务，都是
 * 系统里明明白白写着的一行配置，`settings get` / `cmd package resolve-activity`
 * 就能读出来。它不是推断，是**查询**——同输入同输出，可以钉判据。
 *
 * 而它恰好是后果最重的一类：
 *
 * | 角色 | 卸载之后 |
 * |---|---|
 * | 默认输入法 | 可能**打不出字**——连搜索框都填不了，用户只能进系统设置救 |
 * | 默认桌面 | 桌面可能**空白**，连应用列表都进不去 |
 * | 无障碍服务 | 正在跑的自动化/读屏直接断掉 |
 *
 * 这三件事用户和模型都不会想到。模型看到「卸载搜狗输入法」只会想到「少一个 App」。
 *
 * ## 两条口径
 *
 * 1. **包名完整相等，不用前缀**。`com.foo` 与 `com.foobar` 是两个应用；
 *    前缀匹配会让卸 `com.foo` 时弹出「它是默认桌面」——而那个桌面是 `com.foobar`。
 *    这是最容易写、也最难在真机上发现的那种错。
 * 2. **查不到 ≠ 没有**。查询失败（调试通道没开、命令超时）返回空集合，
 *    调用方据此**不加任何提示**，而不是加一句「未发现风险」。
 *    后者是假承诺：用户会以为查过了。
 *
 * 纯函数、零 Android。查询本身在 app 层（[SystemRoleProbe]），这里只管**读输出**。
 */
object SystemRole {

    /** 目标包可能占的系统角色。 */
    enum class Role {
        /** 当前默认输入法。 */
        INPUT_METHOD,

        /** 当前默认桌面（Home）。 */
        HOME,

        /** 正在启用的无障碍服务之一。 */
        SCREEN_READER
    }

    /**
     * `settings get secure default_input_method` 的输出里那个包名。
     *
     * 典型输出：`com.baidu.input/.ImeService`；未设置时是字面量 `null` 或空串。
     * 少数 ROM 只给包名不带组件（`com.baidu.input`），也认。
     */
    fun inputMethodOf(output: String): String = componentPackage(output)

    /**
     * `cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME`
     * 的输出里那个包名。
     *
     * 典型输出是两行：`priority=0 …` 与 `com.miui.home/.launcher.Launcher`。
     * 没有默认桌面时是 `No activity found`。取**第一个像组件的行**：
     * 多用户/多 resolver 时会列出多个，系统实际用的是第一个。
     */
    fun homeOf(output: String): String =
        output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.contains('/') && it.substringBefore('/').isPackageName() }
            ?.substringBefore('/')
            .orEmpty()

    /**
     * `settings get secure enabled_accessibility_services` 里的全部包名。
     *
     * 典型输出：`com.foo/.Svc:com.bar/.Svc`；未启用时是 `null`。
     * 用冒号分隔**组件**，不是包——同一个包可以有多个服务。
     */
    fun accessibilityOf(output: String): List<String> {
        val raw = output.trim()
        if (raw.isEmpty() || raw == "null") return emptyList()
        return raw.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { it.substringBefore('/') }
            .filter { it.isPackageName() }
            .distinct()
    }

    /**
     * 目标包占了哪些角色。
     *
     * 三个输入都是**各自命令的原始输出**，解析在这里一次做完：
     * 调用方只负责跑命令，不负责切字符串——切法只有一处，改口径只改这里。
     */
    fun rolesOf(
        pkg: String,
        inputMethod: String,
        home: String,
        accessibility: String
    ): Set<Role> {
        val target = pkg.trim()
        if (!target.isPackageName()) return emptySet()
        val roles = LinkedHashSet<Role>(3)
        if (inputMethodOf(inputMethod) == target) roles.add(Role.INPUT_METHOD)
        if (homeOf(home) == target) roles.add(Role.HOME)
        if (target in accessibilityOf(accessibility)) roles.add(Role.SCREEN_READER)
        return roles
    }

    /**
     * 审批卡开头那一行。没有角色时返回**空串**。
     *
     * 注意这里**分不出**「查了，它不是」与「没查成」——两者都得到空集合。
     * 这是有意的：空串 = 什么都不说，不是「说一句没事」。查不到不该冒充查过了，
     * 而「未能确认」对用户没有可操作的下一步（卸载前系统自己还会弹一次确认框）。
     * 调用方拿到空串就不动预览，与上一版逐字相同。
     */
    fun warning(pkg: String, roles: Set<Role>, label: String = ""): String {
        if (roles.isEmpty()) return ""
        val who = label.trim()
        val name = if (who.isEmpty()) pkg.trim() else "「$who」"
        val lines = roles.map { role ->
            when (role) {
                // 「可能」不是客气：单 Activity 的 ROM 上换输入法也可能自动回退，
                // 但用户不知道该去哪救，所以要给出下一步。
                Role.INPUT_METHOD -> "${name}是你当前的默认输入法，卸载后可能无法输入文字（需先装好另一个输入法）"
                Role.HOME -> "${name}是你当前的桌面，卸载后桌面可能空白（需先装好另一个桌面）"
                Role.SCREEN_READER -> "${name}正在提供无障碍服务，卸载后依赖它的自动化与读屏会失效"
            }
        }
        return "⚠ " + lines.joinToString("；")
    }

    /** 组件串（`pkg/cls`）或裸包名 → 包名；`null` / 空串 / 脏值 → 空串。 */
    private fun componentPackage(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty() || s == "null") return ""
        val head = s.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        val pkg = head.substringBefore('/')
        return if (pkg.isPackageName()) pkg else ""
    }

    /**
     * 是不是一个能用来比较的包名。
     *
     * 比 `AppManageLogic.validatePackageName` 更宽松（允许单段、允许数字开头）：
     * 这里只做**比较前的卫生检查**，不是用户输入校验；拦太严会让一个真实存在的
     * 单段包名（个别系统组件）永远匹配不上，而它的后果是灾难级的。
     */
    private fun String.isPackageName(): Boolean =
        isNotEmpty() && length <= 200 && matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*"))
}
