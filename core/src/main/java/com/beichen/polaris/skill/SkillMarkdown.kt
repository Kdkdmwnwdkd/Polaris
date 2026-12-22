package com.beichen.polaris.skill

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Agent Skills 开放标准（`SKILL.md`）与北辰提示词型技能之间的纯函数转换层（§11.21.12 第 3 条）。
 *
 * ## 为什么单独一层
 *
 * 生态里已经有一批现成的 `SKILL.md`（YAML frontmatter：`name` / `description` + Markdown 正文，
 * 可选 `scripts/`、`references/`、`assets/`），技能中心目前只吃自家 `skill.json` zip。
 * 这一层只做**文本 / 字节**两件事：
 *
 *  - [parse]：标准文档 → [Doc]（[name] 校成 1–64 位小写字母数字连字符；[description] 超 1024
 *    截断并标 `descriptionTruncated`；正文保留）；
 *  - [export] / [build]：提示词型技能 → 标准 `SKILL.md`（反向生成 frontmatter，引号与换行转义）。
 *
 * ## 只导提示型是口径，不是选项
 *
 * [export] 遇到 `entry` 非空（脚本型技能）直接返回 null；[toZipBytes] 生成的包里**只有**
 * `skill.json`（`entry` 缺省、`tools=[]`、`net_hosts=[]`）与 `prompt.md`（description + 正文）。
 * 外部文档的 `scripts/`、`allowed-tools`、`metadata` 一律不落盘、不授权——不是「读进来再过滤」，
 * 是**结构上没有位置**放脚本与工具授权。落盘后仍走 [ImportedSkillRepository.installZip] 的
 * 强制降权（trust=imported、撤销旧授权），与其它导入包同一道闸。
 *
 * ## YAML 只解析子集，不引 YAML 库
 *
 * 零新增依赖是硬约束。这里只支持标准 `SKILL.md` 实际会写的形态：`key: value`、
 * 单 / 双引号字符串（含 `\"` `\\` `\n` `\t` `\r` `\/`、单引号的 `''`）、`|` / `>` 块标量
 * （带 `-` / `+` chomping）、` #` 行尾注释、未知键整块跳过。不解析锚点 / 别名 / 流式集合——
 * 那些东西在技能文档里没有正当用途，遇到就当未知键忽略。
 *
 * 零 Android、零依赖（只用 stdlib + kotlinx.serialization 写 `skill.json`），JVM 可直接断言。
 */
object SkillMarkdown {

    /** 标准 `name` 的长度上限（1–64）。 */
    const val NAME_MAX: Int = 64

    /** 标准 `description` 的字符上限；超了截断并提示。 */
    const val DESCRIPTION_MAX: Int = 1024

    /**
     * 单份 SKILL.md 文本的字数上限（256KB，与 `ImportedSkillRepository` 读元数据同一口径）。
     * 8MB 的 zip 里塞一个 20MB 的 SKILL.md 不能在解析阶段先把内存吃光。
     */
    const val MAX_DOC_BYTES: Int = 256 * 1024

    /** 标准 frontmatter 的围栏。 */
    private const val FENCE: String = "---"

    /** 校验用：小写字母 / 数字，连字符只作分隔（不以 - 起止、不连续）。 */
    private val NAME_PATTERN = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")

    private val prettyJson = Json { prettyPrint = true }

    /** 一份解析后的标准技能文档：frontmatter 的两个必填字段 + Markdown 正文。 */
    data class Doc(val name: String, val description: String, val body: String)

    /** [parse] 的结果：要么给出 [Doc]，要么给出人话理由。 */
    sealed class Parsed {
        data class Ok(
            val doc: Doc,
            /** description 超过 [DESCRIPTION_MAX] 被截断（调用方据此在导入提示里说明）。 */
            val descriptionTruncated: Boolean = false
        ) : Parsed()

        data class Bad(val reason: String) : Parsed()
    }

    /** 标准 `name` 是否合规：1–64 位、小写字母数字、连字符分隔。 */
    fun validName(name: String): Boolean =
        name.length in 1..NAME_MAX && NAME_PATTERN.matches(name)

