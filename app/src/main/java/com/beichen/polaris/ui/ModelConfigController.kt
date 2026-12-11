package com.beichen.polaris.ui

import com.beichen.polaris.core.ConfigSanitizer
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.LLMConfig
import com.beichen.polaris.skill.ModelConfig
import com.beichen.polaris.core.ModelProfile
import com.beichen.polaris.core.llm.ProviderCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/**
 * 模型配置族：档案表、当前生效配置、以及「按当前配置造客户端」。
 *
 * ## 为什么单独一层
 * 这三件事是同一个事实的三个面：**当前走哪家、哪把 Key、哪个模型**。
 * 以前它们散在 `ChatViewModel` 里，每个消费者各读各的：
 * 主循环读 `_config`、任务模型读 `_profiles`、401 气泡读 `_config` 的端点、
 * 重试档位读 `_config.providerId`。改一个「切档案」动作要同时改四处，
 * 漏一处就会出现「界面切了、请求没切」——这种问题不报错，只是账单上多一家。
 *
 * 现在唯一 owner 是这里，`ChatViewModel` 只做转发。
 *
 * ## 零 Android
 * 持久化（读/存档案）与客户端工厂都从构造注入，日志也注入——
 * 因此这层可以在 JVM 里用假存储、假工厂跑完整的档案增删改语义，
 * 不需要 Robolectric（`ModelConfigControllerTest`）。
 *
 * ## 线程模型
 * 所有方法都在主线程调用（Compose 事件、启动段）；阅读方（主循环每轮取 client）
 * 也在同一线程或已通过 StateFlow 拿快照。`lastSignature` 只在这里读写，无需同步。
 */
