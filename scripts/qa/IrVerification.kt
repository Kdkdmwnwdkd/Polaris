/**
 * §11.19.1 Action IR harness（纯 JVM，不加载 Android）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：解析一屏 → 语义动作解析 → 回放文本 → 执行后四态验证；
 *  - 接线：工具注册进装配器与目录、审批组与高危词同一张表、意图回声有分支；
 *  - 边界：core/ir 零 Android；「页面变了」不得被说成「点对了」。
 */
import com.beichen.polaris.core.ir.IrAction
import com.beichen.polaris.core.ir.IrNode
import com.beichen.polaris.core.ir.IrOutcome
import com.beichen.polaris.core.ir.IrResolver
import com.beichen.polaris.core.ir.IrScreen
import com.beichen.polaris.core.ir.IrVerdict
import com.beichen.polaris.core.ir.IrVerify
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

private fun assertNull(msg: String, value: Any?) {
    if (value != null) throw AssertionError("$msg：期望 null，实际 $value")
}

private fun assertNotNull(msg: String, value: Any?) {
    if (value == null) throw AssertionError("$msg：期望非 null，实际 null")
}

private fun read(path: String): String = File(path).readText()

private fun screen(vararg nodes: IrNode) = IrScreen(nodes.toList())

fun main() {
    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("IR-01 解析：合法数组给出节点，坏 JSON 与非数组返回 null，空数组是空屏") {
        val raw = """
            [
              {"text":"订单 20261127001","desc":"","id":"order_item","cls":"TextView",
               "bounds":"40,200,1080,300","clickable":true,"scrollable":false,"editable":false,"checked":false},
              {"text":"","desc":"收件人","id":"et_name","cls":"EditText",
               "bounds":"40,400,1080,480","clickable":true,"scrollable":false,"editable":true,"checked":false}
            ]
        """.trimIndent()
        val s = IrScreen.parse(raw)
        assertNotNull("合法数组必须解析成功", s)
        assertEquals("节点数", 2, s!!.nodes.size)
        assertEquals("第一个节点文案", "订单 20261127001", s.nodes[0].text)
        assertTrue("第一个节点可点", s.nodes[0].clickable)
        assertTrue("第二个节点可编辑", s.nodes[1].editable)
        assertNull("非数组不是屏", IrScreen.parse("{\"text\":\"x\"}"))
        assertNull("坏 JSON 不能吞成空屏", IrScreen.parse("not json"))
        val empty = IrScreen.parse("[]")
        assertNotNull("空数组是合法的空屏", empty)
        assertTrue("空屏", empty!!.isEmpty())
    }

    check("IR-02 select：归一化精确 → 包含 → 前缀 → id") {
        val s = screen(
            IrNode(0, text = "订单 20261127002", clickable = true),
            IrNode(1, text = "订单 20261127001\n未发货", clickable = true),
        )
        val hit = IrResolver.resolve(s, IrAction.Select("订单 20261127001 未发货")) as IrOutcome.Hit
        assertEquals("归一化去空白后应精确命中原节点", 1, hit.node.index)
        assertEquals("via", "text-exact", hit.via)

        val prefix = IrResolver.resolve(
            screen(IrNode(0, text = "订单", clickable = true)),
            IrAction.Select("订单 20261127001")
        ) as IrOutcome.Hit
        assertEquals("前缀", "text-prefix", prefix.via)

        val byId = IrResolver.resolve(
            screen(IrNode(0, id = "btn_confirm_pay", clickable = true)),
            IrAction.Commit("btn_confirm_pay")
        ) as IrOutcome.Hit
        assertEquals("id 精确", "id-exact", byId.via)
    }

    check("IR-03 未命中：不硬选，给候选；不做同义词合并") {
        val s = screen(
            IrNode(0, text = "订单 20261127001", clickable = true),
            IrNode(1, text = "订单 20261127002", clickable = true),
        )
        val miss = IrResolver.resolve(s, IrAction.Select("订单 20261127999")) as IrOutcome.Miss
        assertTrue("要给候选", miss.candidates.isNotEmpty())
        assertTrue("候选要像样", miss.candidates.any { "订单" in it })

        val s2 = screen(IrNode(0, text = "查看付款记录", clickable = true))
        assertTrue(
            "付款与支付不互认",
            IrResolver.resolve(s2, IrAction.Commit("确认支付")) is IrOutcome.Miss
        )
    }

    check("IR-04 多命中取更短标签") {
        // 同等级（都包含 query）才比长度：短者优先。
        val s = screen(
            IrNode(0, text = "确认订单并支付", clickable = true),
            IrNode(1, text = "确认订单吧", clickable = true),
        )
        val hit = IrResolver.resolve(s, IrAction.Commit("确认订单")) as IrOutcome.Hit
        assertEquals("短标签优先", 1, hit.node.index)
    }

    check("IR-05 fill：可编辑优先，只有一个可编辑时直接用它，无输入框时如实未命中") {
        val s = screen(
            IrNode(0, text = "收件人", clickable = false),
            IrNode(1, text = "", desc = "收件人（必填）", id = "et_name", editable = true, clickable = true),
        )
        val hit = IrResolver.resolve(s, IrAction.Fill("收件人", "张三")) as IrOutcome.Hit
        assertEquals("命中可编辑节点", 1, hit.node.index)
        assertEquals("via", "editable", hit.via)

        val sole = screen(IrNode(0, text = "搜索", editable = true, clickable = true))
        val hit2 = IrResolver.resolve(sole, IrAction.Fill("输入关键词", "天气")) as IrOutcome.Hit
        assertEquals("唯一输入框", 0, hit2.node.index)
        assertEquals("via", "sole-editable", hit2.via)

        val miss = IrResolver.resolve(
            screen(IrNode(0, text = "确定", clickable = true)),
            IrAction.Fill("收件人", "张三")
        )
        assertTrue("没有输入框要如实未命中", miss is IrOutcome.Miss)
    }

    check("IR-06 验证四态：页面变了不等于点对了，未知不说知道") {
        val before = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
        )
        val same = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
        )
        assertEquals("没变", IrVerdict.UNCHANGED, IrVerify.verdict(IrAction.Fill("收件人", "张三"), before, same))

        val filled = screen(
            IrNode(0, text = "张三", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
        )
        assertEquals("字进去了", IrVerdict.VERIFIED, IrVerify.verdict(IrAction.Fill("收件人", "张三"), before, filled))

        val changedButEmpty = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = false),
            IrNode(2, text = "请填写收件人", clickable = true),
        )
        assertEquals("变了但没直接证据", IrVerdict.CHANGED, IrVerify.verdict(IrAction.Fill("收件人", "张三"), before, changedButEmpty))

        val checked = screen(
            IrNode(0, text = "", desc = "收件人", editable = true),
            IrNode(1, text = "订单 20261127001", checked = true),
        )
        assertEquals("勾上了", IrVerdict.VERIFIED, IrVerify.verdict(IrAction.Select("订单 20261127001"), before, checked))

        assertEquals("读不到屏", IrVerdict.UNKNOWN, IrVerify.verdict(IrAction.Select("x"), null, filled))
    }

    check("IR-07 回放文本说人话、不含坐标") {
        assertEquals("select", "选中【订单 20261127001】", IrAction.Select("订单 20261127001").describe())
        assertEquals("fill", "在【收件人】填【张三】", IrAction.Fill("收件人", "张三").describe())
        assertEquals("commit", "提交【确认退款】", IrAction.Commit("确认退款").describe())
        assertTrue("回放不能出现坐标", "540" !in IrAction.Select("订单 20261127001").describe())
    }

    // ---------------------------------------------------------------- 接线
    println("--- 接线 ---")

    val tool = "app/src/main/java/com/beichen/polaris/automation/UiActTool.kt"
    val assembler = "app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt"
    val catalog = "core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt"
    val echo = "core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt"
    val danger = "core/src/main/java/com/beichen/polaris/core/agent/UiDangerWords.kt"
    val preview = "core/src/main/java/com/beichen/polaris/core/agent/ApprovalPreview.kt"
    val egress = "core/src/main/java/com/beichen/polaris/core/agent/EgressGuard.kt"
    val ir = "core/src/main/java/com/beichen/polaris/core/ir/ActionIr.kt"

    check("IR-08 工具注册进装配器与目录（ui 组 / UI_ACTION）") {
        assertTrue("装配器没注册 UiActTool", "register(UiActTool())" in read(assembler))
        val c = read(catalog)
        assertTrue(
            "目录缺 ui_act 条目",
            "CatalogTool(\"ui_act\", \"ui\", Capability.DANGEROUS, Approval.UI_ACTION)" in c
        )
    }

    check("IR-09 UiActTool 真的走 core 那一层：解析 → 定位 → 验证；调试通道 fill 如实拒绝") {
        val src = read(tool)
        assertTrue("没调 IrScreen.parse", "IrScreen.parse(" in src)
        assertTrue("没调 IrResolver.resolve", "IrResolver.resolve(" in src)
        assertTrue("没调 IrVerify.verdict", "IrVerify.verdict(" in src)
        assertTrue("没拒调试通道 fill", "input_needs_accessibility" in src)
        assertTrue("没写验证结论", "verdict.phrase()" in src)
    }

    check("IR-10 回声 / 高危词 / 审批正文 / 出站名单都有 ui_act") {
        assertTrue("IntentEcho 缺分支", "\"ui_act\"" in read(echo))
        assertTrue("UiDangerWords 缺 ui_act", "\"ui_act\"" in read(danger))
        assertTrue("ApprovalPreview 缺摘要", "\"ui_act\"" in read(preview))
        assertTrue("EgressGuard 缺名单", "\"ui_act\"" in read(egress))
    }

    check("IR-11 core/ir 零 Android") {
        val src = read(ir)
        assertTrue("core/ir 不得引 Android", "import android" !in src && "import androidx" !in src)
    }

    println("\nRESULT PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
