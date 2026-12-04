package com.beichen.polaris.ui

import android.app.Application
import android.net.Uri
import com.beichen.polaris.core.StartupMark
import com.beichen.polaris.skill.CapabilityRegistry
import com.beichen.polaris.skill.ImportedSkillRepository
import com.beichen.polaris.skill.SkillDeclarations
import com.beichen.polaris.skill.SkillLoader
import com.beichen.polaris.skill.SkillManifest
import com.beichen.polaris.skill.SkillPackage
import com.beichen.polaris.skill.checkCapabilityGate
import com.beichen.polaris.skill.policyFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * L7/L5 技能库域（第六批拆分，自 ChatViewModel 原地搬出）。
 *
 * 这一域回答三个问题，且只回答这三个：
 *  1. 现在装了哪些技能（内置 assets + 已导入 filesDir）——[snapshot] / [importedIds]；
 *  2. 每个技能向用户暴露什么（能力门放行结果 + 自己的声明）——[skillInfos]；
 *  3. 导入 / 卸载 / 脚本授权进展到哪一步——[importStatus]。
 *
 * 为什么能独立：它对 VM 的全部需求是三个注入点——`app`（读 assets 与 filesDir）、
 * 协程作用域、以及「从 URL 取包」（[fetchPackage]，由市场域提供）。技能装载不读
 * 会话、不读工具表、不读模型配置。反过来，生成链只通过 [snapshot] 与 [importedIds]
 * 取只读快照，不碰这里的任何写入口。
 *
 * 拆它的直接原因：VM 只剩 1 行余量（3244/3245），加一行就红。这不是守卫太严——
 * 上一次拆分后新增的三个功能（隐私拦截、意图回声、记忆导出）全绕开了这个文件，
 * 说明拆对了；真正卡住的是「技能中心想再加一条展示」这种正当需求也进不去。
 *
 * 全部方法体逐行照搬，没有顺手改行为。唯一的结构变化是 [reload] 由 `private` 变
 * `internal`：市场装/卸完插件要调它，而市场现在拿到的是这个对象而不是 VM 的方法引用。
 */
