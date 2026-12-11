package com.beichen.polaris.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 附件分派判据。
 *
 * 这批规则以前全在 I/O 分支里，一条都跑不到；错法的表现都很安静：
 * PDF 与图片额度不共用 = 上限被绕过（请求体超限，供应商 400）；
 * 大小写没归一 = `.TXT` 被当成不支持；无扩展名文案漏字 = 用户不知道错在哪。
 */
class AttachmentPlanTest {

    private fun route(name: String?, images: Int = 0) = AttachmentPlan.route(name, images)

    // —— 文本类 ——

    @Test
    fun `常见文本扩展名走直读`() {
        listOf("笔记.txt", "说明.md", "data.json", "表.csv", "Main.kt", "run.sh")
            .forEach { assertEquals("$it 应走文本路径", AttachmentRoute.Text, route(it)) }
    }

    @Test
    fun `扩展名大小写不敏感`() {
        assertEquals(AttachmentRoute.Text, route("报告.TXT"))
        assertEquals(AttachmentRoute.Text, route("README.MD"))
        assertEquals(AttachmentRoute.Docx, route("合同.DOCX"))
        assertTrue(route("手册.PDF") is AttachmentRoute.Pdf)
    }

    @Test
    fun `多点文件名取最后一段扩展名`() {
        assertEquals("md", AttachmentPlan.extOf("v1.2.final.md"))
        assertEquals(AttachmentRoute.Text, route("v1.2.final.md"))
        // 反向保证：不是取第一段（否则 extOf 会给 "2.final.md" 之外的东西）
        assertEquals("gz", AttachmentPlan.extOf("backup.tar.gz"))
    }

    @Test
    fun `无扩展名给的是人话而不是空扩展名文案`() {
        val r = route("README")
        assertTrue("应为拒绝：$r", r is AttachmentRoute.Reject)
        val reason = (r as AttachmentRoute.Reject).reason
        assertTrue("要点明缺扩展名：$reason", reason.contains("扩展名"))
        assertTrue("不能出现空扩展名的烂文案：$reason", !reason.contains("暂不支持 . "))
        assertTrue("不能出现「. 文件」：$reason", !reason.contains(". 文件"))
    }

    @Test
    fun `隐藏文件与纯点文件名按无扩展名处理或明确拒绝，不崩`() {
        // ".gitignore" 在 substringAfterLast 下得到 "gitignore"（非空），落到未知扩展名分支
        val r = route(".gitignore")
        assertTrue("应为拒绝：$r", r is AttachmentRoute.Reject)
        assertTrue((r as AttachmentRoute.Reject).reason.contains("gitignore"))
        // 以点结尾：ext 为空 → 走「没有扩展名」
        val tail = route("报告.")
        assertTrue("应以点结尾也算无扩展名：$tail", (tail as AttachmentRoute.Reject).reason.contains("扩展名"))
    }

    // —— PDF 与图片额度 ——

    @Test
    fun `PDF 没选图时渲染满 5 页`() {
        assertEquals(AttachmentRoute.Pdf(pages = 5), route("手册.pdf", images = 0))
    }

    @Test
    fun `PDF 与已选图片共用额度，取剩余`() {
        assertEquals(AttachmentRoute.Pdf(pages = 5), route("a.pdf", images = 3))
        assertEquals(AttachmentRoute.Pdf(pages = 2), route("a.pdf", images = 6))
        assertEquals(AttachmentRoute.Pdf(pages = 1), route("a.pdf", images = 7))
    }

    @Test
    fun `图片额度用满时 PDF 明确拒绝，且说清上限`() {
        val r = route("a.pdf", images = AttachmentIo.MAX_PENDING_IMAGES)
        assertTrue("应为拒绝：$r", r is AttachmentRoute.Reject)
        val reason = (r as AttachmentRoute.Reject).reason
        assertTrue("要说出上限：$reason", reason.contains("${AttachmentIo.MAX_PENDING_IMAGES}"))
        assertTrue("要给出下一步：$reason", reason.contains("移除"))
    }

    @Test
    fun `额度异常（负数或超限）不会算出 0 页或负页`() {
        // 防御：pendingImages 理论上不会超上限，但算错时不能让 pages<=0 流进 PdfRenderer
        assertTrue(route("a.pdf", images = 99) is AttachmentRoute.Reject)
        assertEquals(AttachmentRoute.Pdf(pages = 5), route("a.pdf", images = -3))
    }

    // —— 未知类型 ——

    @Test
    fun `未知扩展名拒绝并带上扩展名与可发清单`() {
        val r = route("安装包.exe")
        assertTrue("应为拒绝：$r", r is AttachmentRoute.Reject)
        val reason = (r as AttachmentRoute.Reject).reason
        assertTrue("要带上用户传的扩展名：$reason", reason.contains(".exe"))
        assertTrue("要给出可发清单：$reason", reason.contains("图片") && reason.contains("PDF"))
    }

    // —— 显示名兜底 ——

    @Test
    fun `查不到显示名时兜底成未命名文件`() {
        assertEquals("未命名文件", AttachmentPlan.displayName(null))
        assertEquals("未命名文件", AttachmentPlan.displayName(""))
        assertEquals("未命名文件", AttachmentPlan.displayName("   "))
        assertEquals("a.txt", AttachmentPlan.displayName("  a.txt  "))
    }

    @Test
    fun `兜底名本身没有扩展名走的是看不出类型`() {
        val r = route(null)
        val reason = (r as AttachmentRoute.Reject).reason
        assertTrue("应提示缺扩展名：$reason", reason.contains("扩展名"))
    }

    // —— 常量 ——

    @Test
    fun `上限常量是产品契约，改动会同时影响文案与请求体积`() {
        assertEquals(5, AttachmentPlan.MAX_PDF_PAGES)
        assertEquals(60_000, AttachmentPlan.MAX_FILE_CHARS)
        assertTrue("文本清单至少要覆盖常见源码与文档", AttachmentPlan.TEXT_EXTENSIONS.containsAll(
            listOf("txt", "md", "json", "csv", "kt", "py", "log")
        ))
    }

    @Test
    fun `自检：分派结果覆盖四种路线，不是永远同一支`() {
        val routes = listOf(
            route("a.txt"), route("b.pdf"), route("c.docx"), route("d.exe")
        )
        assertEquals(4, routes.map { it::class }.toSet().size)
    }
}
