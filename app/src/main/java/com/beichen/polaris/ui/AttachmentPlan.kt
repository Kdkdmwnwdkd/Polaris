package com.beichen.polaris.ui

/**
 * 附件分派：一个文件名 + 当前待发图数 → 该走哪条路。
 *
 * 拆出来的理由不是行数，是**这三条规则以前混在 I/O 里，一条都测不到**：
 *
 * 1. **额度共用**。PDF 一次最多渲染 5 页，但这 5 页与已选的图片用的是同一个 8 张额度。
 *    以前 `room` 是在 PDF 分支里现算的，作者知道要共用；后来任何人加第四条「转图」路径
 *    （比如 HEIC、PPTX）都会顺手再写一遍 `minOf(MAX_PDF_PAGES, ...)` 或者干脆忘了
 *    ——「先选 8 张图，再发一个 5 页 PDF」就能突破上限的 bug 会原样复现。
 * 2. **拒绝要有话说**。没有扩展名时旧文案是「暂不支持 . 文件；当前可发：图片、PDF…」
 *    ——一个点加一个空格，用户不知道自己哪里做错了。这类文案没有任何测试拦着，
 *    改一次烂一次。
 * 3. **大小写与多点文件名**。`报告.TXT` 必须进文本路径，`v1.2.final.md` 必须取 `md`
 *    而不是 `2.final.md`。以前靠 `substringAfterLast('.')` 顺手正确，没人写下来。
 *
 * 这里零 Android（只碰字符串与 Int），所以上面三条都能在 JVM 里真跑。
 * 执行侧（真正解码、渲染、读 zip）仍在 [AttachmentIo]，本类只管「该怎么处理」。
 */
sealed interface AttachmentRoute {
    /** PDF：渲染成图片走多模态；[pages] 已按「上限」与「剩余额度」取小，必 ≥ 1。 */
    data class Pdf(val pages: Int) : AttachmentRoute

    /** DOCX：解包抽正文。 */
    data object Docx : AttachmentRoute

    /** 文本类：直读，读取侧按 [AttachmentPlan.MAX_FILE_CHARS] 截断。 */
    data object Text : AttachmentRoute

    /** 其余：明确拒绝，[reason] 直接上屏，必须是一句人话。 */
    data class Reject(val reason: String) : AttachmentRoute
}

object AttachmentPlan {

    /** PDF 最多渲染页数（首页几页通常已够模型读懂主旨）。 */
    const val MAX_PDF_PAGES = 5

    /** 单个文本附件最多取用的字符数（防超长文件撑爆上下文）。 */
    const val MAX_FILE_CHARS = 60_000

    /** 按扩展名识别的文本类文件（直读文本路径）。 */
    val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "json", "csv", "tsv", "log", "xml", "html", "htm",
        "yaml", "yml", "ini", "conf", "cfg", "properties", "toml", "sql",
        "kt", "java", "py", "js", "ts", "sh", "gradle", "c", "cpp", "h", "rs", "go",
        "rb", "php", "bat"
    )

    /**
     * 系统查不到显示名时的兜底名。
     *
     * 空串也算查不到：某些内容提供方会返回 `""` 而不是 null，直接拿去取扩展名会得到
     * 空串，落进「不支持」——用户看到的是「未命名文件都不让发」。
     */
    fun displayName(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() } ?: "未命名文件"

    /** 扩展名（小写、不含点）；无扩展名返回空串。 */
    fun extOf(fileName: String?): String =
        fileName?.substringAfterLast('.', "")?.trim()?.lowercase().orEmpty()

    /**
     * 决定这份附件怎么处理。
     *
     * @param fileName 显示名（可为 null，内部会兜底成「未命名文件」）
     * @param pendingImages 当前已选待发图片数，用于算 PDF 还能渲染几页
     */
    fun route(fileName: String?, pendingImages: Int): AttachmentRoute {
        val ext = extOf(fileName)
        return when {
            ext.isEmpty() -> AttachmentRoute.Reject(
                "看不出这是什么类型的文件（没有扩展名），请确认文件名后重试"
            )

            ext == "pdf" -> {
                val room = (AttachmentIo.MAX_PENDING_IMAGES - pendingImages).coerceAtLeast(0)
                if (room == 0) {
                    AttachmentRoute.Reject(
                        "最多同时发 ${AttachmentIo.MAX_PENDING_IMAGES} 张图片，请先移除几张"
                    )
                } else {
                    AttachmentRoute.Pdf(pages = minOf(MAX_PDF_PAGES, room))
                }
            }

            ext == "docx" -> AttachmentRoute.Docx

            ext in TEXT_EXTENSIONS -> AttachmentRoute.Text

            else -> AttachmentRoute.Reject(
                "暂不支持 .$ext 文件；当前可发：图片、PDF、DOCX、" +
                    "以及 txt/md/json/csv 等文本类文件"
            )
        }
    }
}
