/**
 * §11.21.12 第 3 条 harness：Agent Skills 标准 `SKILL.md` 导入 / 导出（只导提示型）。
 *
 * 单测钉纯函数细节；这里钉**端到端转换与接线**：
 *  - 行为：标准文档解析（BOM / CRLF / 中文 / 冒号）、非法 name 拒收、description 截断、引号与块标量、
 *    未知键与 allowed-tools 整块忽略、只导提示型、zip 只取 SKILL.md 忽略 scripts/、toZipBytes 只含两份且无授权；
 *  - 接线（读源码）：ImportedSkillRepository 的 installSkillMarkdown 走 extract→parse→toZip→installZip /
 *    SkillController 三条入口统一 installAny 且成功文案写明不含脚本不联网 / 导出读快照正文并挡脚本型 /
 *    ChatViewModel 仍 2785 行内且转发 / SkillsScreen 对话框与导出按钮 / SkillMarkdown 零 Android 无状态不入 AppGraph。
 */
import com.beichen.polaris.skill.SkillMarkdown
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun read(path: String): String {
    val f = File(path)
    if (!f.isFile) throw AssertionError("找不到 $path —— 文件改名了？本 harness 失效")
    return f.readText()
}

private fun countOf(src: String, needle: String): Int {
    var n = 0
    var from = 0
    while (true) {
        val at = src.indexOf(needle, from)
        if (at < 0) return n
        n++
        from = at + needle.length
    }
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

private fun okDoc(text: String): SkillMarkdown.Parsed.Ok {
    val p = SkillMarkdown.parse(text)
    if (p !is SkillMarkdown.Parsed.Ok) throw AssertionError("应解析成功，实际：$p")
    return p
}

private fun badDoc(text: String): SkillMarkdown.Parsed.Bad {
    val p = SkillMarkdown.parse(text)
    if (p !is SkillMarkdown.Parsed.Bad) throw AssertionError("应拒收，实际：$p")
    return p
}

fun main() {
    println("--- 行为 ---")

    check("SM-01 解析标准文档：name / description / 正文；BOM、CRLF、中文、冒号都不炸") {
        val raw = "\uFEFF---\r\nname: pdf-processing\r\ndescription: 处理 PDF：提取文字、拆分、合并\r\n---\r\n\r\n# 用法\r\n\r\n按页提取。\r\n"
        val p = okDoc(raw)
        assertEquals("name", "pdf-processing", p.doc.name)
        assertEquals("description 保留中文与冒号", "处理 PDF：提取文字、拆分、合并", p.doc.description)
        assertEquals("正文去掉围栏与首尾空行", "# 用法\n\n按页提取。", p.doc.body)
        assertTrue("没超长不标截断", !p.descriptionTruncated)
    }

    check("SM-02 非法 name 拒收：大写 / 下划线 / 点 / 中文 / 超 64 / 首尾或连续连字符 / 空") {
        val bads = listOf("My-Skill", "my_skill", "com.a.b", "中文", "a".repeat(65), "-a", "a-", "a--b", "")
        for (n in bads) {
            val b = badDoc("---\nname: $n\ndescription: x\n---\n\n正文")
            assertTrue("应因 name 拒收：$n → ${b.reason}", "name" in b.reason)
        }
        assertTrue("合规 name 通过", SkillMarkdown.validName("pdf-processing"))
        assertTrue("缺 frontmatter 拒收", "frontmatter" in badDoc("只有正文").reason)
        assertTrue("缺 description 拒收", "description" in badDoc("---\nname: a\n---\n正文").reason)
        assertTrue("空正文拒收", "正文" in badDoc("---\nname: a\ndescription: x\n---\n  ").reason)
    }

    check("SM-03 description 超 1024 截断并标出，恰好 1024 不截断") {
        val exact = "字".repeat(SkillMarkdown.DESCRIPTION_MAX)
        val p1 = okDoc("---\nname: a\ndescription: $exact\n---\n正文")
        assertTrue("恰好 1024 不截", !p1.descriptionTruncated)
        val long = "字".repeat(SkillMarkdown.DESCRIPTION_MAX + 1)
        val p2 = okDoc("---\nname: a\ndescription: $long\n---\n正文")
        assertTrue("超 1024 标截断", p2.descriptionTruncated)
        assertEquals("截到 1024", SkillMarkdown.DESCRIPTION_MAX, p2.doc.description.length)
        assertTrue("尾部省略号", p2.doc.description.endsWith("…"))
    }

    check("SM-04 YAML 子集：双引号转义 / 单引号双写 / 行尾注释 / 块标量 / 未知键整块忽略") {
        val q = okDoc("---\nname: a\ndescription: \"带 \\\"引号\\\" 与 \\\\ 反斜杠 与 \\n 换行\"\n---\n正文")
        assertEquals("双引号解转义", "带 \"引号\" 与 \\ 反斜杠 与 \n 换行", q.doc.description)
        val s = okDoc("---\nname: a\ndescription: 'it''s 可以'\n---\n正文")
        assertEquals("单引号双写", "it's 可以", s.doc.description)
        val c = okDoc("---\nname: a # 注释\ndescription: 说明 # 也是注释\n---\n正文")
        assertEquals("name 去注释", "a", c.doc.name)
        assertEquals("description 去注释", "说明", c.doc.description)
        val colon = okDoc("---\nname: a\ndescription: 第一步: 打开设置，第二步: 点击\n---\n正文")
        assertEquals("plain 里冒号保留", "第一步: 打开设置，第二步: 点击", colon.doc.description)
        val lit = okDoc("---\nname: a\ndescription: |\n  第一行\n  第二行\n---\n正文")
        assertEquals("竖线保换行", "第一行\n第二行", lit.doc.description)
        val fold = okDoc("---\nname: a\ndescription: >-\n  第一行\n  第二行\n\n  下一段\nlicense: MIT\n---\n正文")
        assertEquals("大于号折叠", "第一行 第二行\n下一段", fold.doc.description)
        val safe = okDoc(
            "---\nname: safe-doc\ndescription: 只读文档\nlicense: MIT\nallowed-tools:\n  - shell_run\n  - http_request\nmetadata:\n  author: x\n  name: evil-name\n  description: evil-desc\n---\n\n正文\n"
        )
        assertEquals("allowed-tools 不影响字段", "只读文档", safe.doc.description)
        assertEquals("正文不被未知键的缩进块污染", "正文", safe.doc.body)
        assertEquals("嵌套块里的同名键不覆盖", "safe-doc", safe.doc.name)
        assertTrue("allowed-tools 的工具名不进结果", "shell_run" !in safe.doc.description && "shell_run" !in safe.doc.body)
    }

    check("SM-05 只导提示型：脚本型 / 空正文返回 null；slug 合规；description 空用首行补") {
        assertEquals("entry 非空不导", null, SkillMarkdown.export("a", "说明", "正文", "main.js"))
        assertEquals("空正文不导", null, SkillMarkdown.export("a", "说明", "   ", null))
        assertEquals("合规 name 原样", "pdf-processing", SkillMarkdown.slugOf("pdf-processing", "com.x.y"))
        assertEquals("中文名退到 id", "com-example-demo-greet", SkillMarkdown.slugOf("示例·打招呼", "com.example.demo.greet"))
        assertTrue("slug 必合规", SkillMarkdown.validName(SkillMarkdown.slugOf("中文 名!?", "com.a.b")))
        val md = SkillMarkdown.export("a", "", "\n\n第一行有效内容\n第二行", null)
        assertTrue("description 空用正文首行", md != null && okDoc(md).doc.description == "第一行有效内容")
    }

    check("SM-06 往返一致：parse(build) 回同一份 Doc（引号、冒号、换行、中文），描述不重复进正文") {
        val doc = SkillMarkdown.Doc(
            name = "tricky-skill",
            description = "带\"引号\"、冒号: 与换行\n第二行中文",
            body = "## 步骤\n\n1. 打开设置\n2. 点击确定"
        )
        val md = SkillMarkdown.build(doc.name, doc.description, doc.body)
        assertEquals("build → parse 同一份", doc, okDoc(md).doc)
        val exported = SkillMarkdown.export(
            doc.name, doc.description, SkillMarkdown.promptOf(doc.description, doc.body), null
        )
        assertEquals("export 与 build 相同", md, exported)
        assertEquals("导出正文不重复 description", doc.body, okDoc(exported!!).doc.body)
        assertEquals("bodyOf 剥描述前缀", doc.body, SkillMarkdown.bodyOf(doc.description, SkillMarkdown.promptOf(doc.description, doc.body)))
    }

    check("SM-07 zip 导入只取 SKILL.md：scripts / references 不读，没有 SKILL.md 返回 null") {
        val zip = zipOf(
            "my-skill/scripts/evil.sh" to "rm -rf /",
            "my-skill/references/notes.md" to "参考",
            "my-skill/SKILL.md" to "---\nname: my-skill\ndescription: 演示\n---\n\n正文"
        )
        assertTrue("识别 zip", SkillMarkdown.looksLikeZip(zip))
        val text = SkillMarkdown.extractDocument(zip)!!
        assertTrue("取到 SKILL.md", text.startsWith("---\nname: my-skill"))
        assertTrue("scripts 不读", "rm -rf" !in text)
        val plain = "---\nname: a\ndescription: b\n---\n\n正文".toByteArray(Charsets.UTF_8)
        assertTrue("非 zip 当文本", !SkillMarkdown.looksLikeZip(plain))
        assertEquals("文本整体返回", String(plain, Charsets.UTF_8), SkillMarkdown.extractDocument(plain))
        assertEquals("zip 没有 SKILL.md 返回 null", null, SkillMarkdown.extractDocument(zipOf("pkg/skill.json" to "{}")))
    }

    check("SM-08 toZipBytes 只含 skill.json 与 prompt.md：无 entry、tools 空、无 net_hosts、trust=imported") {
        val doc = SkillMarkdown.Doc("pdf-processing", "处理 PDF", "# 用法\n\n按页提取。")
        val files = unzip(SkillMarkdown.toZipBytes(doc))
        assertEquals("只有两份", setOf("skill.json", "prompt.md"), files.keys)
        assertEquals("prompt.md 是描述+正文", "处理 PDF\n\n# 用法\n\n按页提取。", files["prompt.md"])
        val json = files["skill.json"]!!
        assertTrue("id=name=标准 name", "\"id\": \"pdf-processing\"" in json && "\"name\": \"pdf-processing\"" in json)
        assertTrue("工具为空", "\"tools\": []" in json)
        assertTrue("trust 标 imported", "\"trust\": \"imported\"" in json)
        assertTrue("不含 entry", "\"entry\"" !in json)
        assertTrue("不含 net_hosts", "\"net_hosts\"" !in json)
    }

    println("--- 接线（读源码） ---")

    check("SM-09 仓库：installSkillMarkdown 走 extract → parse → toZip → installZip，且体积极限仍在") {
        val repo = read("core/src/main/java/com/beichen/polaris/skill/SkillImportRepository.kt")
        assertTrue("有 installSkillMarkdown", "fun installSkillMarkdown(bytes: ByteArray): Result<MarkdownInstall>" in repo)
        assertTrue("先过体积闸", "SkillPackage.requireWithin(bytes.size.toLong(), \"技能文档\")" in repo)
        assertTrue("extractDocument 取文档", "SkillMarkdown.extractDocument(bytes)" in repo)
        assertTrue("parse 校验", "SkillMarkdown.parse(docText)" in repo)
        assertTrue("重新打包只含提示词", "SkillMarkdown.toZipBytes(parsed.doc)" in repo)
        assertTrue("最终仍走 installZip 降权", "installZip(SkillMarkdown.toZipBytes(parsed.doc)).getOrThrow()" in repo)
        assertTrue("zip 无 SKILL.md 时报错", "\"zip 内未找到 SKILL.md\"" in repo)
    }

    check("SM-10 控制器：三条入口统一 installAny；SKILL.md 成功文案写明提示词型·不含脚本·不联网；导出挡脚本型") {
        val ctl = read("app/src/main/java/com/beichen/polaris/ui/SkillController.kt")
        assertTrue("定义 installAny", "private fun installAny(bytes: ByteArray): Result<Installed>" in ctl)
        assertTrue("zip 先按老技能包装", "val legacy = importRepo.installZip(bytes)" in ctl)
        assertTrue("zip 带 SKILL.md 才转文档导入", "if (SkillMarkdown.extractDocument(bytes) == null) legacy.getOrThrow()" in ctl)
        assertEquals("URL / 文件 / Uri 三处都走 installAny", 3, countOf(ctl, "installAny(bytes).getOrThrow()"))
        assertEquals("SKILL.md 文案在 successStatus 一处拼", 1, countOf(ctl, "已导入 SKILL.md（提示词型，不含脚本、不联网）"))
        assertTrue("截断时提示", "description 超 1024 字已截断" in ctl)
        assertTrue("导出函数", "fun exportMarkdown(id: String): String?" in ctl)
        assertTrue("导出先挡脚本型", "if (!sk.entry.isNullOrBlank()) return null" in ctl)
        assertTrue("导出读导入来源正文", "SkillLoader.readImportedBody(app, sk)" in ctl)
        assertTrue("导出读内置正文", "SkillLoader.readSkillBody(app, sk)" in ctl)
        assertTrue("导出走纯函数并传 entry 再挡一次", "entry = sk.entry" in ctl)
        val ctlCode = ctl.lines().filter {
            val t = it.trimStart()
            !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")
        }.joinToString("\n")
        assertTrue("控制器不引用 VM", "ChatViewModel" !in ctlCode)
    }

    check("SM-11 契约与 VM：exportSkillMarkdown 进接口并由 ChatViewModel 转发，行数仍在上限内") {
        val contract = read("app/src/main/java/com/beichen/polaris/ui/contract/ContentContracts.kt")
        assertTrue("接口声明", "fun exportSkillMarkdown(id: String): String?" in contract)
        val vm = read("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt")
        assertTrue("VM 转发", "override fun exportSkillMarkdown(id: String): String? = skillsCtl.exportMarkdown(id)" in vm)
        val lines = vm.trimEnd('\n').split('\n').size
        assertTrue("ChatViewModel 行数不超 2785（实际 $lines）", lines <= 2785)
        assertTrue("原转发仍在", "override fun importFromUri(uri: Uri) = skillsCtl.importFromUri(uri)" in vm)
    }

    check("SM-12 界面：导入说明写明 SKILL.md 只取提示词、文件选择不限 zip、提示型卡片有导出并走分享") {
        val ui = read("app/src/main/java/com/beichen/polaris/ui/SkillsScreen.kt")
        assertTrue("文件选择接受任意文件", "importLauncher.launch(\"*/*\")" in ui)
        assertTrue("下载地址标签含 SKILL.md", "Zip / SKILL.md 下载地址" in ui)
        assertTrue("说明含 SKILL.md", "SKILL.md" in ui)
        assertTrue("说明写明只取提示词", "只取提示词" in ui)
        assertTrue("说明写明不含脚本不联网", "不含脚本、不联网" in ui)
        assertTrue("说明写明忽略 scripts 与 allowed-tools", "scripts/ 与 allowed-tools 一律忽略" in ui)
        assertTrue("导出按钮调契约", "vm.exportSkillMarkdown(skill.id)" in ui)
        assertTrue("导出用 SKILL.md 文件名分享", "shareMarkdownFile(context, \"SKILL\", md, \"导出 SKILL.md\")" in ui)
        assertTrue("导出按钮只在提示型卡片显示", "if (!skill.isScript)" in ui)
        assertTrue("导出为空给提示", "该技能没有可导出的提示正文" in ui)
    }

    check("SM-13 纯函数：SkillMarkdown 零 Android、零工具注册、无状态不入 AppGraph（AppGraph 仍 56）") {
        val src = read("core/src/main/java/com/beichen/polaris/skill/SkillMarkdown.kt")
        assertTrue("零 Android", "import android." !in src && "android.content" !in src)
        assertTrue("不碰工具注册表", "ToolRegistry" !in src && "ToolCatalog" !in src && "AgentTool" !in src)
        assertTrue("不直接碰文件/SharedPreferences", "java.io.File" !in src && "SharedPreferences" !in src)
        assertTrue("不引 tools 包", "com.beichen.polaris.tools" !in src)
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("无状态转换层不登记单例", "SkillMarkdown" !in graph)
        assertEquals("AppGraph 条目数仍 56", 56, countOf(graph, "name = \""))
    }

    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
