package com.beichen.polaris.core.llm.local

/**
 * 内置 GGUF 推荐表里的一条。
 *
 * @param supportsSystemPrompt false 时（如 Gemma 2）客户端不会注入系统提示，
 *       工具调用协议改为附在首条 user 消息上（见 LocalLlamaClient）。
 */
data class GgufCatalogEntry(
    val fileName: String,
    val displayName: String,
    val url: String,
    val approxBytes: Long,
    val paramSize: String,
    val description: String,
    val supportsSystemPrompt: Boolean = true
)

/**
 * 内置 GGUF 模型推荐表（纯数据，零 Android）。
 *
 * 单独成文件而不是留在 [GgufModelStore] 里：后者的构造函数要 `Context`（解析 modelsDir），
 * 整张表因此一直没法在普通 JVM 单测 / harness / 变异门禁里真编一遍——只能 grep 源码。
 * 数据本身没有 Android 依赖，抽出来就能把「排序、URL 与文件名一致、体积与量化对得上」
 * 写成行为断言；[GgufModelStore.catalog] 只剩一行委托。
 *
 * ## 选型依据（2026-12-23 实测 HuggingFace API，未 clone / 未下载权重）
 *
 * - 全部走现有 llama.cpp（[scripts/fetch-llama.sh] 钉的 v0.7.0）链路，零新增依赖；
 *   该版本的架构表里有 `gemma4` 与 `qwen35`（`LLM_ARCH_NAMES`），所以 Gemma 4 / Qwen3.5
 *   的 GGUF 能加载。**不把 Qwen 4 放进来**：公开权重只有 35B-A3B（MoE，Q4 仍约 20GB+），
 *   没有 0.8B/2B/4B 小尺寸，且它 2026-12 才发布、晚于 v0.7.0，架构表里只有 `qwen4exp`
 *   没有 `qwen4`。小尺寸 Qwen 槽位因此更新到 Qwen3.5。
 * - 新模型统一取 unsloth 的 `Q4_K_M`（与既有表同一量化口径）；GPU 版本仍用 `Q8_0`
 *   （Adreno 驱动编不过 Q4_K 的着色器，见各条 description）。
 * - **Gemma 2 2B 保留**：它 `supportsSystemPrompt = false` 是客户端的一处真实分支，
 *   且 1.7GB 的体积对小内存机仍是可选项；Gemma 4 E2B 的 per-layer embeddings 让它
 *   Q4_K_M 也要 3.1GB，不是同量级替代。
 * - `approxBytes` 是 HuggingFace tree API 给的**精确文件字节数**（新条目按原值填，旧条目沿用
 *   原约数）；列表按它严格升序——按体积而不是参数量排，因为 Gemma 4 E2B（生效 2.3B）
 *   的文件比 Qwen3.5 4B 还大，用户真正要估的是内存与下载流量。
 */
object GgufCatalog {

    /** 按文件体积升序：越靠后越吃内存。 */
    val entries: List<GgufCatalogEntry> = listOf(
        GgufCatalogEntry(
            fileName = "Qwen3.5-0.8B-Q4_K_M.gguf",
            displayName = "Qwen3.5 0.8B",
            url = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
            approxBytes = 532_517_120,
            paramSize = "0.8B",
            description = "体积最小、出字最快，闲聊与整理够用；复杂工具调用选 2B 起"
        ),
        GgufCatalogEntry(
            fileName = "Llama-3.2-1B-Instruct-Q4_K_M.gguf",
            displayName = "Llama 3.2 1B Instruct",
            url = "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf",
            approxBytes = 807_000_000,
            paramSize = "1B",
            description = "体积最小，英文强、中文一般"
        ),
        GgufCatalogEntry(
            fileName = "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            displayName = "Qwen2.5 Coder 1.5B",
            url = "https://huggingface.co/lmstudio-community/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            approxBytes = 1_037_000_000,
            paramSize = "1.5B",
            description = "写代码专用微调，工具调用更稳"
        ),
        GgufCatalogEntry(
            fileName = "Qwen3.5-2B-Q4_K_M.gguf",
            displayName = "Qwen3.5 2B",
            url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
            approxBytes = 1_280_835_840,
            paramSize = "2B",
            description = "新一代 2B，中英文均衡，入门首选"
        ),
        GgufCatalogEntry(
            fileName = "gemma-2-2b-it-Q4_K_M.gguf",
            displayName = "Gemma 2 2B IT",
            url = "https://huggingface.co/bartowski/gemma-2-2b-it-GGUF/resolve/main/gemma-2-2b-it-Q4_K_M.gguf",
            approxBytes = 1_710_000_000,
            paramSize = "2B",
            description = "轻量多语言；不支持系统提示词（小内存机可选）",
            supportsSystemPrompt = false
        ),
        GgufCatalogEntry(
            fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            displayName = "Llama 3.2 3B Instruct",
            url = "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            approxBytes = 1_880_000_000,
            paramSize = "3B",
            description = "英文任务更强，中文一般"
        ),
        GgufCatalogEntry(
            fileName = "Qwen3.5-2B-Q8_0.gguf",
            displayName = "Qwen3.5 2B（Q8_0 · GPU 用）",
            url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q8_0.gguf",
            approxBytes = 2_012_012_800,
            paramSize = "2B",
            description = "想用 GPU 加速就选它：Adreno 驱动编不过 Q4_K 的着色器，Q8_0 才能卸载到显卡"
        ),
        GgufCatalogEntry(
            fileName = "Qwen3.5-4B-Q4_K_M.gguf",
            displayName = "Qwen3.5 4B",
            url = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
            approxBytes = 2_740_937_888,
            paramSize = "4B",
            description = "4B 档新一代（混合注意力），本地质量/速度平衡；需 8GB+ 内存"
        ),
        GgufCatalogEntry(
            fileName = "gemma-4-E2B-it-Q4_K_M.gguf",
            displayName = "Gemma 4 E2B IT",
            url = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf",
            approxBytes = 3_106_738_272,
            paramSize = "2B",
            description = "Gemma 4 小模型（E2B 生效约 2.3B），原生系统提示词与工具调用；建议 8GB 内存"
        ),
        GgufCatalogEntry(
            fileName = "Qwen3.5-4B-Q8_0.gguf",
            displayName = "Qwen3.5 4B（Q8_0 · GPU 用）",
            url = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q8_0.gguf",
            approxBytes = 4_482_403_488,
            paramSize = "4B",
            description = "Qwen3.5 4B 的 GPU 版本：Q8_0 才能过 Adreno 着色器；约 4.3GB，建议 12GB 内存"
        ),
        GgufCatalogEntry(
            fileName = "gemma-4-E4B-it-Q4_K_M.gguf",
            displayName = "Gemma 4 E4B IT",
            url = "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q4_K_M.gguf",
            approxBytes = 4_977_171_584,
            paramSize = "4B",
            description = "Gemma 4 中档（E4B 生效约 4.5B），质量更高；约 4.8GB，建议 8GB 内存起"
        )
    )
}
