/**
 * §11.17.5 第七格 harness：模型润色 /「改一改」（SkillPolish 纯逻辑 + SkillDraftBox.revise + 接线）。
 *
 * 单测钉细节；这里钉**端到端与「代码在、接线不在」**：
 *  - 行为：提示词先打码、解析约定格式、无标题 / 无步骤拒绝、输出再打码去重封顶、
 *    与现有一致说 Same、applyText 六种结果分开说、revise 只动待收下且落盘；
 *  - 接线（读源码）：对话卡与草稿页都有「改一改」并打开弹窗、弹窗只经 revise 落地、
 *    生产 runner 读任务档案 / 本地档不调 / 取消原样抛、无新工具与新单例。
 */
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.PiiMask
import com.beichen.polaris.core.agent.SkillDraft
import com.beichen.polaris.core.agent.SkillDraftBox
import com.beichen.polaris.core.agent.SkillPolish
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

private const val CARD = "6222020200000005"
private const val ID = "110101199001010015"
private const val T0 = 3_000_000L

private fun draft(
    title: String = "退单",
    steps: List<String> = listOf("打开应用【{应用}】", "点击界面上的一个控件", "在输入框里填【{内容}】")
) = SkillDraftBox.Draft(
    id = 1L,
    title = title,
    goal = "把订单退了",
    steps = steps,
    createdAtMs = T0,
    expiresAtMs = T0 + SkillDraft.TTL_MS
)

