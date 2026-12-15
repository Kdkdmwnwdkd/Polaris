/**
 * §11.21.7 后半「停在哪儿」harness（纯 JVM，不加载 Android）。
 *
 * 单测（`SafePointTest`）钉的是判定表本身；这里钉两件单测管不到的事：
 *
 *  1. **接线真的发生了**。本项目反复出现「实现完整、没人调」——`StopNotice` 拿到了
 *     `SafePoint` 的句子却忘了拼进停止语，单测全绿、用户永远看不到。这类只能读源码钉。
 *  2. **假承诺不许回来**。`StopSummary` 曾经以「要撤回的话，说一下是哪一步」收尾，
 *     而模型手里没有撤回工具。那句话不报错、只是让用户白等一次回答。
 */
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.agent.SafePoint
import com.beichen.polaris.ui.StopNotice
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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

private fun assertFalse(msg: String, cond: Boolean) = assertTrue(msg, !cond)

private fun act(
    tool: String,
    readOnly: Boolean?,
    ok: Boolean = true,
    halted: Boolean = false,
    path: String = "",
) = SafePoint.Act(tool, readOnly, ok, halted, path)

/* ---- 端到端：真的从 UiItem.Tool 走到一句话 ---- */

private fun card(
    name: String,
    path: String = "",
    isError: Boolean = false,
    running: Boolean = false,
    code: String = "ok",
    command: String = "",
): UiItem.Tool {
    val args = LinkedHashMap<String, JsonPrimitive>()
    if (path.isNotEmpty()) args["path"] = JsonPrimitive(path)
    if (command.isNotEmpty()) args["command"] = JsonPrimitive(command)
    val argsObj = JsonObject(args)
    return UiItem.Tool(
        call = ToolCall("id-$name-$code", name, argsObj),
        result = if (running) "" else "[${if (isError) "error" else "ok"}] code=$code\nmessage: 完成",
        isError = isError,
        running = running,
    )
}

private fun readOnlyOf(vararg names: String): (String) -> Boolean? =
    { n -> if (n in names) true else false }