    /**
     * 把 `SKILL.md` 文本解析成 [Doc]。
     *
     * 容忍 BOM / CRLF / CR、前导空行、未知 frontmatter 键与缩进块（`metadata`、`allowed-tools`
     * 的列表等整块忽略）；`name` 缺失或不合规、`description` 缺失、正文为空都**拒收**并给理由。
     * 未来版本允许 `description` 空吗？不——标准里它写「做什么 + 何时用」，空着等于没写。
     */
    fun parse(text: String): Parsed {
        if (text.length > MAX_DOC_BYTES) {
            return Parsed.Bad("SKILL.md 超过 ${MAX_DOC_BYTES / 1024}KB 上限")
        }
        val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        var start = 0
        while (start < lines.size && lines[start].isBlank()) start++
        if (start >= lines.size || lines[start].trim() != FENCE) {
            return Parsed.Bad("缺少 YAML frontmatter：第一行应为 $FENCE")
        }
        var end = -1
        for (i in start + 1 until lines.size) {
            val t = lines[i].trim()
            if (t == FENCE || t == "...") {
                end = i
                break
            }
        }
        if (end < 0) return Parsed.Bad("YAML frontmatter 未闭合：找不到结束行 $FENCE")

        val fields = parseFields(lines.subList(start + 1, end))
        val rawName = fields["name"]?.trim().orEmpty()
        if (rawName.isEmpty()) return Parsed.Bad("frontmatter 缺少 name")
        if (!validName(rawName)) {
            return Parsed.Bad("name 不合规：$rawName（只收 1–64 个小写字母、数字、连字符）")
        }
        val rawDesc = fields["description"]?.trim().orEmpty()
        if (rawDesc.isEmpty()) return Parsed.Bad("frontmatter 缺少 description")
        val truncated = rawDesc.length > DESCRIPTION_MAX
        val desc = clipDescription(rawDesc)
        val body = lines.subList(end + 1, lines.size).joinToString("\n").trim()
        if (body.isEmpty()) return Parsed.Bad("正文为空：SKILL.md 只有 frontmatter 没有指令")
        return Parsed.Ok(Doc(rawName, desc, body), truncated)
    }

    /**
     * 由技能名派生标准 `name`（slug）：只留小写字母与数字，其余折成一个连字符，截到 64。
     *
     * 我们的技能显示名常是中文（「示例·打招呼」），不符合标准；这时退回 [fallback]（技能 id，
     * 如 `com.example.demo.greet` → `com-example-demo-greet`），仍为空才用 `skill`。
     * 已经是合规 name 的（如 `my-skill`）原样返回——往返一致的前提。
     */
    fun slugOf(name: String, fallback: String = ""): String {
        val fromName = slugify(name)
        if (fromName.isNotEmpty()) return fromName
        val fromFallback = slugify(fallback)
        if (fromFallback.isNotEmpty()) return fromFallback
        return "skill"
    }

    /** 把 description 与正文拼成我们的「提示正文」（description 空时只给正文）。 */
    fun promptOf(description: String, body: String): String {
        val d = description.trim()
        val b = body.trim()
        return if (d.isEmpty()) b else "$d\n\n$b"
    }

    /**
     * [promptOf] 的反向：从提示正文里剥掉前面那段 description。
     *
     * 只认「整段相等」或「description 后跟空行」两种形态，其余原样返回——宁可多留一段字，
     * 不能把正文开头一句碰巧像 description 的话切掉。
     */
    fun bodyOf(description: String, prompt: String): String {
        val d = description.trim()
        val p = prompt.trim()
        if (d.isEmpty()) return p
        if (p == d) return ""
        val prefix = "$d\n\n"
        if (p.startsWith(prefix)) return p.substring(prefix.length).trim()
        return p
    }

    /**
     * 提示词型技能 → 标准 `SKILL.md` 文本；脚本型 / 空正文返回 null。
     *
     * @param prompt 我们存的「提示正文」（可能是 description + 正文，内部会走 [bodyOf] 剥前缀）
     * @param entry 技能 manifest 的脚本入口；非空 = 脚本型，一律不导
     * @param id 派生 slug 时的兜底（技能名是纯中文时用）
     */
    fun export(
        name: String,
        description: String,
        prompt: String,
        entry: String?,
        id: String = ""
    ): String? {
        if (!entry.isNullOrBlank()) return null
        val desc0 = clipDescription(description.trim())
        val body = bodyOf(desc0, prompt).trim()
        if (body.isEmpty()) return null
        val desc = desc0.ifEmpty { clipDescription(firstLine(body)) }
        if (desc.isEmpty()) return null
        return build(slugOf(name, id), desc, body)
    }

    /**
     * 生成标准 `SKILL.md` 文本（frontmatter + 空行 + 正文）。
     *
     * `name` 必须已合规（[export] 会先过 [slugOf]）；description 用双引号包裹并转义，
     * 所以冒号、引号、中文、换行都不会撑破 YAML。
     */
    fun build(name: String, description: String, body: String): String {
        require(validName(name)) { "name 不合规：$name" }
        return "$FENCE\nname: $name\ndescription: ${quote(description.trim())}\n$FENCE\n\n${body.trim()}\n"
    }

