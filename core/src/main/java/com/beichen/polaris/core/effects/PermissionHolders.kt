package com.beichen.polaris.core.effects

/**
 * 同一权限的其他持有者（总表 §11.21.4 未做项 ⑤：依赖图的第二个可观察事实）。
 *
 * 后果预演原来对「关闭通知权限」这类动作只会说一句泛泛的
 * 「其他依赖这项权限的 App 一起失效」——**有后果，但没有量**：用户不知道
 * 是另外 1 个还是另外 20 个，也就无法判断这一下有多值得犹豫。
 *
 * 和系统角色（[SystemRole]）一样，这件事不需要推断：每个 App 拿到哪些权限
 * 是系统里写着的（`PackageManager.getPackagesHoldingPermissions` 直接读出来）。
 * 所以这里只做纯函数部分——**从动作文案认出是哪项权限、把查询结果变成一句事实**；
 * 查询本身在 app 层（`PermissionHolderProbe`）。
 *
 * ## 三条口径，每条都对着一种「安静地说错」
 *
 * | 口径 | 写歪了会怎样 |
 * |---|---|
 * | **必须有撤销动词 + 具体权限词** | 只是搜索或查看「通知权限」页面不该报数字；只说「关闭权限」而不知哪项时，猜一个就是假数字 |
 * | **排除北辰自己、去重** | 北辰自己也持有通知/录音权限；把同一个包按两个权限名各算一次，数字会凭空翻倍 |
 * | **查不到 / 0 个就什么都不说** | 拿不到结果时若说「0 个 App 持有」，用户会以为只有这一个——那是假承诺 |
 *
 * 文案只陈述事实（「本机还有 N 个 App 拥有「通知」权限」），不替系统下结论说它们会怎样——
 * 「会不会一起失效」已经由后果规则那句说清，这里只补上用户最缺的那个数。
 *
 * 纯函数、零 Android。
 */
object PermissionHolders {

    /** 能认出的权限类别；[label] 是给用户看的人话，[words] 是动作文案里的说法。 */
    enum class Permission(val label: String, val words: List<String>) {
        NOTIFICATION("通知", listOf("通知", "推送")),
        LOCATION("位置信息", listOf("位置信息", "定位", "位置")),
        CAMERA("相机", listOf("相机", "拍照", "摄像头")),
        MICROPHONE("麦克风", listOf("麦克风", "录音", "话筒")),
        CONTACTS("通讯录", listOf("通讯录", "联系人")),
        PHOTOS("相册", listOf("相册", "照片"))
    }

    /** 撤销类动词。与 `Effects` 的 `revoke_permission` 规则同口径。 */
    private val REVOKE = listOf("关闭", "拒绝", "禁用")

    /**
     * 从动作文案认出「正在撤销哪项权限」；认不出返回 null。
     *
     * 必须同时满足：有撤销动词（「查看通知权限」「通知设置」不算动作）、
     * 有具体权限词（只说「关闭权限」时分不清是哪一项，宁可不报也不猜）。
     * 原文去空白、转小写后再匹配（「关闭 通知 权限」也认）。
     */
    fun permissionOf(action: String): Permission? {
        val text = action.replace(WHITESPACE, "").lowercase()
        if (text.isEmpty()) return null
        if (REVOKE.none { it in text }) return null
        return Permission.values().firstOrNull { p -> p.words.any { it in text } }
    }

    private val WHITESPACE = Regex("\\s+")

    /**
     * 持有这项权限的**其他** App 数。
     *
     * 排除北辰自己（它自己也持有通知/录音等权限，算进去会让用户以为还有别人）；
     * 同一个包可能同时命中多个权限名（例如精确定位与模糊定位），必须去重；
     * 空白、超长、带斜杠这类脏值不计数（来源虽然是系统 API，但解析边界同样按不可信处理）。
     */
    fun countOf(packages: Collection<String>, selfPkg: String): Int {
        val self = selfPkg.trim()
        return packages.asSequence()
            .map { Effects.appOf(it) }
            .filter { it.isNotEmpty() && it != self }
            .distinct()
            .count()
    }

    /**
     * 审批卡上补的那一句；[count] 是 [countOf] 的结果。
     *
     * 0 或负数返回空串（什么都不说），不写「未发现其他持有者」——
     * 查询失败与确实没有都会走到 0，分不清就不能当成一句保证。
     */
    fun note(permission: Permission, count: Int): String =
        if (count <= 0) "" else "本机还有 $count 个 App 拥有「${permission.label}」权限"
}
