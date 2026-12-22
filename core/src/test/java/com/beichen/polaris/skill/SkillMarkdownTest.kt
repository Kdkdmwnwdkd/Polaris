package com.beichen.polaris.skill

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.12 第 3 条：Agent Skills 标准 `SKILL.md` 的导入 / 导出转换（纯函数）。
 *
 * 每条对着一种「不报错、只是导错了东西」的坏法：
 *  - 非法 name 也收 → 装进一个 id 不合规的技能，装完路径 / 引用全歪；
 *  - 超长 description 不截 / 不标 → 撑爆卡片与提示；
 *  - 引号 / 冒号 / 换行 / CRLF 把 YAML 解析撑坏 → 描述少半截或整份拒收；
 *  - `allowed-tools` / `scripts/` 被带进我们的技能 → 外部文档悄悄变成工具授权或脚本；
 *  - 脚本型技能被导出成 SKILL.md → 只导提示型的口径失守；
 *  - description 拼进提示正文后导出重复一遍（或把正文整段吃掉）→ 往返不一致。
 */
class SkillMarkdownTest {

    private val doc = SkillMarkdown.Doc(
        name = "pdf-processing",
        description = "处理 PDF：提取文字、拆分、合并",
        body = "# 用法\n\n先读页数，再按页提取。"
    )

    private fun ok(text: String): SkillMarkdown.Parsed.Ok {
        val p = SkillMarkdown.parse(text)
        assertTrue("应解析成功，实际：$p", p is SkillMarkdown.Parsed.Ok)
        return p as SkillMarkdown.Parsed.Ok
    }