    /** 字节是不是 zip（`PK\u0003\u0004`）——决定按技能包还是按 SKILL.md 文本处理。 */
    fun looksLikeZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()

    /**
     * 从输入字节里取出 `SKILL.md` 文本：
     *  - 非 zip → 整体当 UTF-8 文本（用户从本机选的单个 `SKILL.md`）；
     *  - zip → 只读条目名等于 `SKILL.md` 或以 `/SKILL.md` 结尾的那一份（目录形态打包），
     *    `scripts/`、`references/`、`assets/`、入口脚本一律不读；单条上限 [MAX_DOC_BYTES]，
     *    边读边计数，超了立刻中止。
     *
     * 找不到返回 null（调用方当「zip 内未找到 SKILL.md」报错）。zip 损坏会抛 IOException。
     */
    fun extractDocument(bytes: ByteArray): String? {
        if (!looksLikeZip(bytes)) return String(bytes, Charsets.UTF_8)
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val isSkillMd = !entry.isDirectory &&
                    (entry.name == "SKILL.md" || entry.name.endsWith("/SKILL.md"))
                if (isSkillMd) {
                    if (entry.size > MAX_DOC_BYTES) {
                        throw IllegalArgumentException("zip 内 SKILL.md 超过 ${MAX_DOC_BYTES / 1024}KB 上限")
                    }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8 * 1024)
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        if (out.size() + n > MAX_DOC_BYTES) {
                            throw IllegalArgumentException("zip 内 SKILL.md 超过 ${MAX_DOC_BYTES / 1024}KB 上限")
                        }
                        out.write(buf, 0, n)
                    }
                    return out.toByteArray().toString(Charsets.UTF_8)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return null
    }

    /**
     * 把解析后的文档打成一个只含提示词的技能包（供 [ImportedSkillRepository.installZip] 落盘）。
     *
     * 包里固定只有两项：`skill.json`（id/name 都是标准 name、description、prompt=description+正文、
     * `tools=[]`、trust=imported）与 `prompt.md`（同一段提示正文；`SkillLoader.readImportedBody`
     * 优先读它，模型拿到的是完整指令）。不写 `SKILL.md`：标准文档的 frontmatter 不是给模型的指令。
     */
    fun toZipBytes(doc: Doc): ByteArray {
        val prompt = promptOf(doc.description, doc.body)
        val manifest = buildJsonObject {
            put("id", doc.name)
            put("name", doc.name)
            put("version", "1.0.0")
            put("description", doc.description)
            put("prompt", prompt)
            put("tools", buildJsonArray { })
            put("trust", "imported")
        }
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("skill.json"))
            zos.write(prettyJson.encodeToString(JsonObject.serializer(), manifest).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("prompt.md"))
            zos.write(prompt.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    // ———————————————————————————— 内部 ————————————————————————————

    private fun clipDescription(s: String): String =
        if (s.length <= DESCRIPTION_MAX) s else s.take(DESCRIPTION_MAX - 1) + "…"

    private fun firstLine(body: String): String =
        body.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    private fun slugify(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw.lowercase()) {
            if (ch in 'a'..'z' || ch in '0'..'9') {
                sb.append(ch)
            } else if (sb.isNotEmpty() && sb[sb.length - 1] != '-') {
                sb.append('-')
            }
        }
        var s = sb.toString().trim('-')
        if (s.length > NAME_MAX) s = s.take(NAME_MAX).trimEnd('-')
        return s
    }

    /** 双引号 YAML 标量：`\` / `"` / 换行 / 制表符转义，其余控制字符降成空格。 */
    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(' ') else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /**
     * frontmatter 行 → 只含 `name` / `description` 的映射。
     *
     * 顶格 `key:` 才起新键；缩进行属于上一个键。非目标键（`license`、`metadata`、`allowed-tools`…）
     * 连同它的缩进块整块跳过，**不解析也不保留**——尤其 `allowed-tools` 绝不能变成我们的工具授权。
     */
    private fun parseFields(lines: List<String>): Map<String, String> {
        val out = HashMap<String, String>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank() || line.trimStart().startsWith("#")) {
                i++
                continue
            }
            if (line.startsWith(" ") || line.startsWith("\t")) {
                i++
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                i++
                continue
            }
            val key = line.substring(0, colon).trim()
            val rest = line.substring(colon + 1)
            if (key != "name" && key != "description") {
                i++
                while (i < lines.size) {
                    val l = lines[i]
                    if (l.isBlank() || l.startsWith(" ") || l.startsWith("\t")) i++ else break
                }
                continue
            }
            val t = rest.trim()
            when {
                t.startsWith("|") || t.startsWith(">") -> {
                    val (v, next) = readBlock(lines, i + 1, t)
                    out[key] = v
                    i = next
                }
                t.startsWith("\"") || t.startsWith("'") -> {
                    val (v, next) = readQuoted(lines, i, rest, t[0])
                    out[key] = v
                    i = next
                }
                else -> {
                    // plain 标量：值里的冒号全部保留（只以第一个冒号分键值）；缩进续行按空格拼上
                    val sb = StringBuilder(stripComment(t))
                    var next = i + 1
                    while (next < lines.size) {
                        val l = lines[next]
                        if (l.isBlank() || (!l.startsWith(" ") && !l.startsWith("\t"))) break
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(stripComment(l.trim()))
                        next++
                    }
                    out[key] = sb.toString()
                    i = next
                }
            }
        }
        return out
    }

    /** 去掉 plain 标量的行尾注释：` #` 起（`C#` 这类无前空格的 # 是值的一部分）。 */
    private fun stripComment(v: String): String {
        var cut = -1
        for (i in 1 until v.length) {
            if (v[i] == '#' && v[i - 1] == ' ') {
                cut = i
                break
            }
        }
        val s = if (cut >= 0) v.substring(0, cut) else v
        return s.trim()
    }

    /** 引号标量：支持跨行（直到闭合引号）；双引号解转义，单引号 `''` → `'`。 */
    private fun readQuoted(
        lines: List<String>,
        startLine: Int,
        initialRest: String,
        quote: Char
    ): Pair<String, Int> {
        val sb = StringBuilder()
        var lineIdx = startLine
        var chunk = initialRest.trimStart()
        var pos = 1 // 跳过开引号
        while (true) {
            var closed = false
            while (pos < chunk.length) {
                val c = chunk[pos]
                if (quote == '"' && c == '\\' && pos + 1 < chunk.length) {
                    val e = chunk[pos + 1]
                    sb.append(
                        when (e) {
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            '"' -> '"'
                            '\\' -> '\\'
                            '/' -> '/'
                            else -> e
                        }
                    )
                    pos += 2
                    continue
                }
                if (c == quote) {
                    if (quote == '\'' && pos + 1 < chunk.length && chunk[pos + 1] == '\'') {
                        sb.append('\'')
                        pos += 2
                        continue
                    }
                    closed = true
                    break
                }
                sb.append(c)
                pos++
            }
            if (closed) break
            lineIdx++
            if (lineIdx >= lines.size) break
            sb.append('\n')
            chunk = lines[lineIdx].trim()
            pos = 0
        }
        return sb.toString() to (lineIdx + 1)
    }

    /** 块标量：`|` 保换行、`>` 折叠；`+` 保留尾空行、`-` 去掉、缺省留一个换行。 */
    private fun readBlock(lines: List<String>, startLine: Int, header: String): Pair<String, Int> {
        val folded = header.startsWith(">")
        val keep = when {
            header.contains('+') -> 2
            header.contains('-') -> 0
            else -> 1
        }
        var i = startLine
        var indent = -1
        val raw = ArrayList<String>()
        while (i < lines.size) {
            val l = lines[i]
            if (l.isBlank()) {
                raw.add("")
                i++
                continue
            }
            val lead = l.takeWhile { it == ' ' || it == '\t' }.length
            if (lead == 0) break
            if (indent < 0) indent = lead
            raw.add(if (l.length >= indent) l.substring(indent) else "")
            i++
        }
        var trailing = 0
        while (raw.isNotEmpty() && raw.last().isEmpty()) {
            raw.removeAt(raw.size - 1)
            trailing++
        }
        val content = if (folded) {
            val sb = StringBuilder()
            for (idx in raw.indices) {
                val l = raw[idx]
                if (l.isEmpty()) {
                    sb.append('\n')
                    continue
                }
                if (idx > 0 && raw[idx - 1].isNotEmpty() && sb.isNotEmpty() && sb[sb.length - 1] != '\n') {
                    sb.append(' ')
                }
                sb.append(l)
            }
            sb.toString()
        } else {
            raw.joinToString("\n")
        }
        val suffix = when (keep) {
            0 -> ""
            2 -> "\n".repeat(1 + trailing)
            else -> if (content.isEmpty()) "" else "\n"
        }
        return (content + suffix) to i
    }
}