internal class ModelConfigController(
    private val loadProfiles: () -> List<ModelProfile>,
    private val loadActiveId: () -> String?,
    private val saveProfiles: (List<ModelProfile>, String) -> Unit,
    /** 造客户端：`(providerId, config)`。真实实现走 ProviderManager，测试可用假工厂。 */
    private val provider: (String, LLMConfig) -> LLMClient,
    /** 每次取主客户端前调用（刷新备用 Key 池，增删/换档案即时生效）。 */
    private val beforeBuild: () -> Unit = {},
    /** 任务模型用的档案 id（设置页指定；空 = 跟随主配置）。 */
    private val taskProfileId: () -> String = { "" },
    private val log: (String) -> Unit = {},
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    // _profiles = 全部档案，_activeProfileId = 当前生效档案；config 同名同型保留
    // （= active profile 的 config），现有消费者（对话页 / 401 气泡 / 测试连接）零改动
    private val _profiles = MutableStateFlow(loadProfiles())
    private val _activeProfileId = MutableStateFlow(loadActiveId().orEmpty())

    /**
     * 取出当前生效配置；顺带做两道兜底（profiles 为空 / activeId 失效），
     * 保证 [config] 永远有值——老消费者零改动。
     */
    private fun ensureActiveConfig(): ModelConfig {
        if (_profiles.value.isEmpty()) {
            // 极端：profiles_json 损坏成空数组——建默认配置落盘，App 继续可用
            val id = newId()
            val profile = ModelProfile(id, "默认配置", ModelConfig())
            _profiles.value = listOf(profile)
            _activeProfileId.value = id
            saveProfiles(_profiles.value, id)
            return profile.config
        }
        val active = _profiles.value.firstOrNull { it.id == _activeProfileId.value }
            ?: _profiles.value.first()
        // activeId 指向不存在的档案（数据漂移）：回退第一个并纠正内存态
        if (active.id != _activeProfileId.value) _activeProfileId.value = active.id
        return active.config
    }

    /** 当前模型配置（已落盘，UI 直接消费）；= 当前生效 profile 的 config。 */
    private val _config = MutableStateFlow(ensureActiveConfig())
    val config: StateFlow<ModelConfig> = _config.asStateFlow()

    /** 全部模型配置档案（配置页切换条消费）。 */
    val profiles: StateFlow<List<ModelProfile>> = _profiles.asStateFlow()

    /** 当前生效档案 id（配置页高亮 + 编辑器语义锚点）。 */
    val activeProfileId: StateFlow<String> = _activeProfileId.asStateFlow()

    /**
     * 更新模型配置：改的是「当前生效档案」的 config。
     * 先过 [ConfigSanitizer] 清洗（剔除不可见字符/规范化 URL），再落盘 + 更新内存状态流，
     * 保证「保存即生效、重启不丢失」。
     */
    fun update(cfg: ModelConfig) {
        val clean = ConfigSanitizer.sanitized(cfg)
        val id = _activeProfileId.value
        val updated = _profiles.value.map { if (it.id == id) it.copy(config = clean) else it }
        _profiles.value = updated
        _config.value = clean
        // saveProfiles 内部同步镜像旧四键（媒体 Key 回退链不断，见 ConfigStore）
        saveProfiles(updated, id)
    }

    /**
     * 新增一个配置档案（配置页切换条「＋」→「新建模型配置」对话框确认后调用）。
     * 空白起步、字段自填、对标参照 App：API Key / Base URL / 模型名三个文本字段全部置空，
     * 由用户从头填写，不再继承复制当前生效配置的值；providerId 固定为中性默认
     * （它是下拉选择器而非「已填数据」，配置页的智能预填与默认值提示会引导用户补全）。
     * 命名并立即切换过去（编辑器同步显示空白配置）。
     *
     * @param name 用户在对话框里起的档案名；null / 空白回退自动命名「配置 N」
     *   （用户清空输入框时也走这条——绝不创建空白名档案）。
     * @return 新档案 id。
     */
    fun add(name: String?): String {
        // hotfix36：新建档案**不再继承当前供应商**——真机反馈「我创建新模型的时候，
        // 他自动变成那个 deepseek 了」（当时正在用 DeepSeek，新建档案就沿用了它，
        // 用户以为被锁死在 DeepSeek）。新建的语义是「从零配一家」，
        // 中性默认 = OpenAI 兼容（占市面绝大多数，自建/中转也走它），
        // 用户在「供应商」区点一下即可换成任意一家（含 30+ 家预设目录）。
        val blank = ModelConfig(
            baseUrl = "",
            apiKey = "",
            model = "",
            providerId = ProviderCatalog.STYLE_OPENAI
        )
        val id = newId()
        val trimmed = name?.trim()
        val profile = ModelProfile(
            id,
            if (trimmed.isNullOrBlank()) "配置 ${_profiles.value.size + 1}" else trimmed,
            blank
        )
        val updated = _profiles.value + profile
        _profiles.value = updated
        _activeProfileId.value = id
        _config.value = blank
        saveProfiles(updated, id)
        return id
    }

    /**
     * 切换生效档案（配置页切换条点击）。
     * 运行中切换对下一轮请求生效——主循环的 llmProvider lambda 每轮读 [config]。
     */
    fun switch(id: String) {
        val target = _profiles.value.firstOrNull { it.id == id } ?: return
        _activeProfileId.value = id
        _config.value = target.config
        saveProfiles(_profiles.value, id)
    }

    /** 重命名档案（空名忽略，防用户清空文本框后按确定）。 */
    fun rename(id: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return
        val updated = _profiles.value.map { if (it.id == id) it.copy(name = trimmed) else it }
        _profiles.value = updated
        saveProfiles(updated, _activeProfileId.value)
    }

    /**
     * 删除档案；只剩 1 个时拒绝（至少保留一个，否则当前生效配置无处安放）。
     * 删的是当前生效档案则切换到剩下第一个。
     */
    fun delete(id: String) {
        if (_profiles.value.size <= 1) return
        val updated = _profiles.value.filter { it.id != id }
        var activeId = _activeProfileId.value
        if (activeId == id) {
            activeId = updated.first().id
            _config.value = updated.first().config
        }
        _activeProfileId.value = activeId
        _profiles.value = updated
        saveProfiles(updated, activeId)
    }

    /** 档案表与当前档案 id 必须一起换——只换一个会出现「选中的档案不存在」。 */
    fun reload() {
        _profiles.value = loadProfiles()
        _activeProfileId.value = loadActiveId().orEmpty()
    }

    /**
     * W-RT7：这条回答该记成哪个模型。
     *
     * 本地推理统一记 `local-llama`：它在价格表里是 0，而且不会因为本地模型文件名
     * 恰好含 "gpt-4" 之类被云端价格表误命中——那种误算比不显示更糟。
     */
    fun currentModel(): String =
        if (_config.value.providerId == ProviderCatalog.STYLE_LOCAL_LLAMA) "local-llama"
        else _config.value.model

    private var lastClientSignature = "" // 「主客户端」去重键（provider|model|base）：同值不重复打

    /**
     * 主模型客户端（W-31 抽出，主循环与子代理共用）。
     *
     * 每次调用现建实例：Key 池、自定义头/体、档案切换都即时生效，
     * 不缓存旧 client（缓存会让「改了 Key 但还用旧的」这种问题复现）。
     */
    fun mainClient(): LLMClient {
        val c = _config.value
        // W-70：把「这一次到底走谁」写进日志——排查「明明切了本地却还在跑云端」时唯一自证的一行。
        // 2026-11-26：一回合会调本函数 5 次，同一行重复 5 遍占掉诊断包 19%，改成三元组变了才打。
        val signature = "${c.providerId}|${c.model}|${c.baseUrl}"
        if (signature != lastClientSignature) {
            lastClientSignature = signature
            log(
                "主客户端 provider=${c.providerId.ifBlank { "—" }} " +
                    "model=${c.model.ifBlank { "—" }} base=${c.baseUrl.ifBlank { "—" }}"
            )
        }
        // W-21：每次取 client 前刷新备用 Key 池（增删/换档案即时生效）
        beforeBuild()
        return provider(
            c.providerId,
            LLMConfig(
                baseUrl = c.baseUrl,
                apiKey = c.apiKey,
                model = c.model,
                customHeaders = c.customHeaders,
                customBody = parseCustomBody(c.customBody)
            )
        )
    }

    /**
     * W-26：构造「任务模型」客户端——标题生成等轻量任务用它。
     *
     * 优先用设置里指定的档案；未指定或档案已删 → 回退当前主配置。
     * 注意：任务请求**不**走 Key 池切换（轻量任务失败就放弃，不占用备用 Key 的冷却额度）。
     */
    fun taskClient(): LLMClient {
        val taskId = taskProfileId()
        val profile = if (taskId.isNotBlank()) _profiles.value.firstOrNull { it.id == taskId } else null
        val cfg = profile?.config ?: _config.value
        return provider(
            cfg.providerId,
            LLMConfig(
                baseUrl = cfg.baseUrl,
                apiKey = cfg.apiKey,
                model = cfg.model,
                customHeaders = cfg.customHeaders,
                customBody = parseCustomBody(cfg.customBody)
            )
        )
    }

    /** W-29：把自定义 body 文本（JSON 对象）解析成 map；非法/空返回空（不阻断请求）。 */
    private fun parseCustomBody(raw: String): Map<String, JsonElement> {
        val t = raw.trim()
        if (t.isEmpty()) return emptyMap()
        return runCatching {
            val obj = Json.parseToJsonElement(t) as? JsonObject ?: return emptyMap()
            obj
        }.getOrDefault(emptyMap())
    }
}