fun main() {
    println("--- 行为 ---")

    check("SP-01 messages：两条消息、系统提示固定；输入先打码；留空要求换默认口径") {
        val msgs = SkillPolish.messages(
            "退单 $CARD",
            "退掉 ￥89 「张三」的单",
            listOf("打开应用【{应用}】", "在输入框里填【{内容}】"),
            ""
        )
        assertEquals("两条", 2, msgs.size)
        assertTrue("第一条是 SystemMessage", msgs[0] is SystemMessage)
        assertEquals("系统提示", SkillPolish.SYSTEM_PROMPT, (msgs[0] as SystemMessage).content)
        assertTrue("第二条是 UserMessage", msgs[1] is UserMessage)
        val body = (msgs[1] as UserMessage).content
        assertTrue("卡号被遮", PiiMask.CARD_MASK in body)
        assertTrue("卡号原文不在", CARD !in body)
        assertTrue("金额遮成占位符", "{金额}" in body)
        assertTrue("引号值遮成占位符", "{值}" in body)
        assertTrue("留空换默认口径", SkillPolish.DEFAULT_ASK in body)
        assertTrue("步骤带编号", "1. 打开应用【{应用}】" in body)
        val custom = (SkillPolish.messages("标题", "", listOf("点A"), "把身份证 $ID 删掉").get(1) as UserMessage).content
        assertTrue("自定义要求也打码", ID !in custom && PiiMask.ID_MASK in custom)
        val capped = (SkillPolish.messages("t", "", (1..30).map { "第 $it 步" }, "").get(1) as UserMessage).content
        assertTrue("步骤封顶 24", "24. 第 24 步" in capped && "25. 第 25 步" !in capped)
    }

    check("SP-02 rewrite：约定格式与 markdown 变体可解析；无标题 / 无步骤 / 步骤小标题拒绝") {
        val r = SkillPolish.rewrite(
            "```\n**标题：** 快速退单\n- 打开应用【{应用}】\n1、点订单\n2) 申请退款\n**3.** 确认提交\n说明：照做。\n```",
            "退单",
            draft().steps
        )
        assertTrue("应解析成功：$r", r is SkillPolish.Rewrite.Changed)
        r as SkillPolish.Rewrite.Changed
        assertEquals("标题", "快速退单", r.title)
        assertEquals("四步", listOf("打开应用【{应用}】", "点订单", "申请退款", "确认提交"), r.steps)
        assertTrue("整段散文拒绝", SkillPolish.rewrite("好的，我帮你改好了：先打开应用再点订单。", "退单", draft().steps) is SkillPolish.Rewrite.Rejected)
        assertTrue("只有标题拒绝", SkillPolish.rewrite("标题：快速退单\n照这个做。", "退单", draft().steps) is SkillPolish.Rewrite.Rejected)
        assertTrue("步骤小标题不当标题", SkillPolish.rewrite("## 步骤\n1. 打开应用【{应用}】", "退单", draft().steps) is SkillPolish.Rewrite.Rejected)
        assertTrue("空回复拒绝", SkillPolish.rewrite("   ", "退单", draft().steps) is SkillPolish.Rewrite.Rejected)
    }

    check("SP-03 rewrite：输出再打码、去重、封顶 24；与现有一致返回 Same") {
        val r = SkillPolish.rewrite(
            "标题：退单 $CARD\n1. 在「张三」那里付 ￥89\n2. 订单 12345678\n3. 在「张三」那里付 ￥89\n4. 把 $ID 发过去",
            "退单",
            draft().steps
        )
        assertTrue("应解析成功", r is SkillPolish.Rewrite.Changed)
        r as SkillPolish.Rewrite.Changed
        assertTrue("标题卡号被遮", CARD !in r.title && PiiMask.CARD_MASK in r.title)
        assertEquals("重复步骤合并", 3, r.steps.size)
        assertTrue("引号值 / 金额被遮", "{值}" in r.steps[0] && "{金额}" in r.steps[0] && "张三" !in r.steps[0])
        assertTrue("长数字被遮", "{数字}" in r.steps[1] && "12345678" !in r.steps[1])
        assertTrue("身份证被遮", PiiMask.ID_MASK in r.steps[2])
        val many = SkillPolish.rewrite("标题：新\n" + (1..30).joinToString("\n") { "$it. 第 $it 步" }, "退单", draft().steps)
        assertEquals("步骤封顶 24", SkillDraft.MAX_STEPS, (many as SkillPolish.Rewrite.Changed).steps.size)

        val same = SkillPolish.rewrite(
            "标题：退单\n1.  打开应用【{应用}】\n2. 点击界面上的一个控件\n3. 在输入框里填【{内容}】",
            "退单",
            draft().steps
        )
        assertEquals("空白折叠后一致 → Same", SkillPolish.Rewrite.Same, same)
        val titleOnly = SkillPolish.rewrite(
            "标题：退款\n1. 打开应用【{应用}】\n2. 点击界面上的一个控件\n3. 在输入框里填【{内容}】",
            "退单",
            draft().steps
        )
        assertTrue("只改标题 → Changed", titleOnly is SkillPolish.Rewrite.Changed)
    }

    check("SP-04 applyText：六种 revise 结果六句话，不假装改过") {
        val d = draft()
        val texts = listOf(
            SkillPolish.applyText(SkillDraftBox.Revise.Revised(d)),
            SkillPolish.applyText(SkillDraftBox.Revise.Unchanged(d)),
            SkillPolish.applyText(SkillDraftBox.Revise.Expired(d)),
            SkillPolish.applyText(SkillDraftBox.Revise.NotPending(d)),
            SkillPolish.applyText(SkillDraftBox.Revise.Invalid),
            SkillPolish.applyText(SkillDraftBox.Revise.Missing)
        )
        assertEquals("六句互不相同", 6, texts.toSet().size)
        assertTrue("改成后仍是待收下", "待收下" in texts[0] && "收下" in texts[0])
        assertTrue("未变化说实话", "没有可改" in texts[1])
        assertTrue("过期说过期", "过期" in texts[2])
        assertTrue("已收下说不能再改", "不能再改" in texts[3])
        assertTrue("不完整说不完整", "不完整" in texts[4])
        assertTrue("不在了说不在了", "不在了" in texts[5])
    }

    check("SP-05 SkillDraftBox.revise：只改待收下、其它字段与过期时刻不动；六种结果分得清") {
        SkillDraftBox.reset()
        try {
            val d = (SkillDraftBox.offer("退单", "在京东退单", listOf("点A", "点B"), T0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
            val r = SkillDraftBox.revise(d.id, "退款 $CARD", listOf("点A", "点A", "付 ￥89", "点C"), T0 + 1)
            assertTrue("应 Revised", r is SkillDraftBox.Revise.Revised)
            val u = (r as SkillDraftBox.Revise.Revised).draft
            assertEquals("id 不变", d.id, u.id)
            assertEquals("目标不变", d.goal, u.goal)
            assertEquals("起草时刻不变", d.createdAtMs, u.createdAtMs)
            assertEquals("过期时刻不变", d.expiresAtMs, u.expiresAtMs)
            assertEquals("仍待收下", SkillDraftBox.Status.PENDING, u.status)
            assertEquals("App 不变", d.appPkg, u.appPkg)
            assertEquals("修订指针不变", d.revisionOf, u.revisionOf)
            assertTrue("标题打码", PiiMask.CARD_MASK in u.title && CARD !in u.title)
            assertEquals("步骤去重打码", listOf("点A", "付 {金额}", "点C"), u.steps)

            assertTrue("未变 Unchanged", SkillDraftBox.revise(d.id, u.title, u.steps, T0 + 2) is SkillDraftBox.Revise.Unchanged)
            assertTrue("空内容 Invalid", SkillDraftBox.revise(d.id, " ", listOf("点A"), T0 + 2) is SkillDraftBox.Revise.Invalid)
            assertTrue("找不到 Missing", SkillDraftBox.revise(9999L, "新", listOf("点A"), T0 + 2) is SkillDraftBox.Revise.Missing)
            SkillDraftBox.accept(d.id, T0 + 3)
            assertTrue("已收下 NotPending", SkillDraftBox.revise(d.id, "新标题", listOf("点A"), T0 + 4) is SkillDraftBox.Revise.NotPending)
            assertEquals("NotPending 不改原文", u.title, SkillDraftBox.find(d.id)?.title)

            val exp = (SkillDraftBox.offer("过期", "过期", listOf("点X"), T0) as SkillDraftBox.Offer.Added).draft
            val er = SkillDraftBox.revise(exp.id, "新", listOf("点X"), exp.expiresAtMs)
            assertTrue("到点 Expired：$er", er is SkillDraftBox.Revise.Expired)
            assertTrue("过期被移除", SkillDraftBox.find(exp.id) == null)

            val old = (SkillDraftBox.offer("付款", "付款", listOf("点P", "点Q"), T0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
            SkillDraftBox.accept(old.id, T0 + 5)
            SkillDraftBox.recordUse(old.id, true)
            val rev = (SkillDraftBox.offerRevision(old.id, listOf("点P", "点R"), T0 + 6) as SkillDraftBox.Offer.Added).draft
            val pr = SkillDraftBox.revise(rev.id, "快速付款", listOf("点P", "点S"), T0 + 7)
            assertTrue("修订版也能改一改", pr is SkillDraftBox.Revise.Revised)
            val done = SkillDraftBox.accept(rev.id, T0 + 8)
            assertTrue("收下修订版", done is SkillDraftBox.Decide.Accepted)
            val kept = (done as SkillDraftBox.Decide.Accepted).draft
            assertEquals("回到原技能", old.id, kept.id)
            assertEquals("标题一起换", "快速付款", kept.title)
            assertEquals("步骤一起换", listOf("点P", "点S"), kept.steps)
            assertEquals("使用记录保留", listOf(true), kept.uses)
            assertEquals("状态保留常用", SkillDraftBox.Status.COMMON, kept.status)
            assertEquals("App 保留", "com.jd.app", kept.appPkg)
        } finally {
            SkillDraftBox.reset()
        }
    }

    println("--- 接线（读源码） ---")

    check("SP-06 对话内卡片有「改一改」并打开弹窗；视图仍不直接调状态机") {
        val view = read("app/src/main/java/com/beichen/polaris/ui/SkillChatCardView.kt")
        assertTrue("有改一改按钮", "text = \"改一改\"" in view)
        assertTrue("点开弹窗", "SkillPolishDialog(draft = card.draft" in view)
        assertTrue("弹窗用独立状态开关", "var polishing by remember(card.draft.id)" in view)
        assertEquals("视图仍不直接调状态机", 0, countOf(view, "SkillDraftBox."))
        assertTrue("视图仍不持视图模型", "ChatViewModel" !in view)
    }

    check("SP-07 草稿页待收下卡有「改一改」，关窗只清本地状态") {
        val page = read("app/src/main/java/com/beichen/polaris/ui/SkillDraftScreen.kt")
        assertTrue("有改一改按钮", "text = \"改一改\"" in page)
        assertTrue("点开弹窗", "polishing = d" in page)
        assertTrue("弹窗带关闭回调", "SkillPolishDialog(draft = d, onDismiss = { polishing = null })" in page)
        assertTrue("仍只对待收下开放（活跃卡没有改一改入口）", "val pending = drafts.filter { it.status == SkillDraftBox.Status.PENDING }" in page)
    }

    check("SP-08 弹窗：只经 revise 落地；有取消 / 忙碌 / 提案三态；读任务档案并挡本地档与未配置") {
        val dlg = read("app/src/main/java/com/beichen/polaris/ui/SkillPolishDialog.kt")
        assertTrue("落地只走 revise", "SkillDraftBox.revise(draft.id, ready.title, ready.steps" in dlg)
        assertTrue("回执走共享文案", "SkillPolish.applyText(r)" in dlg)
        assertTrue("有停下来按钮", "text = \"停下来\"" in dlg)
        assertTrue("有再改一改按钮", "text = \"再改一改\"" in dlg)
        assertTrue("有让模型改按钮", "text = \"让模型改\"" in dlg)
        assertTrue("有这一版按钮", "text = \"用这一版\"" in dlg)
        assertTrue("优先任务档案", "store.taskProfileId()" in dlg)
        assertTrue("回落当前生效档案", "store.loadActiveId()" in dlg)
        assertTrue("本地档判定走目录常量", "ProviderCatalog.STYLE_LOCAL_LLAMA" in dlg)
        assertTrue("未配置给出明确原因", "PolishUnavailable(" in dlg)
        assertTrue("客户端现建（不缓存）", "ProviderManager().create(" in dlg)
    }

    check("SP-09 Runner：本地档不调、失败不原样回显、取消原样抛；无新工具与新单例") {
        val run = read("app/src/main/java/com/beichen/polaris/ui/SkillPolishRunner.kt")
        assertTrue("先判本地档", "if (isLocal()) return@withContext Outcome.Failed(SkillPolish.TEXT_LOCAL)" in run)
        assertTrue("发打码后的消息", "SkillPolish.messages(draft.title, draft.goal, draft.steps, instruction)" in run)
        assertTrue("解析走纯逻辑", "SkillPolish.rewrite(reply.content, draft.title, draft.steps)" in run)
        assertTrue("取消原样抛", "catch (e: CancellationException)" in run && "throw e" in run)
        assertTrue("HTTP 先于 IOException 判", "t is LlmHttpException ->" in run)
        assertTrue("超时先于 IOException 判", "t is SocketTimeoutException ->" in run)
        assertTrue("异常不原样回显 message", "t.javaClass.simpleName" in run)
        val graph = read("app/src/main/java/com/beichen/polaris/AppGraph.kt")
        assertTrue("不登记新全局（仍是 56 条）", "SkillPolish" !in graph && "SkillPolishRunner" !in graph)
        assertTrue("不新增工具文件（无 SkillPolishTool）", !File("app/src/main/java/com/beichen/polaris/tools/SkillPolishTool.kt").exists())
    }

    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