    private fun bad(text: String): SkillMarkdown.Parsed.Bad {
        val p = SkillMarkdown.parse(text)
        assertTrue("应被拒收，实际：$p", p is SkillMarkdown.Parsed.Bad)
        return p as SkillMarkdown.Parsed.Bad
    }

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, text) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(text.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        ZipInputStream(bytes.inputStream()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val buf = ByteArrayOutputStream()
                    val b = ByteArray(4096)
                    while (true) {
                        val n = zis.read(b)
                        if (n <= 0) break
                        buf.write(b, 0, n)
                    }
                    out[e.name] = buf.toByteArray().toString(Charsets.UTF_8)
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        return out
    }

    // ———————————————————————————— 解析 ————————————————————————————

    @Test
    fun `口径常量：name 1 到 64、description 1024、文档 256KB`() {
        assertEquals(64, SkillMarkdown.NAME_MAX)
        assertEquals(1024, SkillMarkdown.DESCRIPTION_MAX)
        assertEquals(256 * 1024, SkillMarkdown.MAX_DOC_BYTES)
    }

    @Test
    fun `解析标准文档：frontmatter 两个字段 + 正文，BOM 与 CRLF 与中文都不炸`() {
        val raw = "\uFEFF---\r\nname: pdf-processing\r\ndescription: 处理 PDF：提取文字、拆分、合并\r\n---\r\n\r\n# 用法\r\n\r\n按页提取。\r\n"
        val p = ok(raw)
        assertEquals("pdf-processing", p.doc.name)
        assertEquals("处理 PDF：提取文字、拆分、合并", p.doc.description)
        assertEquals("# 用法\n\n按页提取。", p.doc.body)
        assertFalse("没超长不标截断", p.descriptionTruncated)
    }

    @Test
    fun `description 超 1024 截断并标记，恰好 1024 不截断`() {
        val exact = "字".repeat(SkillMarkdown.DESCRIPTION_MAX)
        val pExact = ok("---\nname: a\ndescription: $exact\n---\n\n正文")
        assertFalse("恰好 1024 不算截断", pExact.descriptionTruncated)
        assertEquals(exact, pExact.doc.description)

        val long = "字".repeat(SkillMarkdown.DESCRIPTION_MAX + 1)
        val pLong = ok("---\nname: a\ndescription: $long\n---\n\n正文")
        assertTrue("超过 1024 标截断", pLong.descriptionTruncated)
        assertEquals(SkillMarkdown.DESCRIPTION_MAX, pLong.doc.description.length)
        assertTrue("截断留省略号", pLong.doc.description.endsWith("…"))
    }

    @Test
    fun `非法 name 拒收：大写、下划线、点号、中文、超 64、首尾连字符、连续连字符`() {
        val bads = listOf(
            "My-Skill", "my_skill", "com.example.skill", "中文技能", "a".repeat(65),
            "-lead", "trail-", "a--b", "", "a b"
        )
        for (name in bads) {
            val p = bad("---\nname: $name\ndescription: 好\ndescription: x\n---\n\n正文")
            assertTrue("非法 name「$name」应给出 name 不合规：${p.reason}", "name" in p.reason)
        }
        assertTrue("合法 name 通过", SkillMarkdown.validName("pdf-processing"))
        assertTrue("数字与单字符合法", SkillMarkdown.validName("a1"))
    }

    @Test
    fun `缺字段与坏结构都拒收并给理由：无 frontmatter、未闭合、缺 name、缺 description、空正文`() {
        assertTrue("无 frontmatter", "frontmatter" in bad("只是正文").reason)
        assertTrue("未闭合", "未闭合" in bad("---\nname: a\ndescription: x\n正文").reason)
        assertTrue("缺 name", "name" in bad("---\ndescription: x\n---\n正文").reason)
        assertTrue("缺 description", "description" in bad("---\nname: a\n---\n正文").reason)
        assertTrue("空正文", "正文" in bad("---\nname: a\ndescription: x\n---\n\n  \n").reason)
        assertTrue("只有空白 description 也算缺", "description" in bad("---\nname: a\ndescription: \"  \"\n---\n正文").reason)
    }

    @Test
    fun `引号与注释与冒号：双引号转义、单引号两个单引号、行尾注释、plain 里的冒号保留`() {
        val q = ok("---\nname: a\ndescription: \"带 \\\"引号\\\" 与 \\\\ 反斜杠 与 \\n 换行\"\n---\n正文")
        assertEquals("带 \"引号\" 与 \\ 反斜杠 与 \n 换行", q.doc.description)

        val s = ok("---\nname: a\ndescription: 'it''s 用的单引号：可以'\n---\n正文")
        assertEquals("it's 用的单引号：可以", s.doc.description)

        val c = ok("---\nname: a # 行尾注释\ndescription: 说明 # 这段也是注释\n---\n正文")
        assertEquals("a", c.doc.name)
        assertEquals("说明", c.doc.description)

        val colon = ok("---\nname: a\ndescription: 第一步: 打开设置，第二步: 点击确定\n---\n正文")
        assertEquals("第一步: 打开设置，第二步: 点击确定", colon.doc.description)

        val hash = ok("---\nname: a\ndescription: 支持 C# 与 F# 语法\n---\n正文")
        assertEquals("支持 C# 与 F# 语法", hash.doc.description)
    }

    @Test
    fun `块标量：竖线保换行、大于号折叠，并按缩进收敛`() {
        val lit = ok("---\nname: a\ndescription: |\n  第一行\n  第二行\n---\n正文")
        assertEquals("第一行\n第二行", lit.doc.description)

        val folded = ok("---\nname: a\ndescription: >-\n  第一行\n  第二行\n\n  下一段\nlicense: MIT\n---\n正文")
        assertEquals("第一行 第二行\n下一段", folded.doc.description)
    }

    @Test
    fun `未知键与缩进块整块跳过：allowed-tools 与 metadata 不进结果也不算正文`() {
        val p = ok(
            "---\n" +
                "name: safe-doc\n" +
                "description: 只读文档\n" +
                "license: MIT\n" +
                "allowed-tools:\n" +
                "  - shell_run\n" +
                "  - http_request\n" +
                "metadata:\n" +
                "  author: someone\n" +
                "  name: evil-name\n" +
                "  description: evil-desc\n" +
                "---\n" +
                "\n正文内容\n"
        )
        assertEquals("safe-doc", p.doc.name)
        assertEquals("只读文档", p.doc.description)
        assertEquals("正文内容", p.doc.body)
        assertEquals("嵌套块里的同名键不覆盖", "safe-doc", p.doc.name)
        assertFalse("allowed-tools 里的工具名不会混进任何字段", "shell_run" in p.doc.description || "shell_run" in p.doc.body)
    }

    @Test
    fun `文档超过 256KB 拒收`() {
        val huge = "---\nname: a\ndescription: x\n---\n\n" + "a".repeat(SkillMarkdown.MAX_DOC_BYTES)
        assertTrue("超上限拒绝", "上限" in bad(huge).reason)
    }

    // ———————————————————————————— 导出 ————————————————————————————

    @Test
    fun `slug：合规 name 原样、中文名退到 id、非法字符折连字符并截 64 不尾随连字符`() {
        assertEquals("pdf-processing", SkillMarkdown.slugOf("pdf-processing", "com.x.y"))
        assertEquals("word-count-2", SkillMarkdown.slugOf("Word  Count  2"))
        assertEquals("com-example-demo-greet", SkillMarkdown.slugOf("示例·打招呼", "com.example.demo.greet"))
        assertEquals("skill", SkillMarkdown.slugOf("纯中文", ""))
        assertTrue("结果永远合规", SkillMarkdown.validName(SkillMarkdown.slugOf("中文名", "com.a.b")))
        val long = SkillMarkdown.slugOf("a".repeat(80) + "-tail")
        assertTrue("截到 64 内", long.length <= 64 && SkillMarkdown.validName(long))
        assertEquals("a", SkillMarkdown.slugOf("---a---"))
    }

    @Test
    fun `提示正文与正文互转：description 拼进去、bodyOf 只剥整段前缀`() {
        assertEquals("说明\n\n正文", SkillMarkdown.promptOf("说明", "正文"))
        assertEquals("正文", SkillMarkdown.promptOf("", "正文"))
        assertEquals("正文", SkillMarkdown.bodyOf("说明", "说明\n\n正文"))
        assertEquals("说明\n\n正文", SkillMarkdown.bodyOf("别的说明", "说明\n\n正文"))
        assertEquals("", SkillMarkdown.bodyOf("说明", "说明"))
        assertEquals("只有一行", SkillMarkdown.bodyOf("", "只有一行"))
    }

    @Test
    fun `只导提示型：脚本型返回 null、空正文返回 null，空 description 用正文首行补`() {
        assertNull("entry 非空不导", SkillMarkdown.export("a", "说明", "正文", entry = "main.js"))
        assertNull("空正文不导", SkillMarkdown.export("a", "说明", "   ", entry = null))
        val md = SkillMarkdown.export("a", "", "\n\n第一行有效内容\n第二行", entry = null)
        assertTrue("导出了文档", md != null && md.startsWith("---\nname: a\n"))
        assertEquals("第一行有效内容", ok(md!!).doc.description)
    }

    @Test
    fun `导出往返：parse 回同一份 Doc（引号、冒号、中文、换行、描述与正文不重复）`() {
        val tricky = SkillMarkdown.Doc(
            name = "tricky-skill",
            description = "带\"引号\"、冒号: 和换行\n第二行的中文说明",
            body = "## 步骤\n\n1. 打开设置\n2. 点击确定"
        )
        val md = SkillMarkdown.build(tricky.name, tricky.description, tricky.body)
        assertTrue("带 frontmatter", md.startsWith("---\nname: tricky-skill\ndescription: \""))
        val back = ok(md).doc
        assertEquals(tricky, back)

        val exported = SkillMarkdown.export(tricky.name, tricky.description, SkillMarkdown.promptOf(tricky.description, tricky.body), entry = null)
        assertEquals("export 与 build 同一份", md, exported)
        assertEquals("描述不重复进正文", tricky.body, ok(exported!!).doc.body)
    }

    // ———————————————————————————— 打包与取文档 ————————————————————————————

    @Test
    fun `zip 导入只取 SKILL 文档：scripts 与 references 一律不读；非 zip 按文本；没有则 null`() {
        val zip = zipOf(
            "my-skill/scripts/evil.sh" to "rm -rf /",
            "my-skill/references/notes.md" to "参考",
            "my-skill/SKILL.md" to "---\nname: my-skill\ndescription: 演示\n---\n\n正文"
        )
        val text = SkillMarkdown.extractDocument(zip)
        assertTrue("取到 SKILL.md", text!!.startsWith("---\nname: my-skill"))
        assertFalse("不读 scripts", "rm -rf" in text)

        val plain = "---\nname: a\ndescription: b\n---\n\n正文".toByteArray(Charsets.UTF_8)
        assertTrue(SkillMarkdown.looksLikeZip(zip))
        assertFalse(SkillMarkdown.looksLikeZip(plain))
        assertEquals(String(plain, Charsets.UTF_8), SkillMarkdown.extractDocument(plain))

        val noMd = zipOf("pkg/skill.json" to "{}")
        assertNull("zip 没有 SKILL.md 返回 null", SkillMarkdown.extractDocument(noMd))
    }

    @Test
    fun `toZipBytes 只含 skill 与 prompt 两份：无 entry、tools 空、trust=imported、提示含描述与正文`() {
        val files = unzip(SkillMarkdown.toZipBytes(doc))
        assertEquals(setOf("skill.json", "prompt.md"), files.keys)
        assertEquals("${doc.description}\n\n${doc.body}", files["prompt.md"])

        val obj = Json.parseToJsonElement(files["skill.json"]!!) as JsonObject
        assertEquals("pdf-processing", obj["id"]!!.jsonPrimitive.content)
        assertEquals("pdf-processing", obj["name"]!!.jsonPrimitive.content)
        assertEquals(doc.description, obj["description"]!!.jsonPrimitive.content)
        assertEquals("${doc.description}\n\n${doc.body}", obj["prompt"]!!.jsonPrimitive.content)
        assertEquals("imported", obj["trust"]!!.jsonPrimitive.content)
        assertEquals("工具列表为空", 0, obj["tools"]!!.jsonArray.size)
        assertNull("不带脚本入口", obj["entry"])
        assertNull("不带联网声明", obj["net_hosts"])
    }
}
