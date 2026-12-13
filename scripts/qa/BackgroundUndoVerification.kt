/**
 * 背景图撤销 harness（纯 JVM，不加载 Android）。总表 §11.21.3 未做项 ⑤。
 *
 * 这一项与前面所有设置撤销有一处本质不同：**旧值是一个指针**（SAF URI）。
 * 写回一个颜色一定成功；写回一个 `content://` 地址，可能指向已被删除的照片、
 * 或权限已被收回的文件。不验证就写，用户看到「已恢复」，屏幕上是白板——
 * 比不给按钮更坏。所以本 harness 的第一组判据不是「能撤」，是**撤不了时说不说实话**。
 *
 * 接线（`SettingsFacade` / `AppearanceFacade` / `ChatViewModel`）依赖 Android，
 * kotlinc 编不了，用读源码钉三件事：背景必须走设置撤销那条唯一写通道、
 * 写之前必须验可读、可读性探测必须真的接在 `ContentResolver` 上。
 */
import com.beichen.polaris.core.settings.SettingId
import com.beichen.polaris.core.settings.SettingKind
import com.beichen.polaris.core.settings.SettingRevert
import com.beichen.polaris.core.settings.SettingUndo
import com.beichen.polaris.core.settings.SettingUndoBook
import com.beichen.polaris.core.settings.SettingValue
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

/** 源码断言：必须出现（用 assertContains 而不是 `in`，普查才看得见）。 */
private fun assertContains(msg: String, src: String, needle: String) {
    if (!src.contains(needle)) throw AssertionError("$msg（缺：$needle）")
}

private const val A = "content://media/picker/0/photo/a"
private const val B = "content://media/picker/0/photo/b"

/**
 * 与 `SettingsFacade.setChatBackground` 同序：读旧值 → 写入（先验可读）→ 记录。
 * 写不进去就不开窗——没生效的事没有「撤」可言。
 */
private class Board {
    var bg: String? = null
    var readable: (String) -> Boolean = { true }
    var now = 1_000_000L
    private val book = SettingUndoBook()
    var offer: SettingUndoBook.Offer? = null
    var notice: String? = null

    fun set(uri: String?) {
        val before = SettingValue.Background(bg)
        val after = SettingValue.Background(uri)
        if (!write(uri)) return
        when (val r = SettingUndo.plan(SettingId.CHAT_BACKGROUND, before, after)) {
            is SettingRevert.Allow -> offer = book.offer(SettingId.CHAT_BACKGROUND, r.label, r.value, after, now)
            is SettingRevert.Refuse -> {
                book.close()
                offer = null
                notice = r.reason
            }
            SettingRevert.Unchanged -> Unit
        }
    }

    /** 端口语义：null 清除永远成功；非 null 先验可读，读不到不落盘。 */
    fun write(uri: String?): Boolean {
        if (uri != null && !readable(uri)) return false
        bg = uri
        return true
    }

    fun take(): SettingUndoBook.Take {
        val r = book.take(now, read = { SettingValue.Background(bg) }) { _, v ->
            write((v as SettingValue.Background).uri)
        }
        offer = null
        return r
    }
}

