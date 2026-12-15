/**
 * §11.21.7 最后一格「停止气泡能承载动作」harness（纯 JVM，不加载 Android）。
 *
 * 行为只测一件事：停止摘要的正文第二句与「去自动备份」按钮必须同源——
 * 有写完整、能退的文件才有动作；只读 / 碰屏 / 写失败 / shell 重定向都不给。
 * 其余 8 条读源码，钉的都是「代码在、线不在」时才会坏的事：
 * 字段落盘、读回、逐轮重建三条路径都传 action；取消分支只在 canRetreat 时挂动作；
 * 按钮真的渲染、导航真的跳到编辑器并滚到备份区；而且**不自动撤回**（只指路）。
 */
import com.beichen.polaris.core.UiAction
import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.ToolCall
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

private fun card(
    name: String,
    path: String = "",
    command: String = "",
    isError: Boolean = false,
): UiItem.Tool {
    val args = LinkedHashMap<String, JsonPrimitive>()
    if (path.isNotEmpty()) args["path"] = JsonPrimitive(path)
    if (command.isNotEmpty()) args["command"] = JsonPrimitive(command)
    return UiItem.Tool(
        call = ToolCall("id-$name-$path-$command", name, JsonObject(args)),
        result = if (isError) "[error] code=io_error\nmessage: 失败" else "[ok] code=ok\nmessage: 完成",
        isError = isError,
    )
}

private fun readOnlyOf(vararg names: String): (String) -> Boolean? =
    { n -> if (n in names) true else false }

fun main() {
    println("[1/2] 行为：动作与第二句同源")

    check("写完文件：摘要指路，并且挂上「去自动备份」动作") {
        val n = StopNotice.notice(listOf(card("write_file", path = "notes/a.txt")), readOnlyOf())
        assertTrue("摘要没说去自动备份：${n.text}", "编辑器 → 自动备份" in n.text)
        assertTrue("有可退文件却没有动作", n.canRetreat)
    }

    check("只读回合：不挂动作") {
        val n = StopNotice.notice(listOf(card("ui_tree")), readOnlyOf("ui_tree"))
        assertFalse("只读回合不该出现动作按钮", n.canRetreat)
    }

    check("碰屏完成：不挂动作") {
        val n = StopNotice.notice(listOf(card("ui_tap")), readOnlyOf())
        assertFalse("碰屏没有备份可退，不该挂动作", n.canRetreat)
    }

    check("文件写失败：不挂动作") {
        val n = StopNotice.notice(listOf(card("write_file", path = "a.txt", isError = true)), readOnlyOf())
        assertFalse("写失败没碰过文件，不该挂动作", n.canRetreat)
        assertFalse("失败还指向自动备份：${n.text}", "自动备份" in n.text)
    }

    check("shell 重定向写到文件：没有备份，不挂动作") {
        val n = StopNotice.notice(listOf(card("shell_run", command = "echo hi > out.txt")), readOnlyOf())
        assertFalse("shell 没有备份可退，不该挂动作", n.canRetreat)
        assertTrue("应说清写到了哪个文件：${n.text}", "out.txt" in n.text)
    }

    check("半截 + 写完整的文件：仍挂动作") {
        val n = StopNotice.notice(
            listOf(
                card("write_file", path = "a.txt"),
                card("shell_run", command = "echo hi > b.txt", isError = true),
            ),
            readOnlyOf(),
        )
        assertTrue("有文件写完整且可退，应挂动作", n.canRetreat)
        assertTrue("半截仍要报：${n.text}", "停在半截" in n.text)
    }

    println("[2/2] 读源码：字段落盘 / 接线 / 只指路不自动撤")

    check("字段：UiItem.Assistant 与 MsgRecord 都有 action，默认空") {
        val ui = File("core/src/main/java/com/beichen/polaris/core/UiItem.kt").readText()
        val rec = File("core/src/main/java/com/beichen/polaris/core/ConversationStore.kt").readText()
        assertTrue("UiItem.Assistant 缺 action 字段", "val action: String = \"\"" in ui)
        assertTrue("MsgRecord 缺 action 字段", "val action: String = \"\"" in rec)
    }

    check("落盘 / 读回 / 逐轮重建三条路径都传 action") {
        val rec = File("core/src/main/java/com/beichen/polaris/core/ConversationStore.kt").readText()
        val both = Regex("""action = action""").findAll(rec).count()
        assertTrue("写入与单条读回都要传 action（实际 $both 处）", both >= 2)
        assertTrue("逐轮重建路径漏传 action", "action = sel.action" in rec)
    }

    check("取消分支只在 canRetreat 时把动作挂上停止气泡") {
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        assertTrue("取消分支没有走 StopNotice.notice", "StopNotice.notice(" in vm)
        assertTrue(
            "动作没有按 canRetreat 判定",
            "action = if (notice.canRetreat) com.beichen.polaris.core.UiAction.OPEN_FILE_BACKUP else \"\"" in vm
        )
    }

    check("ChatScreen：只有带动作的气泡才渲染按钮，点击走 onOpenFileBackup") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt").readText()
        assertTrue("没按动作 id 判定", "item.action == com.beichen.polaris.core.UiAction.OPEN_FILE_BACKUP" in s)
        assertTrue("没有按钮文案", "text = \"去自动备份\"" in s)
        assertTrue("按钮没接 onOpenFileBackup", "onClick = onOpenFileBackup" in s)
        assertTrue("ChatScreen 参数没加 onOpenFileBackup", "onOpenFileBackup: () -> Unit = {}" in s)
    }

    check("停止气泡只指路：ChatScreen 不直接调用任何恢复 / 回滚") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt").readText()
        assertFalse("ChatScreen 直接恢复了备份——停止气泡不许自动撤", "restoreDetailed" in s)
        assertFalse("ChatScreen 直接回滚了全部备份", "restoreAll" in s)
    }

    check("AppScaffold：按钮导航到编辑器并置 focus 标记") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt").readText()
        assertTrue("没置 focus 标记", "editorFocusBackup = true" in s)
        assertTrue("没导航到编辑器", "navigateTo(AppDest.EDITOR)" in s)
        assertTrue("没把 focus 传给 EditorScreen", "focusBackup = editorFocusBackup" in s)
        assertTrue("没把回调传给 ChatScreen", "onOpenFileBackup = onOpenEditorBackup" in s)
    }

    check("EditorScreen：进入时滚到备份区并消费一次性标记") {
        val s = File("app/src/main/java/com/beichen/polaris/ui/EditorScreen.kt").readText()
        assertTrue("缺 focusBackup 参数", "fun EditorScreen(focusBackup: Boolean = false" in s)
        assertTrue("没等布局算出 maxValue", "snapshotFlow { listScroll.maxValue }" in s)
        assertTrue("没滚到列表底部", "listScroll.scrollTo(listScroll.maxValue)" in s)
        assertTrue("没消费一次性标记", "onFocusConsumed()" in s)
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
