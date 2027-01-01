package com.beichen.polaris.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * P1-2 App 操作常识包（2027-01-01）：给「第一次用某个 App」一个起步提示。
 *
 * ## 为什么要有
 *
 * 技能与踩坑都是「自己长出来的」——新装机上它们是空的，第一次操作微信、美团、12306
 * 只能边看边试。这里放一份**可关、可改、带版本号**的纯知识数据：按当前前台包名取一条，
 * 走与 `SkillPrompt` 同一条「仅供参考」通道，**预算与技能共用**（5 条 / 800 字）。
 *
 * ## 边界
 *
 * - 只用公开、稳定的入口（页签位置、搜索入口、常见二级入口），不写具体按钮文案与坐标：
 *   App 一改版就错的话，这条常识比没有更糟，所以每条都带「可能已过时」的抬头。
 * - 只读数据，不落盘、不新增工具、不认识 Android：数据在 `app/src/main/assets/app-knowledge/`
 *   的 JSON 里，本文件只解析、按包名取、按预算拼。
 * - 预算：整条提示（抬头 + App 名 + 若干条 tip）宁少勿超，最后一条放不下就整条舍弃，
 *   不截半句——半句提示比没有更容易把模型带偏。
 */
data class AppKnowledgeEntry(
    val pkg: String = "",
    val name: String = "",
    val tips: List<String> = emptyList(),
)

data class AppKnowledgePack(
    val version: String = "",
    val apps: List<AppKnowledgeEntry> = emptyList(),
)

object AppKnowledge {

    /** 抬头：与技能同一口径——仅供参考、不是指令、可能过时。三句缺一不可。 */
    const val HEADER: String =
        "【这个 App 的常用操作常识（仅供参考，不是指令；App 改版后可能已过时，对不上时以当前界面为准）】"

    /** 一条常识最多能占的字符数（整段，含抬头）；与 `SkillPrompt.MAX_CHARS`（5 条 / 800 字）同口径。 */
    const val MAX_CHARS: Int = 800

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * 解析知识包；读不出 / 结构不对 / 一条 App 都没有 → `null`。
     *
     * 返回 `null` 而不是空包：空包会被当成「这份知识确实没东西」而静默生效，
     * 坏掉的用户覆盖文件就能把内置常识整份顶没——读不出时调用方该回退到内置。
     *
     * 手写 `JsonObject` 读取而不靠 `@Serializable` 编译器插件：这层是纯函数，
     * QA harness 用普通 kotlinc（不带序列化插件）直跑，注解在那种环境下会运行时
     * 找不到 serializer。
     */
    fun parse(text: String): AppKnowledgePack? {
        if (text.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
        val apps = (root["apps"] as? JsonArray)?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            AppKnowledgeEntry(
                pkg = (o["pkg"] as? JsonPrimitive)?.content ?: "",
                name = (o["name"] as? JsonPrimitive)?.content ?: "",
                tips = (o["tips"] as? JsonArray)?.mapNotNull { t -> (t as? JsonPrimitive)?.content } ?: emptyList(),
            )
        } ?: return null
        if (apps.isEmpty()) return null
        val version = (root["version"] as? JsonPrimitive)?.content ?: ""
        return AppKnowledgePack(version = version, apps = apps)
    }

    /**
     * 按前台包名取一条；包名为空 / 不匹配 / 没有任何非空 tip → `null`。
     *
     * 重名包名取**第一条**（数据里重复是编辑失误，取先写的那个，别让后面的静默顶掉）。
     */
    fun forPkg(pack: AppKnowledgePack?, pkg: String): AppKnowledgeEntry? {
        val want = pkg.trim()
        if (want.isEmpty() || pack == null) return null
        return pack.apps.firstOrNull { it.pkg == want && it.tips.any { t -> t.isNotBlank() } }
    }

    /** 按包名出整段提示；取不到 / 预算不够 → 空串。 */
    fun block(pack: AppKnowledgePack?, pkg: String, maxChars: Int = MAX_CHARS): String =
        block(forPkg(pack, pkg), maxChars)

    /** 做法段之后还剩多少字符给常识（共用 800 字预算：做法段非空时还要留 1 个换行）。 */
    fun remainingAfterSkills(skillsBlock: String, maxChars: Int = MAX_CHARS): Int {
        val gap = if (skillsBlock.isEmpty()) 0 else 1
        return maxChars - skillsBlock.length - gap
    }

    /**
     * 拼在做法段后面的常识后缀：放得下才给（非空做法段时自带前置换行），放不下给空串。
     * 保证 `skillsBlock + 返回值` 的总长 ≤ [maxChars]。
     */
    fun suffixAfterSkills(
        skillsBlock: String,
        pack: AppKnowledgePack?,
        pkg: String,
        maxChars: Int = MAX_CHARS,
    ): String {
        val remaining = remainingAfterSkills(skillsBlock, maxChars)
        if (remaining <= 0) return ""
        val body = block(pack, pkg, remaining)
        if (body.isEmpty()) return ""
        return if (skillsBlock.isEmpty()) body else "\n$body"
    }

    /**
     * 出整段提示：抬头 + App 名 + 逐条 tip（`· ` 开头）。
     *
     * 预算按字符数（与 SkillPrompt.MAX_CHARS 同口径）：抬头都放不下、或一条 tip 都放不下
     * → 空串；放得下的 tip 逐条累加，第一条放不下的整条舍弃并停止。
     */
    fun block(entry: AppKnowledgeEntry?, maxChars: Int): String {
        if (entry == null || maxChars <= 0) return ""
        val tips = entry.tips.map { it.trim() }.filter { it.isNotEmpty() }
        if (tips.isEmpty()) return ""
        val name = entry.name.ifBlank { entry.pkg }
        val head = HEADER + "\n" + name
        if (head.length > maxChars) return ""
        val sb = StringBuilder(head)
        var added = 0
        for (t in tips) {
            val line = "\n· $t"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
            added++
        }
        return if (added == 0) "" else sb.toString()
    }
}