fun main() {
    println("=== 背景图撤销（§11.21.3 未做项 ⑤）===")

    check("换一张图：气泡说「调回原来那张」，按下去真的回到旧 URI") {
        val b = Board()
        b.bg = A
        b.set(B)
        assertEquals("文案", "把背景图调回原来那张", b.offer!!.label)
        val r = b.take()
        assertTrue("必须成功：$r", r is SettingUndoBook.Take.Undone)
        assertEquals("背景回到旧图", A, b.bg)
    }

    check("清除背景后撤销：旧图放回来（这一项最常按的按钮）") {
        val b = Board()
        b.bg = A
        b.set(null)
        assertEquals("文案", "把背景图调回原来那张", b.offer!!.label)
        b.take()
        assertEquals("旧图回来", A, b.bg)
    }

    check("第一次设背景：撤销就是清除，文案不能写成「调回原来那张」") {
        val b = Board()
        b.set(A)
        assertEquals("文案", "清除背景图", b.offer!!.label)
        b.take()
        assertEquals("回到无背景", null, b.bg)
    }

    check("旧图已被删除：不写白板，并告诉用户重新选") {
        val b = Board()
        b.bg = A
        b.set(B)
        // 15 秒内照片被删 / 权限被收回。
        b.readable = { it != A }
        val r = b.take()
        assertTrue("必须失败：$r", r is SettingUndoBook.Take.Failed)
        val reason = (r as SettingUndoBook.Take.Failed).reason
        assertTrue("要给出下一步：$reason", "重新选" in reason)
        assertTrue("不要退回通用句式：$reason", "现在仍是" !in reason)
        assertEquals("不能把读不到的旧图写进去（屏幕上会是白板）", B, b.bg)
    }

    check("浓度不登记为可撤销项：连续滑杆没有「改错了一个值」这回事") {
        assertTrue(
            "背景浓度不该出现在 SettingId 里",
            SettingId.entries.none { it.name.contains("ALPHA") || it.name.contains("OPACITY") }
        )
        assertEquals("背景是独立一类，不是外观三项", SettingKind.BACKGROUND, SettingId.CHAT_BACKGROUND.kind)
    }

    // ---------- 接线：只能读源码 ----------
    val facade = File("app/src/main/java/com/beichen/polaris/ui/SettingsFacade.kt").readText()
    val appearance = File("app/src/main/java/com/beichen/polaris/ui/AppearanceFacade.kt").readText()
    val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()

    check("背景写入走「读旧值 → 唯一写通道 → 记录」，不许绕开 facade") {
        val seg = facade.substringAfter("fun setChatBackground(uri: String?)")
        assertContains("必须读当前背景", seg, "readRaw(SettingId.CHAT_BACKGROUND)")
        assertContains("必须走唯一写通道", seg, "applyRaw(SettingId.CHAT_BACKGROUND, after)")
        assertContains("必须记录撤销窗口", seg, "settingUndo.record(SettingId.CHAT_BACKGROUND")
    }

    check("applyRaw 的背景分支走端口，不直写 ConfigStore") {
        assertContains(
            "背景必须交给端口（写前验可读在这一层之外做不到）",
            facade,
            "id == SettingId.CHAT_BACKGROUND && v is SettingValue.Background -> background.write(v.uri)"
        )
        assertTrue(
            "applyRaw 里不许出现直写背景的调用（绕过可读性校验）",
            "setChatBackgroundUri" !in facade
        )
    }

    check("端口必须「先验可读再落盘」：顺序反了就是先白屏再失败") {
        val verify = appearance.indexOf("readable(uri)")
        val write = appearance.indexOf("setChatBackgroundUri")
        assertTrue("必须验可读", verify >= 0)
        assertTrue("必须先验后写（verify=$verify, write=$write）", verify in 0 until write)
        assertTrue("不可读必须直接返回 false，不能继续落盘", "return false" in appearance)
    }

    check("可读性探测真的接在 ContentResolver 上，默认恒真只留给单测") {
        assertContains("VM 必须传真实的探测", vm, "contentResolver.openInputStream")
        assertContains(
            "背景写入必须转给设置撤销的唯一通道",
            vm,
            "override fun setChatBackground(uri: String?) = settingsFacade.setChatBackground(uri)"
        )
    }

    check("外观页仍挂气泡、仍走 vm（用户按得到撤销）") {
        val screen = File("app/src/main/java/com/beichen/polaris/ui/AppearanceScreen.kt").readText()
        assertContains("外观页必须挂 SettingUndoHost", screen, "SettingUndoHost(vm.settingUndo)")
        assertContains("设背景必须走 vm", screen, "vm.setChatBackground(")
        assertContains("清除背景必须走 vm", screen, "vm.setChatBackground(null)")
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