fun main() {
    println("[1/3] 判定表：干净 / 半截 / 撤不回来")

    check("只读不动时不说话：停止摘要已经说完了") {
        assertTrue(
            "只读卡片不该触发第二句",
            SafePoint.line(
                listOf(
                    act("ui_tree", readOnly = true),
                    act("read_file", readOnly = true),
                )
            ) == null
        )
    }

    check("写完的文件：干净且能退，指到真能按的入口") {
        val s = SafePoint.line(listOf(act("write_file", false, path = "notes/a.txt")))!!
        assertTrue("缺「停得干净」：$s", "停得干净" in s)
        assertTrue("没写文件名：$s", "notes/a.txt" in s)
        assertTrue("没指向编辑器备份：$s", "编辑器 → 自动备份" in s)
    }

    check("文件写失败不算半截：原子写没碰到目标文件") {
        val v = SafePoint.judge(listOf(act("write_file", false, ok = false)))
        assertTrue("失败被算成半截，用户会去核对一个没发生的问题", v.half.isEmpty())
        assertTrue("失败却被算成可退", v.retreat.isEmpty())
    }

    check("碰屏完成：干净，但撤不回来") {
        val s = SafePoint.line(listOf(act("ui_tap", false), act("ui_tap", false)))!!
        assertTrue("缺「撤不回来」：$s", "撤不回来" in s)
        assertTrue("碰屏被误报成半截：$s", "半截" !in s)
    }

    check("shell 报错必须算半截：重定向可能写了前半段") {
        val s = SafePoint.line(listOf(act("shell_run", false, ok = false)))!!
        assertTrue("没报半截：$s", "停在半截" in s)
        assertTrue("没说建议确认：$s", "建议先确认" in s)
    }

    check("shell 成功：状态完整，但没有回头路") {
        val s = SafePoint.line(listOf(act("shell_run", false)))!!
        assertTrue("没说没有回头路：$s", "没有回头路" in s)
        assertFalse("shell 没有文件备份，不该指向编辑器：$s", "自动备份" in s)
    }

    check("半截归半截，写完整的文件仍要报可退") {
        val s = SafePoint.line(
            listOf(act("write_file", false, path = "a.txt"), act("shell_run", false, ok = false))
        )!!
        assertTrue("一处半截把可退也吞了：$s", "a.txt" in s && "自动备份" in s)
    }

    println("[2/3] 接线：UiItem.Tool 真的走到这句话")

    check("写文件卡：停止语里出现「编辑器 → 自动备份」") {
        val text = StopNotice.of(listOf(card("write_file", path = "a.txt")), readOnlyOf())
        assertTrue("没接线：$text", "编辑器 → 自动备份" in text)
    }

    check("碰屏卡：停止语里出现「撤不回来」") {
        val text = StopNotice.of(listOf(card("ui_tap")), readOnlyOf())
        assertTrue("没接线：$text", "撤不回来" in text)
    }

    check("只读卡：不许出现第二句") {
        val text = StopNotice.of(listOf(card("ui_tree")), readOnlyOf("ui_tree"))
        assertFalse("只读卡片触发了「停得干净」：$text", "停得干净" in text)
    }

    check("被中断的写卡：SafePoint 不重复报，摘要那句仍在") {
        val text = StopNotice.of(
            listOf(card("shell_run", running = true)),
            readOnlyOf()
        )
        assertTrue("摘要的「不确定」丢了：$text", "不确定" in text)
        assertFalse("同一件事说了两遍：$text", "停在半截" in text)
    }

    println("[2/3+] shell_run 写目标识别（§11.21.7 尚未做项）")

    check("只读 shell 命令按查看算，不触发第二句") {
        val text = StopNotice.of(listOf(card("shell_run", command = "ls -la")), readOnlyOf())
        assertTrue("没按只读归类：$text", "1 步查看" in text)
        assertFalse("只读 shell 触发了「没有回头路」：$text", "停得干净" in text)
        assertFalse("只读 shell 被说成改动：$text", "改动已生效" in text)
    }

    check("带重定向的 shell 成功说出写到哪个文件") {
        val text = StopNotice.of(listOf(card("shell_run", command = "echo hi > out.txt")), readOnlyOf())
        assertTrue("没点名文件：$text", "out.txt" in text)
        assertTrue("没说没有备份：$text", "没有备份" in text)
        assertFalse("shell 没有备份，不该指向编辑器：$text", "自动备份" in text)
    }

    check("带重定向的 shell 报错点名可能半截的文件") {
        val text = StopNotice.of(
            listOf(card("shell_run", command = "echo hi > out.txt", isError = true)),
            readOnlyOf()
        )
        assertTrue("没报半截：$text", "停在半截" in text)
        assertTrue("没点名文件：$text", "out.txt" in text)
    }

    println("[3/3] 读源码：两条只有「代码在、线不在」时才坏的事")

    check("StopNotice 必须把 SafePoint 拼进停止语") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/StopNotice.kt").readText()
        assertTrue("StopNotice 没有调用 SafePoint.line —— 判据写了没人用", "SafePoint.line(verdict)" in s)
        assertTrue("停止语没有把两句拼起来", "joinToString(\"\\n\")" in s)
    }

    check("假承诺不许回来：停止摘要不再说「说一下是哪一步」") {
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/StopSummary.kt").readText()
        // 只看 append 的实参：这句话现在只出现在注释里（解释它为什么被删），
        // 按纯文本匹配会把注释一起算进判据——上一轮的 KDoc 误判就是这么来的。
        val back = Regex("""append\(\s*"要撤回的话""").containsMatchIn(s)
        assertFalse("模型没有撤回工具，这句话兑现不了", back)
    }

    check("判定顺序：只读优先于 ui_ 前缀（否则只读工具被说成撤不回来）") {
        val s = File("core/src/main/java/com/beichen/polaris/core/agent/SafePoint.kt").readText()
        val read = s.indexOf("readOnly == true -> Kind.READ")
        val screen = s.indexOf("tool.startsWith(SCREEN_PREFIX)")
        assertTrue("SafePoint.kt 里找不到两处判定", read > 0 && screen > 0)
        assertTrue("只读判定排到了前缀后面：ui_tree 会被当成碰屏", read < screen)
    }

    check("取消分支仍走 StopNotice（接线不许被改掉）") {
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        assertTrue("取消分支没有 StopNotice.notice", "StopNotice.notice(" in vm)
    }

    check("StopNotice 必须把 shell 命令原文传下去并判只读") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/StopNotice.kt").readText()
        assertTrue("没取 command 参数", "arguments[\"command\"]" in s)
        assertTrue("没调用只读判定", "ShellCommandRules.isReadOnlyCommand(command)" in s)
        assertTrue("没把 command 传给 SafePoint.Act", "command = command" in s)
        val safe = File("core/src/main/java/com/beichen/polaris/core/agent/SafePoint.kt").readText()
        assertTrue("SafePoint 没接写目标解析", "ShellCommandRules.writeTargets(a.command)" in safe)
        assertTrue("未知工具定义时看了命令（应维持按写算）", "readOnly == false" in safe)
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
