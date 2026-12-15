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

    println("[memory-pin] PASS=$pass FAIL=$fail")
    if (fail > 0) System.exit(1)
}
