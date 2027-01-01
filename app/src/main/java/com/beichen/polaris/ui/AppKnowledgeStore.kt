package com.beichen.polaris.ui

import android.content.Context
import com.beichen.polaris.core.agent.AppKnowledge
import com.beichen.polaris.core.agent.AppKnowledgePack
import com.beichen.polaris.core.agent.SkillPrompt

/**
 * P1-2 App 常识包的落盘与加载（app 侧薄壳）。
 *
 * 数据本体在 `assets/app-knowledge/zh-cn.json`（不在 core 里硬编码）；这里只做三件事：
 * 1. 读内置包，读不到就当没有（不崩、不进提示）；
 * 2. 用户的「可改」覆盖（`override`）与「可关」开关（默认开），都放 SharedPreferences；
 * 3. 按当前前台包名 + 剩余预算出提示段——与 [SkillPrompt] 共用 [SkillPrompt.MAX_CHARS]，
 *    技能先占，常识吃剩下的（整条放不下就整条不写）。
 *
 * 每次读盘走同一个进程内缓存：`override` 变了就丢缓存，下一次调用重读。所有方法都能
 * 在读屏/发请求的热路径上被调，不做额外文件 IO（asset 只在第一次读一次）。
 */
internal object AppKnowledgeStore {

    private const val ASSET = "app-knowledge/zh-cn.json"
    private const val PREFS = "app_knowledge"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_OVERRIDE = "override"

    @Volatile
    private var bundledTextCache: String? = null

    @Volatile
    private var overrideTextCache: String? = null

    @Volatile
    private var overrideLoaded = false

    @Volatile
    private var packCache: AppKnowledgePack? = null

    @Volatile
    private var packKey: String? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 开关：默认开；用户关掉后不进提示（数据与覆盖都保留）。 */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    /** 内置包原文（读不到返回空串；缓存一次）。 */
    fun bundledText(context: Context): String {
        bundledTextCache?.let { return it }
        val text = runCatching {
            context.applicationContext.assets.open(ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
        bundledTextCache = text
        return text
    }

    /** 用户改过的包原文；没改过 → null。 */
    fun overrideText(context: Context): String? {
        syncOverride(context)
        return overrideTextCache?.takeIf { it.isNotBlank() }
    }

    /**
     * 保存用户改过的包；`null` = 恢复内置。
     *
     * 读不出 / 解析失败 / 零个 App → 返回 false 且**不动**现有内容（不能把坏 JSON 存进去
     * 让下次静默退回内置，用户会以为自己改成功了）。
     */
    fun setOverride(context: Context, text: String?): Boolean {
        val editor = prefs(context).edit()
        if (text == null) {
            editor.remove(KEY_OVERRIDE)
        } else {
            val t = text.trim()
            if (t.isEmpty() || AppKnowledge.parse(t) == null) return false
            editor.putString(KEY_OVERRIDE, t)
        }
        editor.apply()
        synchronized(this) {
            overrideLoaded = false
            overrideTextCache = null
            packCache = null
            packKey = null
        }
        return true
    }

    private fun syncOverride(context: Context) {
        if (overrideLoaded) return
        synchronized(this) {
            if (overrideLoaded) return
            overrideTextCache = prefs(context).getString(KEY_OVERRIDE, null)
            overrideLoaded = true
        }
    }

    /** 当前生效的包（覆盖优先，读不出回落内置，再读不出 null）。 */
    fun pack(context: Context): AppKnowledgePack? {
        val text = overrideText(context)?.takeIf { AppKnowledge.parse(it) != null }
            ?: bundledText(context).takeIf { it.isNotBlank() }
            ?: return null
        synchronized(this) {
            if (packKey != text) {
                packCache = AppKnowledge.parse(text)
                packKey = text
            }
            return packCache
        }
    }

    fun version(context: Context): String =
        pack(context)?.version?.takeIf { it.isNotBlank() } ?: "未知"

    fun appCount(context: Context): Int = pack(context)?.apps?.size ?: 0

    /**
     * 与做法共用 [SkillPrompt.MAX_CHARS] 的预算：做法段先占，常识段吃剩下的。
     *
     * 返回的是「可直接拼在做法段后面」的字符串：做法段非空时自带一个换行分隔；
     * 做法段为空且常识可用时返回常识段本身。总长（做法 + 换行 + 常识）≤ [maxChars]。
     */
    fun afterSkills(
        context: Context,
        skillsBlock: String,
        pkg: String,
        maxChars: Int = SkillPrompt.MAX_CHARS,
    ): String {
        if (!isEnabled(context)) return ""
        if (pkg.isBlank() || pkg == context.packageName) return ""
        return AppKnowledge.suffixAfterSkills(skillsBlock, pack(context), pkg, maxChars)
    }

    /** 退出的测试钩：清空进程内缓存（单测/热重载用）。 */
    internal fun resetCacheForTest() {
        bundledTextCache = null
        overrideLoaded = false
        overrideTextCache = null
        packCache = null
        packKey = null
    }
}
