/**
 * §11.21.12 第 5 条 harness：内置 GGUF 推荐表更新（Gemma 4 / Qwen3.5）。
 *
 * 单测（`GgufCatalogTest`）钉同一份数据的不变量；这里再钉两件端到端的事：
 *  - 数据真编：`GgufCatalog.kt` 是零 Android 的纯 Kotlin，脱开 Android 也能编能跑；
 *  - 接线还在：`GgufModelStore.catalog()` 只是委托（没有第二份硬编码表），
 *    `LocalLlamaClient` 仍按表查 `supportsSystemPrompt`。
 */
import com.beichen.polaris.core.llm.local.GgufCatalog
import java.io.File

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun read(path: String): String {
    val f = File(path)
    if (!f.isFile) throw AssertionError("找不到 $path —— 文件改名了？本 harness 失效")
    return f.readText()
}

fun main() {
    println("=== GGUF 推荐表（§11.21.12 第 5 条）===")
    val entries = GgufCatalog.entries

    check("GC-01 表非空且按文件体积严格升序") {
        assertTrue("表为空", entries.isNotEmpty())
        var prev = -1L
        entries.forEach { e ->
            assertTrue("未按体积升序：${e.fileName}=${e.approxBytes}", e.approxBytes > prev)
            prev = e.approxBytes
        }
    }

    check("GC-02 文件名 / 显示名 / 地址唯一，URL 末段等于文件名") {
        assertTrue("文件名重复", entries.map { it.fileName }.toSet().size == entries.size)
        assertTrue("显示名重复", entries.map { it.displayName }.toSet().size == entries.size)
        assertTrue("地址重复", entries.map { it.url }.toSet().size == entries.size)
        entries.forEach { e ->
            assertTrue("文件名不安全：${e.fileName}", Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.gguf").matches(e.fileName))
            assertTrue("地址不是 HF 直链或有空格：${e.url}", e.url.startsWith("https://huggingface.co/") && ' ' !in e.url && '?' !in e.url)
            assertTrue("地址与文件名不一致：${e.url}", e.url.endsWith("/resolve/main/${e.fileName}"))
        }
    }

    check("GC-03 体积量级、量化后缀、参数量与单行描述") {
        entries.forEach { e ->
            assertTrue("体积越界：${e.fileName}=${e.approxBytes}", e.approxBytes in 100_000_000..6_000_000_000L)
            val lower = e.fileName.lowercase()
            assertTrue("文件名没有量化标记：${e.fileName}", "q4_k_m" in lower || "q8_0" in lower)
            assertTrue("paramSize 不合法：${e.paramSize}", Regex("\\d+(\\.\\d+)?B").matches(e.paramSize))
            assertTrue("描述为空或含换行：${e.description}", e.description.isNotBlank() && '\n' !in e.description)
        }
    }

    check("GC-04 新一代入场且 Gemma 4 不再走旧模板兜底") {
        val byName = entries.associateBy { it.displayName }
        listOf("Qwen3.5 0.8B", "Qwen3.5 2B", "Qwen3.5 4B", "Gemma 4 E2B IT", "Gemma 4 E4B IT").forEach { n ->
            assertTrue("缺推荐项：$n", n in byName)
        }
        assertTrue("Gemma 4 原生支持系统提示词", entries.filter { it.displayName.startsWith("Gemma 4") }.all { it.supportsSystemPrompt })
        val noSystem = entries.filterNot { it.supportsSystemPrompt }
        assertTrue("不支持系统提示词的应只剩 Gemma 2", noSystem.size == 1 && noSystem.single().fileName == "gemma-2-2b-it-Q4_K_M.gguf")
    }

    check("GC-05 Qwen 4 不入表（只有 35B-A3B，v0.7.0 架构表也没有 qwen4）") {
        entries.forEach { e ->
            val hay = "${e.fileName} ${e.displayName} ${e.url}".lowercase()
            assertTrue("不应出现 Qwen 4：${e.fileName}", "qwen4" !in hay && "qwen-4" !in hay && "qwen 4" !in hay)
        }
    }

    check("GC-06 GPU 档只配 Q8_0，且 Q8_0 都标明 GPU 用") {
        val q8 = entries.filter { "Q8_0" in it.fileName }
        assertTrue("GPU 档应有两个（2B / 4B）", q8.size == 2)
        assertTrue("Q8_0 必须写明 GPU 用", q8.all { "GPU 用" in it.displayName })
        assertTrue("写了 GPU 用的必须是 Q8_0", entries.filter { "GPU 用" in it.displayName }.all { "Q8_0" in it.fileName })
    }

    check("GC-07 接线：GgufModelStore 只委托、客户端仍按表查系统提示词") {
        val store = read("core/src/main/java/com/beichen/polaris/core/llm/local/GgufModelStore.kt")
        val catalog = read("core/src/main/java/com/beichen/polaris/core/llm/local/GgufCatalog.kt")
        val client = read("core/src/main/java/com/beichen/polaris/core/llm/local/LocalLlamaClient.kt")
        assertTrue("GgufModelStore.catalog() 应委托 GgufCatalog.entries", "= GgufCatalog.entries" in store)
        assertTrue("GgufModelStore 不应再留第二份硬编码条目", "GgufCatalogEntry(" !in store)
        assertTrue("GgufCatalog 必须零 Android 依赖", "import android." !in catalog)
        assertTrue("GgufCatalog 应是单例对象", "object GgufCatalog" in catalog)
        assertTrue("客户端仍按表查 supportsSystemPrompt", "supportsSystemPrompt()" in client && "modelStore.catalog()" in client)
    }

    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
