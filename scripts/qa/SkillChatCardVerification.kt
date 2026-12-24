/**
 * §11.17.5 第六格 harness：对话内技能草稿卡（SkillChatCard 纯选择 / 措辞 + ChatScreen / AppScaffold /
 * SkillDraftScreen 接线）。
 *
 * 单测钉纯判定细节；这里钉**端到端与「代码在、接线不在」**：
 *  - 行为：只挑未过期的待收下、多张挑最新、步骤封顶 5 步并报隐藏步数、修订标记、
 *    收下 / 不要 / 过期 / 不在 / 修订版替换原技能的回执文案；
 *  - 接线（读源码）：卡片视图只画数据（不直接调状态机）、ChatScreen 真收集 drafts 并把
 *    accept / dismiss 与回执接上、AppScaffold 把「查看全部」接到技能草稿页、
 *    技能草稿页与对话卡用同一套回执文案。
 */
import com.beichen.polaris.core.agent.SkillChatCard
import com.beichen.polaris.core.agent.SkillDraftBox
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

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun assertNull(msg: String, actual: Any?) {
    if (actual != null) throw AssertionError("$msg：期望 null，实际 $actual")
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

private val t0 = 2_000_000L

private fun d(
    id: Long,
    status: SkillDraftBox.Status = SkillDraftBox.Status.PENDING,
    expiresAt: Long = t0 + 10_000L,
    steps: List<String> = listOf("打开应用【{应用}】", "点击界面上的一个控件", "在输入框里填【{内容}】"),
    revisionOf: Long = 0L
) = SkillDraftBox.Draft(
    id = id,
    title = "做法 $id",
    goal = "目标 $id",
    steps = steps,
    createdAtMs = t0 + id,
    expiresAtMs = expiresAt,
    status = status,
    revisionOf = revisionOf
)

fun main() {
    println("--- 行为 ---")

    check("SC-01 只挑未过期的待收下：空表 / 全是活跃与已停用 → 不出卡") {
        assertNull("空表不出卡", SkillChatCard.of(emptyList(), t0))
        val nonPending = listOf(
            d(1, status = SkillDraftBox.Status.TRIAL),
            d(2, status = SkillDraftBox.Status.COMMON),
            d(3, status = SkillDraftBox.Status.RETIRED)
        )
        assertNull("只有非待收下不出卡", SkillChatCard.of(nonPending, t0))
        val mixed = nonPending + d(4)
        val card = SkillChatCard.of(mixed, t0)
        assertTrue("有未过期待收下就出卡", card != null)
        assertEquals("卡上是待收下那张", 4L, card!!.draft.id)
    }

    check("SC-02 过期边界：到点即过期（不显示），差 1 毫秒仍显示") {
        val one = d(1, expiresAt = t0 + 100L)
        assertTrue("差 1 毫秒要显示", SkillChatCard.of(listOf(one), t0 + 99L) != null)
        assertNull("到点即过期", SkillChatCard.of(listOf(one), t0 + 100L))
        assertNull("过期之后不显示", SkillChatCard.of(listOf(one), t0 + 101L))
    }

    check("SC-03 多张待收下：先给最新起草的，总数只数未过期的") {
        val list = listOf(
            d(1, expiresAt = t0 + 5L),
            d(2, expiresAt = t0 + 900L),
            d(3, expiresAt = t0 + 900L),
            d(4, status = SkillDraftBox.Status.TRIAL)
        )
        val card = SkillChatCard.of(list.reversed(), t0 + 10L)!!
        assertEquals("挑最新起草且未过期的那张（不依赖顺序）", 3L, card.draft.id)
        assertEquals("过期的 1 与活跃的 4 不计进待收下", 2, card.pendingTotal)
        assertEquals("另有 N 张 = 总数 - 1", 1, card.others)
    }

    check("SC-04 步骤封顶 5 步：24 步只画 5 步并报隐藏 19 步；恰好 5 步不报隐藏") {
        val steps = (1..24).map { "第 $it 步" }
        val card = SkillChatCard.of(listOf(d(1, steps = steps)), t0)!!
        assertEquals("卡上最多 5 步", 5, card.steps.size)
        assertEquals("显示前 5 步", steps.take(5), card.steps)
        assertEquals("隐藏 24 - 5 步", 19, card.hiddenSteps)
        val five = SkillChatCard.of(listOf(d(2, steps = (1..5).map { "第 $it 步" })), t0)!!
        assertEquals("恰好 5 步没有隐藏", 0, five.hiddenSteps)
        assertEquals("恰好 5 步全显示", 5, five.steps.size)
    }

    check("SC-05 修订标记与回执：普通说试用、修订版说原做法已换、过期与不在不假装办成") {
        assertTrue("revisionOf>0 是修订版", SkillChatCard.of(listOf(d(1, revisionOf = 9L)), t0)!!.revision)
        assertTrue("普通草稿不是修订版", !SkillChatCard.of(listOf(d(2)), t0)!!.revision)

        val plain = d(3)
        val accepted = SkillDraftBox.Decide.Accepted(plain.copy(status = SkillDraftBox.Status.TRIAL))
        assertEquals("普通草稿收下先说试用", "已收下：先在试用中，办成一次才转常用", SkillChatCard.acceptText(plain, accepted))

        val rev = d(5, revisionOf = 2L)
        val original = d(2, status = SkillDraftBox.Status.COMMON, steps = listOf("新一", "新二", "新三"))
        val revText = SkillChatCard.acceptText(rev, SkillDraftBox.Decide.Accepted(original))
        assertTrue("修订版回执要讲原做法被替换", "原做法" in revText && "换掉" in revText)
        assertTrue("修订版回执不能说先在试用中", "先在试用中" !in revText)

        val promoted = rev.copy(status = SkillDraftBox.Status.TRIAL, revisionOf = 0L)
        assertEquals(
            "原技能不在时修订版自己转试用",
            "已收下：先在试用中，办成一次才转常用",
            SkillChatCard.acceptText(rev, SkillDraftBox.Decide.Accepted(promoted))
        )
        assertEquals("过期单说过期", "已超过 30 天，这张草稿过期了", SkillChatCard.acceptText(plain, SkillDraftBox.Decide.Expired(plain)))
        assertEquals("找不到说不在了", "这张草稿已经不在了", SkillChatCard.acceptText(plain, SkillDraftBox.Decide.Missing))
        assertEquals("不要：撤下回执", "已不要：这张草稿撤下了", SkillChatCard.dismissText(SkillDraftBox.Decide.Dismissed(plain)))
        assertEquals("不要：过期单说过期", "已超过 30 天，这张草稿过期了", SkillChatCard.dismissText(SkillDraftBox.Decide.Expired(plain)))
        assertEquals("不要：找不到说不在了", "这张草稿已经不在了", SkillChatCard.dismissText(SkillDraftBox.Decide.Missing))
    }

    println("--- 接线（读源码） ---")

    check("SC-06 卡片视图只画数据：三按钮 + 修订 / 隐藏步 / 另有张数；不直接调状态机") {
        val view = read("app/src/main/java/com/beichen/polaris/ui/SkillChatCardView.kt")
        assertTrue("接收纯数据 Card", "card: SkillChatCard.Card" in view)
        assertTrue("有收下回调", "onAccept" in view)
        assertTrue("有不要回调", "onDismiss" in view)
        assertTrue("有查看全部回调", "onOpenAll" in view)
        assertTrue("有收下按钮", "\"收下\"" in view)
        assertTrue("有不要按钮", "\"不要\"" in view)
        assertTrue("有查看全部按钮", "\"查看全部\"" in view)
        assertTrue("修订版单独标题", "card.revision" in view)
        assertTrue("隐藏步数有说明", "card.hiddenSteps" in view)
        assertTrue("另有待收下有说明", "card.others" in view)
        assertEquals("视图不直接调状态机（accept / dismiss 在宿主）", 0, countOf(view, "SkillDraftBox."))
        assertEquals("视图不持视图模型", 0, countOf(view, "ChatViewModel"))
    }

    check("SC-07 ChatScreen 真接线：收集 drafts、挑卡、收下 / 不要并回执、查看全部传下去") {
        val screen = read("app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt")
        assertTrue("有 onOpenSkillDrafts 入参", "onOpenSkillDrafts: () -> Unit" in screen)
        assertTrue("收集草稿列表", "SkillDraftBox.drafts.collectAsStateWithLifecycle()" in screen)
        assertTrue("用纯逻辑挑卡", "SkillChatCard.of(" in screen)
        assertTrue("渲染卡片视图", "SkillChatCardView(" in screen)
        assertTrue("收下真调状态机", "SkillDraftBox.accept(card.draft.id" in screen)
        assertTrue("不要真调状态机", "SkillDraftBox.dismiss(card.draft.id" in screen)
        assertTrue("收下回执走纯逻辑", "SkillChatCard.acceptText(card.draft, r)" in screen)
        assertTrue("不要回执走纯逻辑", "SkillChatCard.dismissText(r)" in screen)
        assertTrue("查看全部接回调", "onOpenAll = onOpenSkillDrafts" in screen)
    }

    check("SC-08 AppScaffold 把「查看全部」接到技能草稿页") {
        val sc = read("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt")
        assertTrue(
            "导航到 SKILL_DRAFTS",
            "onOpenSkillDrafts = { onNavigate(AppDest.SKILL_DRAFTS) }" in sc
        )
        assertTrue("草稿页路由仍挂在 SKILL_DRAFTS 分支", "AppDest.SKILL_DRAFTS -> SkillDraftScreen()" in sc)
    }

    check("SC-09 技能草稿页与对话卡共用同一套回执文案（修订版不再说成试用）") {
        val page = read("app/src/main/java/com/beichen/polaris/ui/SkillDraftScreen.kt")
        assertTrue("收下回执走共享函数", "SkillChatCard.acceptText(d, r)" in page)
        assertTrue("不要回执走共享函数", "SkillChatCard.dismissText(r)" in page)
        assertTrue("页面不再自写「已收下：先在试用中」硬编码", "\"已收下：先在试用中，办成一次才转常用\"" !in page)
    }

    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
