package com.beichen.polaris.core.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * §11.17.5 第三格：技能草稿落盘（SkillDraftStore + SkillDraftBox 接线）的口径。
 *
 * 每条对着一种「不报错、只是重启后草稿就不对了」的坏法：
 *  - 不写盘 / 漏写某一步 → 重启后待收下没了、试用中的做法也不在提示里；
 *  - 读回来不校验 → 被改过的文件把别的状态 / 空卡 / 别人的 id 塞回状态机；
 *  - 过期待收下复活 / 读回不重新打码 → 过期卡又冒出来、裸卡号进内存；
 *  - 写盘前不打码 → 文件里躺着裸卡号；
 *  - 上限不生效 → 文件被改大后满屏草稿、已停用挤掉在用的；
 *  - attach 每次都重读 / 不推进 nextId / reset 删文件 → 内存里的新草稿被盘覆盖、id 撞旧卡、
 *    清个测试环境把用户数据删了。
 */
class SkillDraftStoreTest {

    private val t0 = 2_000_000L
    private val ttl = SkillDraft.TTL_MS
    private val steps = listOf("打开应用【{应用}】", "点击界面上的一个控件", "在输入框里填【{内容}】")

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        SkillDraftBox.reset()
        SkillDraftCollector.reset()
        dir = Files.createTempDirectory("skilldraft-store-test").toFile()
        dir.deleteOnExit()
        file = File(dir, "skill-drafts.json")
    }

    @After
    fun tearDown() {
        SkillDraftBox.reset()
        SkillDraftCollector.reset()
    }

    private fun store() = SkillDraftStore(file)

    private fun offer(title: String, at: Long = t0): SkillDraftBox.Draft =
        (SkillDraftBox.offer(title, "目标是$title", steps, at) as SkillDraftBox.Offer.Added).draft

    /** 模拟一次重启：清内存（断开旧盘）→ 用一个新的 store 实例指同一个文件重新认。 */
    private fun reload(now: Long = t0): List<SkillDraftBox.Draft> {
        SkillDraftBox.reset()
        SkillDraftBox.attach(store(), now)
        return SkillDraftBox.snapshot()
    }

    private fun rec(
        id: Long,
        status: String = "PENDING",
        title: String = "题$id",
        goal: String = "目标$id",
        stepsJson: String = "\"点击界面上的一个控件\"",
        createdAt: Long = t0,
        expiresAt: Long = t0 + ttl,
        usesJson: String = "[]",
        ever: Boolean = false,
        appPkg: String = "",
        revisionOf: Long = 0L
    ): String =
        """{"id":$id,"title":"$title","goal":"$goal","steps":[$stepsJson],""" +
            """"createdAtMs":$createdAt,"expiresAtMs":$expiresAt,"status":"$status",""" +
            """"uses":$usesJson,"everSucceeded":$ever,"appPkg":"$appPkg","revisionOf":$revisionOf}"""

    private fun writeJson(vararg records: String, version: Int = 1) {
        file.writeText("""{"version":$version,"drafts":[${records.joinToString(",")}]}""")
    }

    // ———————————————————————————— 往返与时机 ————————————————————————————

    @Test
    fun `落盘往返：每次变动写盘，重启后四种状态都在、id 接着最大 id 发`() {
        SkillDraftBox.attach(store(), t0)
        val p = offer("待收下")
        val trial = offer("试用中", t0 + 1)
        SkillDraftBox.accept(trial.id, t0 + 2)
        val common = offer("常用", t0 + 3)
        SkillDraftBox.accept(common.id, t0 + 4)
        SkillDraftBox.recordUse(common.id, true)
        val retired = offer("已停用", t0 + 5)
        SkillDraftBox.accept(retired.id, t0 + 6)
        repeat(3) { SkillDraftBox.recordUse(retired.id, false) }

        assertTrue("文件应已写出", file.isFile && file.length() > 0)
        val all = reload(t0 + 10)
        assertEquals("认回四张", 4, all.size)
        assertEquals("按 id 升序", listOf(1L, 2L, 3L, 4L), all.map { it.id })
        assertEquals(
            "四种状态都在",
            listOf(
                SkillDraftBox.Status.PENDING,
                SkillDraftBox.Status.TRIAL,
                SkillDraftBox.Status.COMMON,
                SkillDraftBox.Status.RETIRED
            ),
            all.map { it.status }
        )
        assertEquals("标题原样回来", "待收下", all[0].title)
        assertEquals("目标原样回来", "目标是待收下", all[0].goal)
        assertEquals("步骤原样回来", steps, all[0].steps)
        assertEquals("过期时刻原样回来", p.expiresAtMs, all[0].expiresAtMs)
        assertEquals("创建时刻原样回来", t0, all[0].createdAtMs)
        assertEquals("常用保留使用记录", listOf(true), all[2].uses)
        assertEquals("停用保留最近三次失败", listOf(false, false, false), all[3].uses)
        assertTrue("曾办成过", all[2].everSucceeded)
        assertFalse("没办成过", all[3].everSucceeded)

        val fresh = offer("重启后的新草稿", t0 + 11)
        assertEquals("重启后 id 从最大 id 往后发，不撞旧卡", 5L, fresh.id)
    }

    @Test
    fun `每次变动即落盘：收下、记使用、恢复、不要、过期清除都能在重启后成立`() {
        SkillDraftBox.attach(store(), t0)
        val a = offer("甲")
        assertEquals("offer 即落盘", 1, reload().size)

        SkillDraftBox.attach(store(), t0)
        SkillDraftBox.accept(a.id, t0 + 1)
        assertEquals("收下即落盘", SkillDraftBox.Status.TRIAL, reload()[0].status)

        SkillDraftBox.attach(store(), t0)
        SkillDraftBox.recordUse(a.id, true)
        val common = reload()[0]
        assertEquals("办成转常用", SkillDraftBox.Status.COMMON, common.status)
        assertEquals("记下成功", listOf(true), common.uses)

        SkillDraftBox.attach(store(), t0)
        repeat(3) { SkillDraftBox.recordUse(a.id, false) }
        assertEquals("三次两次不灵 → 停用", SkillDraftBox.Status.RETIRED, reload()[0].status)

        SkillDraftBox.attach(store(), t0)
        SkillDraftBox.restore(a.id)
        val back = reload()[0]
        assertEquals("恢复回常用", SkillDraftBox.Status.COMMON, back.status)
        assertTrue("恢复清空使用窗口", back.uses.isEmpty())

        SkillDraftBox.attach(store(), t0)
        val b = offer("乙", t0 + 2)
        SkillDraftBox.attach(store(), t0)
        SkillDraftBox.dismiss(b.id, t0 + 3)
        assertEquals("不要的那张重启后也不在", listOf(a.id), reload().map { it.id })

        SkillDraftBox.attach(store(), t0)
        val c = offer("丙", t0 + 4)
        SkillDraftBox.attach(store(), t0)
        assertEquals("扫掉一张过期的待收下", 1, SkillDraftBox.sweep(t0 + 4 + ttl))
        assertEquals("sweep 后重读：过期的丙没了（读回同条件丢）、常用还在", listOf(a.id), reload(t0 + 4 + ttl).map { it.id })
        assertTrue("丙确实被移走", c.id != a.id)
    }

    @Test
    fun `30 天边界：过期待收下重启不复活（差 1ms 可读），试用与常用不看过期`() {
        SkillDraftBox.attach(store(), t0)
        val p = offer("待收下")
        val trial = offer("试用中", t0 + 1)
        SkillDraftBox.accept(trial.id, t0 + 2)

        val before = reload(p.expiresAtMs - 1)
        assertEquals("差 1ms 没过期：两张都在", listOf(p.id, trial.id), before.map { it.id })
        val at = reload(p.expiresAtMs)
        assertEquals("到点即过期：只剩试用中", listOf(trial.id), at.map { it.id })
    }

    @Test
    fun `attach 有空洞时 nextId 仍接着最大 id`() {
        writeJson(rec(3, "COMMON"), rec(9, "TRIAL"))
        SkillDraftBox.attach(store(), t0)
        assertEquals(listOf(3L, 9L), SkillDraftBox.snapshot().map { it.id })
        assertEquals("新草稿 id = 最大 id + 1", 10L, offer("新的").id)
    }

    // ———————————————————————————— 读回来守一遍 ————————————————————————————

    @Test
    fun `坏文件与版本不对：当空表，不崩也不覆盖`() {
        file.writeText("not json at all")
        assertEquals("坏 JSON 当空表", 0, SkillDraftBox.attach(store(), t0))
        assertTrue("内存为空", SkillDraftBox.snapshot().isEmpty())
        assertEquals("坏文件原样留着（不替用户删）", "not json at all", file.readText())

        SkillDraftBox.reset()
        writeJson(rec(1), version = 99)
        assertEquals("版本对不上不当草稿读", 0, SkillDraftBox.attach(store(), t0))
        assertTrue(SkillDraftBox.snapshot().isEmpty())
    }

    @Test
    fun `坏记录逐条丢：未知状态、id 非正、空标题或空步骤、重复 id；其余按 id 排序`() {
        writeJson(
            rec(5, "COMMON", usesJson = "[true]"),
            rec(1, "FUTURE_STATUS"),
            rec(0, "PENDING"),
            rec(-3, "TRIAL"),
            rec(2, "PENDING", title = "   "),
            rec(3, "PENDING", stepsJson = "\"   \""),
            rec(4, "PENDING"),
            rec(4, "TRIAL"),
            rec(6, "PENDING", title = " ")
        )
        val all = SkillDraftBox.attach(store(), t0).let { SkillDraftBox.snapshot() }
        assertEquals("只留合法且不重复的：4 与 5", listOf(4L, 5L), all.map { it.id })
        assertEquals("重复 id 留第一条（待收下）", SkillDraftBox.Status.PENDING, all[0].status)
        assertEquals("合法的那条照常回来", SkillDraftBox.Status.COMMON, all[1].status)
        assertEquals(listOf(true), all[1].uses)
    }

    @Test
    fun `读回来重新打码：被改过的文件里塞裸卡号也进不了内存`() {
        val card = "6222021234567894"
        val rawGoal = "给「张三」转 ￥500，卡 $card"
        writeJson(
            rec(
                id = 1,
                title = "转卡$card",
                goal = rawGoal,
                stepsJson = "\"在输入框里填【$card】\""
            )
        )
        val d = reload().single()
        assertFalse("标题里的裸卡号被遮：${d.title}", card in d.title)
        assertFalse("目标里的裸卡号被遮：${d.goal}", card in d.goal)
        assertFalse("步骤里的裸卡号被遮：${d.steps}", card in d.steps.joinToString())
        assertFalse("引号里的姓名换成占位符：${d.goal}", "张三" in d.goal)
        assertTrue("用 PiiMask 同一句遮法", PiiMask.CARD_MASK in d.goal)
        assertEquals("与手动 scrub 同一结果", SkillDraft.scrub(rawGoal, SkillDraft.GOAL_MAX), d.goal)
    }

    @Test
    fun `写盘前再打码：内存里万一带了裸字，文件里也留不下`() {
        val card = "6222021234567894"
        store().save(
            listOf(
                SkillDraftBox.Draft(
                    id = 1,
                    title = "转卡$card",
                    goal = "给「张三」转 ￥500，卡 $card",
                    steps = listOf("在输入框里填【$card】"),
                    createdAtMs = t0,
                    expiresAtMs = t0 + ttl,
                    status = SkillDraftBox.Status.PENDING
                )
            )
        )
        val text = file.readText()
        assertFalse("文件里不得有裸卡号", card in text)
        assertFalse("文件里不得有引号里的姓名", "张三" in text)
        assertTrue("写的是遮后的占位", PiiMask.CARD_MASK in text)
    }

    @Test
    fun `uses 只留最近 3 条；待收下读回来不带使用记录`() {
        writeJson(
            rec(1, "COMMON", usesJson = "[false,true,false,true,true]", ever = true),
            rec(2, "PENDING", usesJson = "[true,false]", ever = true)
        )
        val all = reload()
        assertEquals("窗口只留最近 3 条", listOf(false, true, true), all[0].uses)
        assertTrue("曾办成过保留", all[0].everSucceeded)
        assertTrue("待收下的 uses 清空", all[1].uses.isEmpty())
        assertFalse("待收下的 everSucceeded 清掉", all[1].everSucceeded)
    }

    @Test
    fun `待收下读回上限 20：按 id 先后留早的，多出来的丢弃`() {
        writeJson(*Array(23) { i -> rec((i + 1).toLong(), "PENDING") })
        val all = reload()
        assertEquals("最多 20 张待收下", 20, all.size)
        assertEquals("留早的那 20 张", (1L..20L).toList(), all.map { it.id })
    }

    // ———————————————————————————— 上限 ————————————————————————————

    @Test
    fun `总量上限 80：先丢最旧的已停用（在用的全保住），没有停用时丢最旧的`() {
        // 30 张常用（id 1..30）+ 60 张已停用（id 31..90）→ 超 10 张，丢最旧的 10 张已停用
        val retiredHeavy = (1L..30L).map { rec(it, "COMMON") } + (31L..90L).map { rec(it, "RETIRED") }
        writeJson(*retiredHeavy.toTypedArray())
        val kept = reload()
        assertEquals("截到 80", 80, kept.size)
        assertTrue("在用的 30 张全保住", (1L..30L).all { id -> kept.any { it.id == id } })
        assertEquals("丢的是最旧的 10 张已停用（31..40）", (41L..90L).toList(), kept.filter { it.status == SkillDraftBox.Status.RETIRED }.map { it.id })
        assertFalse("最旧的已停用不在", kept.any { it.id == 31L })

        // 90 张全是常用 → 丢最旧的 10 张，留 11..90
        writeJson(*(1L..90L).map { rec(it, "COMMON") }.toTypedArray())
        val keptActive = reload()
        assertEquals("截到 80", 80, keptActive.size)
        assertEquals("丢最旧的 10 张", 11L, keptActive.first().id)
        assertEquals("最新那张保住", 90L, keptActive.last().id)
    }

    @Test
    fun `capTotal 纯规则：没超原样返回，超了先停用后最旧`() {
        fun d(id: Long, st: SkillDraftBox.Status) = SkillDraftBox.Draft(
            id = id, title = "题$id", goal = "目标$id", steps = listOf("点击界面上的一个控件"),
            createdAtMs = t0 + id, expiresAtMs = t0 + ttl, status = st
        )
        val small = (1L..80L).map { d(it, SkillDraftBox.Status.COMMON) }
        assertEquals("80 张不裁", small, SkillDraftBox.capTotal(small))

        val mixed = (1L..30L).map { d(it, SkillDraftBox.Status.COMMON) } +
            (31L..90L).map { d(it, SkillDraftBox.Status.RETIRED) }
        val kept = SkillDraftBox.capTotal(mixed)
        assertEquals(80, kept.size)
        assertTrue("在用的都在", (1L..30L).all { id -> kept.any { it.id == id } })
        assertFalse("最旧的已停用被丢", kept.any { it.id == 31L })
        assertEquals("最新的已停用保住", 90L, kept.last().id)
    }

    @Test
    fun `内存里也守总量：第 81 张起草时挤掉最旧的已停用，不挤还在用的`() {
        SkillDraftBox.attach(store(), t0)
        // 80 张：先攒 20 张待收下并收下，反复四轮 → id 1..80 全是试用中
        var id = 0L
        repeat(4) {
            val batch = (1..20).map { offer("批${id + it}", t0 + id + it) }
            batch.forEach { SkillDraftBox.accept(it.id, t0 + it.id + 1) }
            id = batch.last().id
        }
        assertEquals("先攒到 80 张", 80, SkillDraftBox.snapshot().size)
        // 把 id=3 停用，再起草第 81 张：应丢最旧的已停用（3），不是丢最旧的 1
        repeat(3) { SkillDraftBox.recordUse(3L, false) }
        val next = offer("第81张", t0 + 100)
        assertEquals("新草稿收下了", 81L, next.id)
        val all = SkillDraftBox.snapshot()
        assertEquals("总量仍 80", 80, all.size)
        assertFalse("最旧的已停用被挤掉", all.any { it.id == 3L })
        assertTrue("最早的试用中还在", all.any { it.id == 1L })
    }

    // ———————————————————————————— 容错与接线 ————————————————————————————

    @Test
    fun `写盘失败不崩：目标路径是个目录时照常起草与收下`() {
        val asDir = File(dir, "not-a-file").apply { mkdirs() }
        val bad = SkillDraftStore(asDir)
        assertEquals("读不出当空表", 0, SkillDraftBox.attach(bad, t0))
        val d = offer("照常起草")
        assertEquals("内存里照常有一张", listOf(d), SkillDraftBox.snapshot())
        assertTrue("照常收下", SkillDraftBox.accept(d.id, t0 + 1) is SkillDraftBox.Decide.Accepted)
        assertEquals("内存状态照常推进", SkillDraftBox.Status.TRIAL, SkillDraftBox.snapshot().single().status)
    }

    @Test
    fun `reset 只清内存并断开：不删文件，重新 attach 还能认回来`() {
        val s = store()
        SkillDraftBox.attach(s, t0)
        val d = offer("甲")
        assertTrue("文件已写出", file.isFile)

        SkillDraftBox.reset()
        assertTrue("内存清了", SkillDraftBox.snapshot().isEmpty())
        assertTrue("reset 不删用户文件", file.isFile && file.length() > 0)

        assertEquals("重新 attach 认回来", 1, SkillDraftBox.attach(s, t0))
        assertEquals(listOf(d), SkillDraftBox.snapshot())
    }

    @Test
    fun `attach 同一个实例幂等：不重读被外部改掉的文件；换实例才重读`() {
        val s = store()
        SkillDraftBox.attach(s, t0)
        val d = offer("甲")

        // 外部把文件清空
        file.writeText("""{"version":1,"drafts":[]}""")
        assertEquals("同实例再 attach 不重读（返回当前张数）", 1, SkillDraftBox.attach(s, t0))
        assertEquals("内存里的甲还在", listOf(d), SkillDraftBox.snapshot())

        // 换成新实例（新 ViewModel）：读盘替换
        assertEquals("新实例读盘给 0 张", 0, SkillDraftBox.attach(store(), t0))
        assertTrue("内存已按盘替换", SkillDraftBox.snapshot().isEmpty())
    }

    @Test
    fun `第五格字段落盘往返：appPkg 与修订版指针保留，重启后收下修订版仍替换原技能`() {
        SkillDraftBox.attach(store(), t0)
        val old = (SkillDraftBox.offer("退单", "在京东退单", steps, t0, "com.jd.app") as SkillDraftBox.Offer.Added).draft
        SkillDraftBox.accept(old.id, t0 + 1)
        SkillDraftBox.recordUse(old.id, true)
        val revised = listOf("点A", "点B", "点C")
        val rev = (SkillDraftBox.offerRevision(old.id, revised, t0 + 2) as SkillDraftBox.Offer.Added).draft

        val loaded = reload(t0 + 3)
        assertEquals("原技能与修订版都在", listOf(old.id, rev.id), loaded.map { it.id })
        assertEquals("App 归属落盘", "com.jd.app", loaded[0].appPkg)
        assertEquals("修订版字段落盘", old.id, loaded[1].revisionOf)
        assertEquals("修订版也带 App", "com.jd.app", loaded[1].appPkg)
        assertEquals("修订版步骤在", revised, loaded[1].steps)
        assertEquals("原技能记录在", listOf(true), loaded[0].uses)

        assertTrue("重启后收下修订版", SkillDraftBox.accept(rev.id, t0 + 4) is SkillDraftBox.Decide.Accepted)
        val after = reload(t0 + 5)
        assertEquals("只剩原技能一张", listOf(old.id), after.map { it.id })
        assertEquals("步骤已换成修订后的", revised, after[0].steps)
        assertEquals("记录与曾办成保留", listOf(true), after[0].uses)
        assertEquals("状态保留常用", SkillDraftBox.Status.COMMON, after[0].status)
        assertEquals("App 保留", "com.jd.app", after[0].appPkg)
    }

    @Test
    fun `版本 1 旧文件照读：缺新字段按空 App 与非修订版，非法 appPkg 与自指修订指针读回校准`() {
        val oldNoFields = """{"id":1,"title":"旧卡","goal":"旧目标","steps":["点A"],""" +
            """"createdAtMs":$t0,"expiresAtMs":${t0 + ttl},"status":"COMMON",""" +
            """"uses":[true],"everSucceeded":true}"""
        val weird = """{"id":2,"title":"坏归属","goal":"坏归属","steps":["点B"],""" +
            """"createdAtMs":$t0,"expiresAtMs":${t0 + ttl},"status":"TRIAL",""" +
            """"uses":[],"everSucceeded":false,"appPkg":"not a pkg","revisionOf":2}"""
        file.writeText("""{"version":1,"drafts":[$oldNoFields,$weird]}""")
        assertEquals("v1 旧文件照读", 2, SkillDraftBox.attach(store(), t0))
        val all = SkillDraftBox.snapshot()
        assertEquals("旧卡内容不变", "旧卡", all[0].title)
        assertEquals("缺 appPkg 按通用（空串）", "", all[0].appPkg)
        assertEquals("缺 revisionOf 按 0", 0L, all[0].revisionOf)
        assertEquals("非法 appPkg 读回校准为空", "", all[1].appPkg)
        assertEquals("自指修订指针读回校准为 0", 0L, all[1].revisionOf)
    }

}
