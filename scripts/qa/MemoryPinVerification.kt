import com.beichen.polaris.core.memory.MemoryPinBoard
import com.beichen.polaris.memory.MemoryStore
import java.io.File

/**
 * 「永远别忘」harness（总表 §11.21.6）。
 *
 * 这一条的产品含义很直白：用户说过「这条永远别忘」，它就不能在压力下消失——
 * 不进衰减、不被淘汰、新事实与它冲突时也不许覆盖。数据层一直有这个字段，
 * 但界面上没有入口把它打开；补入口的同时，这里把**语义**钉住，防止哪次重构
 * 顺手把 `pinned` 当成一个纯展示开关。
 *
 * 全部走真实临时目录：`pinned` 只在内存里为真、落盘时丢了，界面上一切正常，
 * 重启后那条记忆就悄悄回到「可被淘汰」——这是最典型的假绿。
 */

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body(); pass++; println("  PASS  $name")
    } catch (t: Throwable) {
        fail++; println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

/** 源码断言（接线层依赖 Android，编不进 kotlinc，只能读源码钉住）。 */
private fun assertContains(msg: String, src: String, needle: String) {
    if (!src.contains(needle)) throw AssertionError("$msg（缺：$needle）")
}

private fun tempDir(): File =
    File(System.getProperty("java.io.tmpdir"), "mem-pin-qa-${System.nanoTime()}").apply { mkdirs() }

fun main() {
    println("=== 永远别忘（钉住 / 解钉 / 不复活 / 落盘）===")

    check("P-1 钉上之后重开仍是钉着的") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val a = s.add("身份证放在书房第二个抽屉", kind = "fact")
            assertTrue("钉住应成功", s.setPinned(a.id, true))
            val reopened = MemoryStore(dir)
            val item = reopened.snapshot().first { it.id == a.id }
            assertTrue("落盘后仍钉着", item.pinned)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-2 钉住的条目不会被新事实顶掉") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val a = s.add("住在北京市朝阳区", kind = "fact")
            s.setPinned(a.id, true)
            s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
            val item = s.snapshot().first { it.id == a.id }
            assertTrue("钉住的不能失效", item.isActive)
            assertEquals("不能标失效", 0L, item.invalidAt)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-3 解钉之后新事实就能取代它") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val a = s.add("住在北京市朝阳区", kind = "fact")
            s.setPinned(a.id, true)
            s.setPinned(a.id, false)
            val outcome = s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
            assertTrue("解钉后应能取代", outcome is com.beichen.polaris.memory.AddOutcome.Superseded)
            val item = s.snapshot().first { it.id == a.id }
            assertTrue("旧的应失效", item.invalidAt > 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-4 钉住不复活已失效的条目") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val a = s.add("住在北京市朝阳区", kind = "fact")
            s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
            val invalid = s.snapshot().first { it.id == a.id }
            assertTrue("前置：应已失效", invalid.invalidAt > 0)
            s.setPinned(a.id, true)
            val item = s.snapshot().first { it.id == a.id }
            assertEquals("失效时刻不能变", invalid.invalidAt, item.invalidAt)
            assertTrue("仍不参与检索", !item.isActive)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-5 钉不存在的 id 必须报失败") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            s.add("喜欢喝美式", kind = "preference")
            assertTrue("要返回 false", !s.setPinned("missing-id", true))
            assertEquals("库不能变", 1, s.totalSize())
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-6 重复钉同一边不改更新时间") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val a = s.add("住在朝阳区", kind = "fact")
            s.setPinned(a.id, true)
            val t0 = s.snapshot().first { it.id == a.id }.updatedAt
            Thread.sleep(5)
            s.setPinned(a.id, true)
            val t1 = s.snapshot().first { it.id == a.id }.updatedAt
            assertEquals("点两下不该跳位置", t0, t1)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-7 新事实撞上钉住的条目时带回对方") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val old = s.add("住在北京市朝阳区", kind = "fact")
            s.setPinned(old.id, true)
            val o = s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
            assertTrue("应为 Added", o is com.beichen.polaris.memory.AddOutcome.Added)
            val hit = (o as com.beichen.polaris.memory.AddOutcome.Added).pinnedConflict
            assertEquals("要带回被钉住的那条", old.id, hit?.id)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-8 无关内容不报钉住冲突") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val old = s.add("住在北京市朝阳区", kind = "fact")
            s.setPinned(old.id, true)
            val o = s.addDetailed("我的邮箱是 work@example.com", kind = "fact")
            val hit = (o as com.beichen.polaris.memory.AddOutcome.Added).pinnedConflict
            assertTrue("无关内容不该报冲突", hit == null)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-9 钉住的是细化版、新写的是粗说法也能识别") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val old = s.add("工作日七点起床，周末八点起床", kind = "fact")
            s.setPinned(old.id, true)
            val o = s.addDetailed("每天七点起床", kind = "fact")
            val hit = (o as com.beichen.polaris.memory.AddOutcome.Added).pinnedConflict
            assertEquals("反向冲突也要提醒", old.id, hit?.id)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-10 conflictsOfPinned 列出对方且解钉清空") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val old = s.add("住在北京市朝阳区", kind = "fact")
            s.setPinned(old.id, true)
            val fresh = (s.addDetailed("住在北京市朝阳区望京街道", kind = "fact")
                as com.beichen.polaris.memory.AddOutcome.Added).item
            assertEquals("详情卡要能列出冲突对方", listOf(fresh.id), s.conflictsOfPinned(old.id).map { it.id })
            assertTrue("非钉住条目没有提示", s.conflictsOfPinned(fresh.id).isEmpty())
            s.setPinned(old.id, false)
            assertTrue("解钉后清空", s.conflictsOfPinned(old.id).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-11 事件不做钉住冲突") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val old = s.add("用户请求：打开设置｜结果：已打开", kind = "event", pinned = true)
            val o = s.addDetailed("用户请求：打开设置｜结果：打开失败，重试后成功", kind = "event")
            val hit = (o as com.beichen.polaris.memory.AddOutcome.Added).pinnedConflict
            assertTrue("两次事件是两件事，不算冲突", hit == null)
            assertTrue("钉住的事件也不列冲突", s.conflictsOfPinned(old.id).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- §11.21.6 未做项：批量钉 / 按钉住状态筛选 ------------------------------

    check("P-12 批量钉住一次落盘，重开仍钉着") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val a = s.add("身份证在书房抽屉", kind = "fact")
            val b = s.add("喜欢喝美式", kind = "preference")
            val c = s.add("每天七点起床", kind = "fact")
            val r = s.setPinnedBulk(listOf(a.id, b.id, c.id), true)
            assertEquals("三条都该改", 3, r.changed)
            assertEquals("没有已经是目标的", 0, r.unchanged)
            assertEquals("没有缺失", 0, r.missing)
            val reopened = MemoryStore(dir)
            val back = reopened.snapshot().filter { it.id in setOf(a.id, b.id, c.id) }
            assertEquals("重开三条都在", 3, back.size)
            assertTrue("重开后全钉着", back.all { it.pinned })
            assertEquals("同批共用同一个时间戳", 1, back.map { it.updatedAt }.toSet().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-13 批量去重、缺失如实计数、已钉着的不改时间") {
        val dir = tempDir()
        try {
            val s = MemoryStore(dir)
            val a = s.add("住在北京市朝阳区", kind = "fact")
            val b = s.add("喜欢喝美式", kind = "preference")
            s.setPinned(a.id, true)
            val before = s.snapshot().first { it.id == a.id }.updatedAt
            Thread.sleep(5)
            val r = s.setPinnedBulk(listOf(a.id, a.id, b.id, "no-such-id"), true)
            assertEquals("重复 id 只算一条", 1, r.changed)
            assertEquals("已经钉着的不算改动", 1, r.unchanged)
            assertEquals("缺失的照实报", 1, r.missing)
            assertEquals(
                "已钉着的不被刷时间",
                before,
                s.snapshot().first { it.id == a.id }.updatedAt
            )
            val off = s.setPinnedBulk(listOf(a.id, b.id), false)
            assertEquals("两条都解钉", 2, off.changed)
            assertTrue("解钉后重开仍未钉", MemoryStore(dir).snapshot().none { it.pinned })
        } finally {
            dir.deleteRecursively()
        }
    }

    check("P-14 筛选：已钉 / 未钉 / 失效收敛") {
        data class R(val id: String, val pinned: Boolean)
        val rows = listOf(R("a", true), R("b", false), R("c", true))
        val pin = { r: R -> r.pinned }
        assertEquals(
            "已钉只留钉的",
            listOf("a", "c"),
            MemoryPinBoard.keep(rows, MemoryPinBoard.Filter.PINNED, pin).map { it.id }
        )
        assertEquals(
            "未钉只留没钉的",
            listOf("b"),
            MemoryPinBoard.keep(rows, MemoryPinBoard.Filter.UNPINNED, pin).map { it.id }
        )
        val none = listOf(R("x", false))
        assertTrue("没钉着不给「永远别忘」chip", !MemoryPinBoard.offers(MemoryPinBoard.Filter.PINNED, none, pin))
        assertTrue("有未钉的提供「未钉住」", MemoryPinBoard.offers(MemoryPinBoard.Filter.UNPINNED, none, pin))
        assertEquals(
            "刚解钉最后一条：筛选必须回全部",
            MemoryPinBoard.Filter.ALL,
            MemoryPinBoard.resolve(MemoryPinBoard.Filter.PINNED, none, pin)
        )
        assertEquals(
            "筛选仍成立时保持原值",
            MemoryPinBoard.Filter.PINNED,
            MemoryPinBoard.resolve(MemoryPinBoard.Filter.PINNED, rows, pin)
        )
    }

    check("P-15 选择集只认可见的，全选等于当前可见") {
        val picked = setOf("a", "gone", "c")
        assertEquals(
            "屏幕外的 id 必须被剪掉",
            setOf("a", "c"),
            MemoryPinBoard.prune(picked, listOf("a", "b", "c"))
        )
        assertEquals("toggle 点第二次取消", setOf("b"), MemoryPinBoard.toggle(setOf("a", "b"), "a"))
        assertEquals("全选", setOf("a", "b"), MemoryPinBoard.selectAll(listOf("a", "b")))
    }

    check("P-16 批量结果文案说清改了几条与已不在") {
        assertEquals("改了就报数", "已钉住 2 条", MemoryPinBoard.note(true, 2, 0, 0))
        assertEquals(
            "一条都没变也必须出声",
            "这 3 条本来就钉着",
            MemoryPinBoard.note(true, 0, 3, 0)
        )
        assertEquals(
            "缺失的要说",
            "已钉住 2 条（另有 1 条本来就钉着）；另有 1 条已经不在了",
            MemoryPinBoard.note(true, 2, 1, 1)
        )
        assertEquals("取消钉住措辞不同", "已取消钉住 2 条", MemoryPinBoard.note(false, 2, 0, 0))
        assertEquals("无事可说返回空", "", MemoryPinBoard.note(true, 0, 0, 0))
    }

    check("P-17 接线：界面真的走筛选 / 批量 / 结果文案") {
        val screen = File("app/src/main/java/com/beichen/polaris/ui/MemoryScreen.kt").readText()
        val vm = File("app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt").readText()
        val facade = File("app/src/main/java/com/beichen/polaris/ui/MemoryFacade.kt").readText()
        assertContains("筛选必须走纯函数的 keep", screen, "MemoryPinBoard.keep(memories, pinFilter")
        assertContains("选择集必须过 prune（屏幕外的不许改）", screen, "MemoryPinBoard.prune(picked, shown.map { it.id })")
        assertContains("批量必须调契约方法", screen, "vm.setMemoriesPinned(pickedIds, toPinned)")
        assertContains("结果文案必须用纯函数", screen, "MemoryPinBoard.note(toPinned, r.changed, r.unchanged, r.missing)")
        assertContains("ViewModel 必须转发批量", vm, "override fun setMemoriesPinned(ids: Collection<String>, pinned: Boolean)")
        assertContains("Facade 必须调 store 的批量方法", facade, "memoryStore.setPinnedBulk(ids, pinned)")
    }

    println("[memory-pin] PASS=$pass FAIL=$fail")
    if (fail > 0) System.exit(1)
}
