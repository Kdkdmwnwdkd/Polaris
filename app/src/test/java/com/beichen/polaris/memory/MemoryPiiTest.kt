package com.beichen.polaris.memory

import com.beichen.polaris.core.agent.PiiMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneId

/**
 * §11.21.12 第 4 条：记忆导出 / 写入前过 PiiMask。
 *
 * 记忆库里躺着用户口述的卡号、身份证号并不奇怪（「记住我的卡号是…」）。
 * 但导出走系统分享面板离开应用，写进库里也会被界面、图谱、备份、提示词多处取用——
 * 打码不能只靠「发给模型时 PiiMaskedClient 遮一道」。
 *
 * 两条线各钉一组：
 *  - 写入线：[MemoryStore] 的新增 / 编辑 / 读入净化、[MemoryAutoCapture] 抽取；
 *  - 导出线：[MemoryExport] 正文与标签都遮，且不误伤普通数字（订单号 / 时间戳）。
 */
class MemoryPiiTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val zone = ZoneId.of("Asia/Shanghai")

    // Luhn 合法、首数字在 2..6：PiiMask 认的卡号形态
    private val card16 = "4111111111111111"
    private val card19 = "6222021234567890128"
    private val idNum = "110105199003071234"
    private val idX = "11010519900307123X"
    // 不合法样本：Luhn 不过 / 生日不存在 / 位数不足
    private val badLuhn = "4111111111111112"
    private val badBirth = "110105199013071234"

    private fun item(
        id: String,
        content: String,
        kind: String = "note",
        tags: List<String> = emptyList(),
        createdAt: Long = 1_700_000_000_000,
        updatedAt: Long = createdAt,
        salience: Int = 5,
        pinned: Boolean = false,
        invalidAt: Long = 0,
    ) = MemoryItem(
        id = id,
        kind = kind,
        content = content,
        tags = tags,
        createdAt = createdAt,
        updatedAt = updatedAt,
        salience = salience,
        pinned = pinned,
        invalidAt = invalidAt,
    )

    private fun export(items: List<MemoryItem>): String =
        MemoryExport.toMarkdown(items, nowMs = 1_700_000_000_000, zone = zone)

    /* ------------------------------ 导出线 ------------------------------ */

    @Test
    fun `导出遮住正文里的银行卡号与身份证号`() {
        val md = export(
            listOf(
                item("a", "我的卡号是 $card16，别外传"),
                item("b", "额度高的那张是 6222 0212 3456 7890 12? 记不清，先记 $card19"),
                item("c", "身份证 $idNum"),
                item("d", "身份证（X 结尾）$idX"),
            )
        )
        assertFalse("正文不能出现 16 位卡号", md.contains(card16))
        assertFalse("正文不能出现 19 位卡号", md.contains(card19))
        assertFalse("正文不能出现身份证号", md.contains(idNum))
        assertFalse("正文不能出现 X 结尾身份证号", md.contains(idX))
        assertTrue("卡号换成占位符", md.contains(PiiMask.CARD_MASK))
        assertTrue("身份证换成占位符", md.contains(PiiMask.ID_MASK))
        assertTrue("遮了号，别的字要留着", md.contains("我的卡号是") && md.contains("别外传"))
        assertTrue("身份证前后的字也留着", md.contains("身份证（X 结尾）"))
    }

    @Test
    fun `导出遮住带空格和连字符分组的卡号`() {
        val spaced = "6222 0212 3456 7894"
        val dashed = "4111-1111-1111-1111"
        val md = export(listOf(item("a", "账单 $spaced"), item("b", "账单 $dashed")))
        assertFalse("空格分组卡号不能原样导出", md.contains(spaced) || md.contains("6222 0212"))
        assertFalse("连字符分组卡号不能原样导出", md.contains(dashed) || md.contains("4111-1111"))
        assertEquals("两条都换成同一个占位符", 2, Regex(Regex.escape(PiiMask.CARD_MASK)).findAll(md).count())
    }

    @Test
    fun `导出遮住标签里的卡号`() {
        val md = export(listOf(item("a", "正文没号", tags = listOf("常用", "卡$card16"))))
        assertFalse("标签行不能漏卡号", md.contains(card16))
        assertTrue("普通标签保留", md.contains("常用"))
        assertTrue("标签里的卡号换占位符", md.contains("卡${PiiMask.CARD_MASK}"))
    }

    @Test
    fun `导出不误伤普通数字`() {
        val order = "订单号 20261203000001" // 14 位，不在卡号位数区间
        val luhnFail = "订单 $badLuhn" // 16 位但 Luhn 不过
        val badDate = "单号 $badBirth" // 18 位但不是合法出生日期
        val md = export(listOf(item("a", order), item("b", luhnFail), item("c", badDate)))
        assertTrue("14 位订单号原样保留", md.contains(order))
        assertTrue("Luhn 不过的 16 位不遮", md.contains(badLuhn))
        assertTrue("非法日期 18 位不遮", md.contains(badBirth))
        assertFalse("不该出现遮罩", md.contains(PiiMask.CARD_MASK) || md.contains(PiiMask.ID_MASK))
    }

    @Test
    fun `已失效留档的条目导出也要遮`() {
        val md = export(listOf(item("a", "旧卡 $card16", invalidAt = 1_700_100_000_000)))
        assertFalse("失效条目留档也是导出内容", md.contains(card16))
        assertTrue(md.contains(PiiMask.CARD_MASK))
    }

    @Test
    fun `导出打码幂等且不改变其它正文`() {
        val raw = "带 *星号* _下划线_ #井号 `反引号` <script>alert(1)</script> \"引号\" 与 \\反斜杠 $card16 尾巴"
        val first = export(listOf(item("a", raw)))
        val second = export(listOf(item("a", raw)))
        assertEquals("同一份库两次导出结果一致", first, second)
        assertTrue("特殊字符仍逐字保留", first.contains("*星号*") && first.contains("\\反斜杠"))
        assertTrue("卡号后的文字保留", first.contains("尾巴"))
        // 再导出已打码的正文不会二次变化（占位符里没有 16 位数字）
        val masked = first.substringAfter("\n\n", "").trim()
        assertEquals("遮过的文本再遮一次不变", masked, PiiMask.mask(masked))
    }

    /* ------------------------------ 写入线 ------------------------------ */

    @Test
    fun `写入时卡号与身份证打成占位符且落盘文件不含原文`() {
        val dir = tmp.newFolder()
        val s = MemoryStore(dir)
        val a = s.add("我的卡号是 $card16", kind = "fact", tags = listOf("银行卡", "卡$card19"))
        val b = s.add("身份证号 $idNum", kind = "fact")

        assertFalse("内存条目不存卡号", a.content.contains(card16))
        assertTrue("卡号换成占位符", a.content.contains(PiiMask.CARD_MASK))
        assertFalse("标签不存卡号", a.tags.any { it.contains(card19) })
        assertTrue("标签卡号也换成占位符", a.tags.any { it.contains(PiiMask.CARD_MASK) })
        assertFalse("身份证不落原文", b.content.contains(idNum))
        assertTrue(b.content.contains(PiiMask.ID_MASK))

        val onDisk = File(dir, "memory.json").readText()
        assertFalse("磁盘文件不能有卡号原文", onDisk.contains(card16) || onDisk.contains(card19))
        assertFalse("磁盘文件不能有身份证原文", onDisk.contains(idNum))
        assertTrue("磁盘上的是打码版", onDisk.contains("已隐藏"))
    }

    @Test
    fun `写入不误伤普通数字`() {
        val s = MemoryStore(tmp.newFolder())
        val a = s.add("订单 $badLuhn 已发货", kind = "note")
        val b = s.add("门牌号 20261203000001", kind = "fact")
        assertTrue("Luhn 不过的数字原样保留", a.content.contains(badLuhn))
        assertTrue("14 位数字原样保留", b.content.contains("20261203000001"))
    }

    @Test
    fun `打码后的同一张卡号不同分组写法不重复入库`() {
        val s = MemoryStore(tmp.newFolder())
        val first = s.add("我的卡号 6222 0212 3456 7894", kind = "fact")
        assertFalse("先确认这是一张 Luhn 合法的卡", first.content.contains("6222"))
        val outcome = s.addDetailed("我的卡号 6222-0212-3456-7894", kind = "fact")
        assertTrue("应判为重复，实际 $outcome", outcome is AddOutcome.Duplicated)
        assertEquals("只留一条", 1, s.totalSize())
    }

    @Test
    fun `编辑时同样打码`() {
        val dir = tmp.newFolder()
        val s = MemoryStore(dir)
        val a = s.add("喜欢喝美式", kind = "preference")
        assertTrue(s.update(a.id, "卡号是 $card16，保密", 8, listOf("卡$idNum")))

        val updated = s.snapshot().first { it.id == a.id }
        assertFalse("编辑后的正文不存卡号", updated.content.contains(card16))
        assertTrue(updated.content.contains(PiiMask.CARD_MASK))
        assertFalse("编辑后的标签不存身份证", updated.tags.any { it.contains(idNum) })
        assertTrue(updated.tags.any { it.contains(PiiMask.ID_MASK) })

        val onDisk = File(dir, "memory.json").readText()
        assertFalse("编辑后落盘也不含原文", onDisk.contains(card16) || onDisk.contains(idNum))
    }

    @Test
    fun `截断落在卡号中间时仍整段遮住`() {
        val s = MemoryStore(tmp.newFolder())
        // 1990 字前缀 + 16 位卡号 + 尾字 = 2007 字：2000 字上限正好切在卡号第 10 位
        val prefix = "记".repeat(1990)
        val content = s.add(prefix + card16 + "尾", kind = "fact").content
        assertTrue("长度仍按上限截断", content.length <= MemoryStore.MAX_CONTENT_CHARS)
        assertTrue("占位符要完整出现", content.contains(PiiMask.CARD_MASK))
        // 先截断再打码的话，剩下 10 位数字（4111111111）认不出是卡号，原样留在库里
        assertFalse("不能留下半截卡号", content.contains("4111111111"))
    }

    @Test
    fun `旧库文件读入时净化且不因只读改写磁盘`() {
        val dir = tmp.newFolder()
        val legacy = """[{"id":"old","kind":"fact","content":"我的卡号 $card16","tags":["卡$idNum"],"createdAt":1,"updatedAt":1}]"""
        File(dir, "memory.json").writeText(legacy)

        val s = MemoryStore(dir)
        val loaded = s.list().first()
        assertFalse("内存里的旧条目不能还是原文卡号", loaded.content.contains(card16))
        assertTrue(loaded.content.contains(PiiMask.CARD_MASK))
        assertFalse("旧标签也要净化", loaded.tags.any { it.contains(idNum) })
        assertTrue(loaded.tags.any { it.contains(PiiMask.ID_MASK) })
        assertTrue("只打开不写入时磁盘原样不动", File(dir, "memory.json").readText().contains(card16))
    }

    @Test
    fun `恢复备份时净化且回写为打码版`() {
        val dir = tmp.newFolder()
        val s = MemoryStore(dir)
        s.restoreAll(listOf(item("old", "备份里的卡号 $card16", tags = listOf("旧$idNum"))))

        val restored = s.snapshot().first()
        assertFalse("恢复后正文不能含原文", restored.content.contains(card16))
        assertTrue(restored.content.contains(PiiMask.CARD_MASK))
        assertFalse("恢复后标签不能含原文", restored.tags.any { it.contains(idNum) })
        assertTrue(restored.tags.any { it.contains(PiiMask.ID_MASK) })
        assertFalse("恢复落盘也不能含原文", File(dir, "memory.json").readText().contains(card16))
    }

    @Test
    fun `自动抽取的候选在进入存储前就打码`() {
        val captured = MemoryAutoCapture.extract("记住我的卡号是 $card16")
        assertTrue("应抽到一条", captured.isNotEmpty())
        val content = captured.first().content
        assertFalse("抽取结果不能带原卡号", content.contains(card16))
        assertTrue("要换成占位符", content.contains(PiiMask.CARD_MASK))

        // 判重键与库里打码后的条目一致：同一句话再说一遍会被识别为重复
        val s = MemoryStore(tmp.newFolder())
        s.add(content, kind = captured.first().kind)
        assertTrue(
            "打码候选与库内条目判重应命中",
            MemoryAutoCapture.isDuplicate(content, s.activeContents())
        )
    }
}