internal class SkillController(
    private val app: Application,
    private val scope: CoroutineScope,
    /** 从 URL 取 zip 字节。由市场域提供（协议白名单 + 8MB 上限 + 超时都在那边）。 */
    private val fetchPackage: suspend (String) -> Result<ByteArray>,
    private val startup: StartupMark,
) {

    /**
     * 导入技能仓库：从 URL / 本机 zip / 内置示例导入到 filesDir/skills/imported。
     *
     * `internal` 而非 `private`：市场域要同一份实例做安装/卸载。不各建一个，是因为
     * 「已装列表」与「装/卸」必须是同一份判据——两个对象各读各的目录，装完一边刷新
     * 一边不刷新，就会出现「技能中心有、市场说没装」的分裂。
     */
    internal val importRepo = ImportedSkillRepository(app)

    /*
     * 两个字段都是 `@Volatile`：写发生在主线程（`reload` 跟着 viewModelScope 走），
     * 读发生在工具执行线程（技能脚本通过 ToolAssembler 的回调取快照）。
     * 引用赋值本身原子，但没有 happens-before 时读线程可能一直看到旧的 List——
     * 「刚装的插件脚本里看不到」这种偶发问题，查起来要命。
     */

    /** 已导入技能 id 集合：用于按来源路由资源配置（imported 读 filesDir，否则读 assets）。 */
    @Volatile
    private var imported: Set<String> = emptySet()

    /** 技能快照 = 内置（assets）+ 已导入（filesDir），随导入/卸载/授权动态刷新。 */
    @Volatile
    private var skills: List<SkillManifest> = load()

    /** 只读副本：给 SkillExecutor / ToolAssembler 用，避免它们拿到可变引用。 */
    fun snapshot(): List<SkillManifest> = skills

    fun importedIds(): Set<String> = imported

    /**
     * 首次构建技能列表：合并 assets 内置技能与 filesDir 已导入技能。
     *
     * `fields` 这刀标在函数开头是有意的：口径上「字段初始化」到此为止，
     * 往下才是「技能装载」——否则磁盘扫描的耗时会算进构造，看起来像启动变慢。
     */
    private fun load(): List<SkillManifest> {
        startup.mark("fields")
        val loaded = importRepo.loadImported(app)
        imported = loaded.map { it.id }.toSet()
        return (SkillLoader.loadAll(app) + loaded).also { startup.mark("skills") }
    }

    /** UI 用技能信息（含安全策略摘要）：让 L5 全局能力门「看得见」。 */
    private val _skillInfos = MutableStateFlow(computeSkillInfos())
    val skillInfos: StateFlow<List<SkillUiInfo>> = _skillInfos.asStateFlow()

    /** 导入/卸载操作的状态提示（Toast 式文本）；reload 不改变它（保留上次提示）。 */
    private val _importStatus = MutableStateFlow<String?>(null)
    val importStatus: StateFlow<String?> = _importStatus.asStateFlow()

    /** 复用同一处提示通道（如「已复制到剪贴板」）。 */
    fun setStatus(msg: String) {
        _importStatus.value = msg
    }

    /** 重新加载技能快照并刷新 skillInfos；不改变 importStatus。 */
    fun reload() {
        skills = load()
        _skillInfos.value = computeSkillInfos()
    }

    /** 由 skills 计算技能中心卡片数据（L5 安全策略摘要）。 */
    private fun computeSkillInfos(): List<SkillUiInfo> = skills.map { sk ->
        val policy = policyFor(sk.trust)
        SkillUiInfo(
            id = sk.id,
            name = sk.name,
            description = sk.description ?: "",
            trust = sk.trust,
            isImported = sk.id in imported,
            isScript = sk.entry != null,
            allowScript = policy.allowScript,
            maxCapability = policy.maxCapability.name,
            tools = sk.tools.map { t ->
                SkillToolInfo(
                    name = t,
                    capability = CapabilityRegistry.cap(t).name,
                    allowed = checkCapabilityGate(t, sk.trust) == null
                )
            },
            declaration = SkillDeclarations.of(sk.net_hosts, sk.entry, sk.tools)
        )
    }

    // —— L7 技能导入 / 卸载 / 授权 ——

    /** 从 URL 下载 zip 并导入；网络 IO 放 Dispatchers.IO（在 [fetchPackage] 内）。 */
    fun importFromUrl(url: String) {
        scope.launch {
            val result = runCatching {
                // 审计 F10：原先 `URL(url).openStream().readBytes()` 无上限（OOM 抓不住、直接崩进程）、
                // 无超时、且绕开统一 HTTP 客户端。改走市场那条：协议白名单 + 8MB + 20s/60s。
                val bytes = fetchPackage(url).getOrThrow()
                importRepo.installZip(bytes).getOrThrow()
            }.onFailure { if (it is CancellationException) throw it }
            // onFailure 里重抛取消：`withContext` 是挂起点，ViewModel 销毁/用户离开时抛的是
            // CancellationException。旧写法把它吞进 result.isFailure，于是「取消」被写成
            // 「⚠️ 导入失败」，且协程以成功态结束（结构上也不算取消）。
            if (result.isFailure) {
                _importStatus.value = "⚠️ 导入失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                return@launch
            }
            reload()
            _importStatus.value = "✅ 已导入：${result.getOrThrow()}"
        }
    }

    /** 载入内置示例技能（无网络演示）。 */
    fun importDemo() {
        scope.launch {
            val result = runCatching {
                importRepo.installZip(ImportedSkillRepository.demoZipBytes()).getOrThrow()
            }
            if (result.isFailure) {
                _importStatus.value = "⚠️ 导入失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                return@launch
            }
            reload()
            _importStatus.value = "✅ 已导入：${result.getOrThrow()}"
        }
    }

    /** 从本机选择的 zip 文件字节导入。 */
    fun importFromFile(bytes: ByteArray) {
        scope.launch {
            val result = runCatching {
                importRepo.installZip(bytes).getOrThrow()
            }
            if (result.isFailure) {
                _importStatus.value = "⚠️ 导入失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                return@launch
            }
            reload()
            _importStatus.value = "✅ 已导入：${result.getOrThrow()}"
        }
    }

    /**
     * 从 SAF 选择的 Uri 导入 zip：文件读取放 Dispatchers.IO，绝不在主线程读字节。
     * @param uri 来自 ActivityResultContracts.GetContent() 的内容 Uri。
     */
    fun importFromUri(uri: Uri) {
        scope.launch {
            val result = runCatching {
                // 审计 F10：content:// 常无 Content-Length，必须边读边计数；`readBytes()` 会整份铺进内存。
                val stream = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalArgumentException("无法读取所选文件")
                val bytes = withContext(Dispatchers.IO) { stream.use { SkillPackage.readCapped(it, "所选文件") } }
                importRepo.installZip(bytes).getOrThrow()
            }.onFailure { if (it is CancellationException) throw it }
            if (result.isFailure) {
                _importStatus.value = "⚠️ 导入失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                return@launch
            }
            reload()
            _importStatus.value = "✅ 已导入：${result.getOrThrow()}"
        }
    }

    /** 卸载指定技能（仅导入来源）；失败时给出明确提示，不谎报成功。 */
    fun uninstall(id: String) {
        scope.launch {
            val ok = importRepo.uninstall(id)
            if (!ok) {
                _importStatus.value = "⚠️ 卸载失败：$id"
                return@launch
            }
            reload()
            _importStatus.value = "🗑️ 已卸载：$id"
        }
    }

    /**
     * 设置某技能的脚本授权（allow=true → 运行时 packaged，false → imported）。
     * 授权状态由仓库落 SharedPreferences，不再改写 skill.json。
     */
    fun setScriptAuthorization(id: String, allow: Boolean) {
        scope.launch {
            val ok = importRepo.setScriptAuthorization(id, allow)
            if (!ok) {
                _importStatus.value = "⚠️ 操作失败：$id"
                return@launch
            }
            reload()
            _importStatus.value = if (allow) "✅ 已授权脚本：$id" else "✅ 已撤销脚本授权：$id"
        }
    }

    /**
     * 给 ToolAssembler 的技能工具用：技能脚本自己也能装/卸技能。
     *
     * 这两个是**同步**入口（脚本调用要等结果），和上面带提示的 [uninstall] 不同：
     * 那边面向界面，成功失败都要写成一句话给用户看；这边面向脚本，只回成败。
     * 名字不叫 uninstall 是为了避免读代码时把两者当成同一个——一个有提示、一个没有。
     */
    fun install(bytes: ByteArray): Result<String> = importRepo.installZip(bytes)

    fun removeInstalled(id: String): Boolean = importRepo.uninstall(id)
}
