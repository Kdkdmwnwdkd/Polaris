package com.beichen.polaris.core.llm.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置 GGUF 推荐表（§11.21.12 第 5 条）的行为断言。
 *
 * 这张表是纯数据，但「纯数据」不等于「写错了会报错」：
 *  - URL 与文件名差一个字符，点下载就是 404，或者下载下来存成另一个名字导致选不中；
 *  - 体积写错量级，页面显示的 MB 与内存判断全错（4GB 当 400MB）；
 *  - 两条同名，`modelStore.modelFile(active)` 指向的文件由下载顺序决定；
 *  - 把不支持系统提示词的模型标成支持（或反过来），prompt 会多发一段模板不认的角色。
 * 这些都不会在编译期被发现，也不会崩，只是用户侧坏了。
 *
 * 2026-12-23 更新后的口径：小尺寸 Qwen 切到 Qwen3.5（0.8B / 2B / 4B）、Gemma 补到 4 代
 * （E2B / E4B）；Gemma 2 2B（唯一 `supportsSystemPrompt=false`）保留给小内存机；
 * Qwen 4 只有 35B-A3B，不入表。
 */
class GgufCatalogTest {

    private val entries get() = GgufCatalog.entries

    @Test
    fun `推荐表按文件体积严格升序`() {
        assertTrue("推荐表不应为空", entries.isNotEmpty())
        entries.zipWithNext().forEach { (a, b) ->
            assertTrue(
                "应把更小的文件排在前面：${a.fileName}=${a.approxBytes} 在 ${b.fileName}=${b.approxBytes} 前",
                a.approxBytes < b.approxBytes
            )
        }
    }

    @Test
    fun `文件名与显示名唯一且都是安全的 gguf 文件名`() {
        assertEquals("文件名不能重复", entries.size, entries.map { it.fileName }.toSet().size)
        assertEquals("显示名不能重复", entries.size, entries.map { it.displayName }.toSet().size)
        val safe = Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.gguf")
        entries.forEach { e ->
            assertTrue("文件名必须能直接落盘且以 .gguf 结尾：${e.fileName}", safe.matches(e.fileName))
        }
    }

    @Test
    fun `下载地址是 HuggingFace 直链且末段与文件名一致`() {
        entries.forEach { e ->
            assertTrue(
                "地址必须 https 且不在仓库名/文件名里夹空格：${e.url}",
                e.url.startsWith("https://huggingface.co/") && " " !in e.url && "?" !in e.url
            )
            assertTrue(
                "URL 末段必须等于 fileName（否则下出来文件名对不上、选中也找不到）：${e.url}",
                e.url.endsWith("/resolve/main/${e.fileName}")
            )
        }
        assertEquals("下载地址不能重复", entries.size, entries.map { it.url }.toSet().size)
    }

    @Test
    fun `体积量级与量化口径自洽`() {
        entries.forEach { e ->
            assertTrue("体积应在 100MB–6GB 之间：${e.fileName}=${e.approxBytes}", e.approxBytes in 100_000_000..6_000_000_000L)
            assertTrue(
                "文件名应带明确量化：${e.fileName}",
                e.fileName.contains("Q4_K_M", ignoreCase = true) || e.fileName.contains("Q8_0", ignoreCase = true)
            )
            assertTrue("paramSize 应形如 2B / 0.8B：${e.paramSize}", Regex("\\d+(\\.\\d+)?B").matches(e.paramSize))
            assertTrue("显示名不能为空", e.displayName.isNotBlank())
            assertTrue("描述只有一行", e.description.isNotBlank() && '\n' !in e.description)
        }
    }

    @Test
    fun `新一代在表内且 Gemma 4 原生支持系统提示词`() {
        val names = entries.map { it.displayName }
        listOf("Qwen3.5 0.8B", "Qwen3.5 2B", "Qwen3.5 4B", "Gemma 4 E2B IT", "Gemma 4 E4B IT").forEach { n ->
            assertTrue("缺 $n", n in names)
        }
        entries.filter { it.displayName.startsWith("Gemma 4") }.forEach { e ->
            assertTrue("Gemma 4 原生支持 system 角色（README 写明），不能沿用 Gemma 2 的 false", e.supportsSystemPrompt)
        }
    }

    @Test
    fun `Qwen 4 不入表——只有 35B-A3B 且包内 llama_cpp 版本不认`() {
        entries.forEach { e ->
            val hay = (e.fileName + " " + e.displayName + " " + e.url).lowercase()
            assertFalse("Qwen 4 无小尺寸、35B 手机跑不动：${e.fileName}", hay.contains("qwen4") || hay.contains("qwen-4"))
        }
    }

    @Test
    fun `GPU 版只有 Q8_0 且显示名写明 GPU 用`() {
        val q8 = entries.filter { it.fileName.contains("Q8_0") }
        assertEquals("应保留 2B 与 4B 两个 GPU 档", 2, q8.size)
        q8.forEach { e ->
            assertTrue("Q8_0 条目必须在显示名里写明 GPU 用：${e.displayName}", "GPU 用" in e.displayName)
        }
        entries.filter { it.displayName.contains("GPU 用") }.forEach { e ->
            assertTrue("标了 GPU 用就必须是 Q8_0（Adreno 编不过 Q4_K）：${e.fileName}", e.fileName.contains("Q8_0"))
        }
    }

    @Test
    fun `Gemma 2 保留且是唯一不支持系统提示词的条目`() {
        val noSystem = entries.filterNot { it.supportsSystemPrompt }
        assertEquals("只有 Gemma 2 需要走首条 user 消息的兜底", 1, noSystem.size)
        assertEquals("gemma-2-2b-it-Q4_K_M.gguf", noSystem.single().fileName)
    }

    @Test
    fun `表规模保持克制`() {
        // 列表每多一条就多一个永久维护的下载地址；11 条覆盖 0.8B–4B 的 Q4 与 GPU 两档。
        assertEquals(11, entries.size)
    }
}
