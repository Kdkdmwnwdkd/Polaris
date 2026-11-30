import com.beichen.polaris.memory.AddOutcome
import com.beichen.polaris.memory.MemoryItem
import com.beichen.polaris.memory.MemoryStore
import java.io.File

/**
 * 记忆去重与取代 harness（纯 JVM，不加载 Android）。
 *
 * 守的是三条行为，不是三行代码：
 *  - **重复写入不增条**：同一件事说两遍，库里仍然只有一条。记忆库只有 500 格，
 *    而每轮对话都会自动沉淀一条 event，不去重就会被自己的复述吃光；
 *  - **事实更新留档**：新旧冲突时旧的退出检索与提示词，但**不消失**——
 *    双时态的意义正是「它以前认为什么」，删掉就永久失去了这段；
 *  - **淘汰先牺牲流水**：容量满时先扔 event，不动用户明确要求记住的事实。
 *
 * 断言口径：全部真调 store 的方法看返回值与状态，不 grep 源码。
 */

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

fun main() {
    println("=== 记忆去重与取代（重复不增条 / 更新留档 / 淘汰顺序）===")
    val root = File(System.getProperty("java.io.tmpdir"), "mem-supersede-qa-${System.nanoTime()}")

    check("首次写入返回 Added") {
        val s = MemoryStore(File(root, "a"))
        val o = s.addDetailed("我对花生过敏", kind = "fact", salience = 6)
        assertTrue("应为 Added，实际是 $o", o is AddOutcome.Added)
        assertEquals("有效条数", 1, s.size())
    }

    check("同一句话写两遍只留一条") {
        val s = MemoryStore(File(root, "b"))
        val first = s.add("我对花生过敏", kind = "fact", salience = 6)
        Thread.sleep(3)
        val o = s.addDetailed("我对花生过敏", kind = "fact", salience = 6)
        assertTrue("应为 Duplicated，实际是 $o", o is AddOutcome.Duplicated)
        assertEquals("条数不变", 1, s.size())
        assertEquals("id 必须是同一条（不是新建后再删旧）", first.id, o.item.id)
        assertTrue("更新时间被刷新", o.item.updatedAt > first.updatedAt)
    }

    check("重复写入取较大重要度、标签并集") {
        val s = MemoryStore(File(root, "c"))
        s.add("我对花生过敏", kind = "fact", salience = 3, tags = listOf("健康"))
        val o = s.addDetailed("我对花生过敏", kind = "fact", salience = 9, tags = listOf("过敏", "健康"))
        assertTrue("应为 Duplicated，实际是 $o", o is AddOutcome.Duplicated)
        assertEquals("重要度取较大值（不许被低值覆盖）", 9, o.item.salience)
        assertEquals("标签取并集且去重", listOf("健康", "过敏"), o.item.tags)
    }

    check("空白与标点差异不算新记忆") {
        val s = MemoryStore(File(root, "d"))
        s.add("我每天早上七点起床", kind = "fact")
        val o = s.addDetailed("我 每天早上  七点起床。", kind = "fact")
        assertTrue("应为 Duplicated，实际是 $o", o is AddOutcome.Duplicated)
        assertEquals("条数", 1, s.size())
    }

    check("不同 kind 相同内容不合并") {
        val s = MemoryStore(File(root, "e"))
        s.add("每天早上七点起床", kind = "fact")
        val o = s.addDetailed("每天早上七点起床", kind = "preference")
        assertTrue("应为 Added，实际是 $o", o is AddOutcome.Added)
        assertEquals("两条并存（分类不同就是不同信息）", 2, s.size())
    }

    check("新内容包含旧内容时旧条目失效留档") {
        val s = MemoryStore(File(root, "f"))
        val old = s.add("我住在北京市朝阳区", kind = "fact", salience = 6)
        val o = s.addDetailed("我住在北京市朝阳区望京街道", kind = "fact", salience = 6)
        assertTrue("应为 Superseded，实际是 $o", o is AddOutcome.Superseded)
        assertEquals("被取代的必须是旧条目", old.id, (o as AddOutcome.Superseded).replacedId)
        assertEquals("有效条数不变（一来一去）", 1, s.size())
        assertEquals("总条数 +1（旧的留档，不是删除）", 2, s.totalSize())
        assertTrue("旧条目出现在失效留档里", s.invalidated().any { it.id == old.id })
        assertTrue("旧值检索不到（否则模型会同时看到两个答案）", s.search("朝阳区", 10).none { it.id == old.id })
        assertTrue("新值检索得到", s.search("望京", 10).any { it.id == o.item.id })
    }

    check("新内容只是旧内容的一部分时不算取代") {
        val s = MemoryStore(File(root, "g"))
        val old = s.add("我住在北京市朝阳区望京街道", kind = "fact")
        val o = s.addDetailed("我住在北京市朝阳区", kind = "fact")
        assertTrue("应为 Added（残句不许覆盖完整记录），实际是 $o", o is AddOutcome.Added)
        assertEquals("两条并存", 2, s.size())
        assertTrue("旧条目仍有效", s.snapshot().any { it.id == old.id && it.isActive })
    }

    check("只多一两个字不算更新（避免「吃苹果」被「吃苹果皮」顶掉）") {
        val s = MemoryStore(File(root, "m"))
        s.add("我喜欢吃苹果", kind = "preference")
        val o = s.addDetailed("我喜欢吃苹果皮", kind = "preference")
        assertTrue("应为 Added（关键宾语变了就是另一件事），实际是 $o", o is AddOutcome.Added)
        assertEquals("两条并存", 2, s.size())
    }

    check("钉住的事实不被新内容顶掉") {
        val s = MemoryStore(File(root, "h"))
        val pin = s.add("我对花生严重过敏，绝对不能碰", kind = "fact", pinned = true)
        val o = s.addDetailed("我对花生严重过敏，绝对不能碰，包括花生油", kind = "fact")
        assertTrue("应为 Added（承诺优先），实际是 $o", o is AddOutcome.Added)
        assertTrue("钉住的仍有效", s.snapshot().any { it.id == pin.id && it.isActive })
    }

    check("相似的两条事件不互相取代") {
        val s = MemoryStore(File(root, "i"))
        s.add("用户请求：打开设置｜结果：已打开", kind = "event", salience = 3)
        val o = s.addDetailed("用户请求：打开设置｜结果：打开失败", kind = "event", salience = 3)
        assertTrue("应为 Added（事件同样是两次），实际是 $o", o is AddOutcome.Added)
        assertEquals("两条事件并存", 2, s.size())
    }

    check("无关内容不触发取代") {
        val s = MemoryStore(File(root, "j"))
        s.add("我每天早上七点起床", kind = "fact")
        val o = s.addDetailed("我的邮箱是 work@example.com", kind = "fact")
        assertTrue("应为 Added，实际是 $o", o is AddOutcome.Added)
        assertEquals("两条", 2, s.size())
    }

    check("失效状态落盘，重开后仍是失效") {
        val d = File(root, "k")
        val s1 = MemoryStore(d)
        val old = s1.add("我住在北京市朝阳区", kind = "fact", salience = 6)
        s1.addDetailed("我住在北京市朝阳区望京街道", kind = "fact", salience = 6)
        val s2 = MemoryStore(d)
        assertEquals("重开后有效条数", 1, s2.size())
        assertEquals("重开后留档条数", 1, s2.invalidated().size)
        assertEquals("留档的正是旧条目", old.id, s2.invalidated().first().id)
        assertEquals("留档正文原样", "我住在北京市朝阳区", s2.invalidated().first().content)
    }

    check("容量淘汰先牺牲 event 流水，不动事实") {
        val d = File(root, "l")
        val s = MemoryStore(d)
        val now = System.currentTimeMillis()
        val pad = (0 until 500).map { i ->
            MemoryItem(
                id = "pad-$i",
                kind = "note",
                content = "填充记忆 $i",
                createdAt = 1000L + i,
                updatedAt = 1000L + i,
                salience = 5
            )
        }
        // event 重要度故意给到 9，时间也最新：按旧的「重要度 + 时间」口径它绝不会先死，
        // 这样这条断言才能真正区分新旧行为，而不是碰巧通过。
        val evt = MemoryItem("evt", "event", "用户请求：随便聊聊｜结果：聊完了", emptyList(), now, now, 9)
        val fact = MemoryItem("fact", "fact", "我对花生严重过敏", emptyList(), now, now, 5)
        s.restoreAll(pad + evt + fact)
        s.add("普通一条", kind = "note", salience = 5)
        assertTrue("必须真的发生过淘汰（否则下面两条等于没测）", s.totalSize() < 502)
        assertTrue("event 应首先被牺牲", s.snapshot().none { it.id == "evt" })
        assertTrue("用户明确要求记住的事实必须还在", s.snapshot().any { it.id == "fact" })
    }

    // ---- 真机 940 反馈补的三条：只提示不合并 / 流水封顶 ----

    check("同一主题换了说法时，提示条能指回旧的那条") {
        // 真机原样复刻：用户两次都说「记住：我每天早上七点起床…」，
        // 模型两次都改写了措辞，确定性规则（相等 / 包含）都没命中。
        val s = MemoryStore(File(root, "near"))
        val old = s.add(
            "用户每天早上 7 点起床（作息习惯）。",
            kind = "fact",
            tags = listOf("作息", "起床", "日常习惯", "偏好"),
            salience = 7
        )
        val near = s.similarActive(
            "fact",
            "用户作息：工作日每天早上 7 点起床，周末 8 点起床",
            listOf("作息", "起床", "日常习惯", "工作日", "周末")
        )
        assertTrue("应指回旧条目，实际 ${near?.content}", near?.id == old.id)
    }

    check("主题不同时不乱提示") {
        val s = MemoryStore(File(root, "far"))
        s.add("我对花生严重过敏", kind = "fact", tags = listOf("健康"))
        val near = s.similarActive("fact", "我的项目周五上线", emptyList())
        assertEquals("无关内容不该提示", null, near?.id)
    }

    check("太短的旧条目不参与提示") {
        // 太短的旧条目（归一化后不足 6 字）不参与提示：它的二元组只有两三个，
        // 覆盖率天然是 1.0，会跟任何提到同字的内容配对。
        val s = MemoryStore(File(root, "short"))
        s.add("七点起床", kind = "fact")
        val near = s.similarActive("fact", "七点起床周末八点起床", emptyList())
        assertEquals("短条目不提示", null, near?.id)
    }

    check("对话流水单独封顶，且不动事实") {
        val s = MemoryStore(File(root, "evt-cap"))
        val fact = s.add("我对花生严重过敏", kind = "fact", tags = listOf("健康"), salience = 5)
        // 130 条流水，早于事实写入；封顶后应只剩最新 120 条。
        repeat(130) { i -> s.add("用户请求：第 $i 轮｜结果：处理完了", "event", emptyList(), 3) }
        val events = s.snapshot().filter { it.kind == "event" }
        assertEquals("流水条数应封在 120", 120, events.size)
        assertTrue("最旧的流水应被删掉", events.none { "第 0 轮" in it.content })
        assertTrue("最新的流水必须还在", events.any { "第 129 轮" in it.content })
        assertTrue("事实不受流水封顶影响", s.snapshot().any { it.id == fact.id })
    }

    // ---- run 941 补的四条：全称被拆成几种情况时，旧版必须真的失效 ----

    check("全称被拆成工作日/周末时，旧版自动失效留档") {
        // 真机 940 原样复刻：旧条是模型当时写入的原文（带括号注释），
        // 新条是它第二次写入的措辞。这两句既不相等也不互相包含，
        // 而回执却已经告诉用户「旧条目已标为过期」——库里其实两版并存。
        val s = MemoryStore(File(root, "refine"))
        val old = s.add(
            "用户每天早上 7 点起床（作息习惯）。",
            kind = "fact",
            tags = listOf("作息", "起床", "日常习惯"),
            salience = 7
        )
        val o = s.addDetailed(
            "工作日早上 7 点起床，周末 8 点起床",
            kind = "fact",
            tags = listOf("作息", "起床", "工作日", "周末"),
            salience = 7
        )
        assertTrue("应为 Superseded（这是修订，不是新增），实际是 $o", o is AddOutcome.Superseded)
        assertEquals("被取代的必须是那条全称旧记忆", old.id, (o as AddOutcome.Superseded).replacedId)
        assertEquals("有效条数仍是一条（否则就是两版并存）", 1, s.size())
        assertTrue("旧版退出检索", s.search("起床", 10).none { it.id == old.id })
        assertTrue("新版检索得到", s.search("起床", 10).any { it.id == o.item.id })
    }

    check("拆出来的几种情况说的不是同一件事时，不许取代") {
        // 「每天喝咖啡」→「工作日喝咖啡，周末喝茶」：第二天换了宾语，是补充不是修订。
        val s = MemoryStore(File(root, "refine-off"))
        s.add("我每天喝咖啡", kind = "preference")
        val o = s.addDetailed("工作日喝咖啡，周末喝茶", kind = "preference")
        assertTrue("应为 Added（宾语变了就是新信息），实际是 $o", o is AddOutcome.Added)
        assertEquals("两条并存", 2, s.size())
    }

    check("旧条不是全称时不算细化，仍然并存") {
        // 旧条本来就限定在工作日，新条换个说法把周末补上——旧条并没有说错，
        // 不满足「全称被拆开」这个前提，就不该被抹掉。
        val s = MemoryStore(File(root, "refine-narrow"))
        s.add("工作日早上七点起床", kind = "fact")
        val o = s.addDetailed("周一到周五早上七点起床，周末八点起床", kind = "fact")
        assertTrue("应为 Added，实际是 $o", o is AddOutcome.Added)
        assertEquals("两条并存", 2, s.size())
    }

    check("苹果 / 苹果皮 在细化规则下同样不合并") {
        // 一条规则能抓 940 那个例子，也必须同时挡住最经典的误合并。
        val s = MemoryStore(File(root, "refine-apple"))
        s.add("我每天喜欢吃苹果", kind = "preference")
        val o = s.addDetailed("工作日喜欢吃苹果，周末喜欢吃苹果皮", kind = "preference")
        assertTrue("应为 Added（关键宾语不同），实际是 $o", o is AddOutcome.Added)
        assertEquals("两条并存", 2, s.size())
    }

    // ---- run 942 真机补的四条：主语改写 / 半句细化 / forget 语义 ----

    check("同一句话只换主语，仍算同一条") {
        // 模型第一次写「用户每天早上七点起床」，第二次写「我每天早上七点起床」。
        // 两个串只差主语，旧口径判等失败，于是又存一条。
        val s = MemoryStore(File(root, "who"))
        val old = s.add("用户每天早上七点起床", kind = "fact")
        val o = s.addDetailed("我每天早上七点起床", kind = "fact")
        assertTrue("应为 Duplicated，实际是 $o", o is AddOutcome.Duplicated)
        assertEquals("还是同一条", old.id, o.item.id)
        assertEquals("条数", 1, s.size())
    }

    check("换主语又补了半句，旧版自动失效留档") {
        // 942 真机原样：旧「用户每天早上七点起床」，新「我每天早上七点起床，周末八点」。
        // 这一版当时没被规则抓住，模型转而调了 memory_forget 把旧条物理删掉。
        val s = MemoryStore(File(root, "who2"))
        val old = s.add("用户每天早上七点起床", kind = "fact", salience = 7)
        val o = s.addDetailed("我每天早上七点起床，周末八点", kind = "fact", salience = 7)
        assertTrue("应为 Superseded，实际是 $o", o is AddOutcome.Superseded)
        assertEquals("有效条数", 1, s.size())
        assertTrue("旧版必须留档（不是物理删除）", s.invalidated().any { it.id == old.id })
    }

    // ---- run 943 真机补的两条：模型给记忆起名 + 新句里仍留着「每天」 ----

    check("模型给记忆加了标题前缀时，细化判定照样命中") {
        // 943 真机原样：旧「我每天早上七点起床」（自动沉淀写的），
        // 新「作息：工作日每天早上七点起床，周末（周六、周日）八点起床」（模型写的）。
        // 实际结果 code=memory_written，两版并存，模型还按回执去问用户「要不要删掉旧的」。
        // 两个坑：① 指纹把「作息：」当成了正文（substringBefore('：') 保留的是标签而不是内容）；
        //        ② 新条第一个子句里仍有「每天」，被「新条不许含全称词」这条一票否决。
        val s = MemoryStore(File(root, "label"))
        val old = s.add("我每天早上七点起床", kind = "fact", salience = 8)
        val o = s.addDetailed(
            "作息：工作日每天早上七点起床，周末（周六、周日）八点起床",
            kind = "fact",
            tags = listOf("作息", "起床", "生活习惯"),
            salience = 6
        )
        assertTrue("应为 Superseded（这是同一件事的修订），实际是 $o", o is AddOutcome.Superseded)
        assertEquals("被取代的必须是那条全称旧记忆", old.id, (o as AddOutcome.Superseded).replacedId)
        assertEquals("有效条数仍是一条（否则就是两版并存）", 1, s.size())
    }

    check("两种情况的钟点不同、又没写括号时，也算细化") {
        // 用户不会每次都写「周末（周六、周日）八点」这种带注释的括号，
        // 更常见的是「工作日早上七点起床，周末早上八点起床」——两边钟点不同，
        // 指纹里必须把数字一起丢掉，否则第二个子句永远等于不了第一个。
        val s = MemoryStore(File(root, "digits"))
        s.add("我每天早上七点起床", kind = "fact")
        val o = s.addDetailed("工作日早上七点起床，周末早上八点起床", kind = "fact")
        assertTrue("应为 Superseded，实际是 $o", o is AddOutcome.Superseded)
        assertEquals("有效条数", 1, s.size())
    }

    // ---- run 944 真机补的两条：只差一处括号注解 / 事件不能被合并 ----

    check("只差括号注解的同一句话，算重复而不是新增") {
        // 944 真机原样：库里「作息：工作日每天早上七点起床，周末（周六、周日）八点起床」，
        // 模型又写「作息：工作日（周一至周五）每天早上七点起床，周末（周六、周日）八点起床」。
        // 只多了「（周一至周五）」这处注解，结果 code=memory_written，库里两条作息并存。
        val s = MemoryStore(File(root, "gloss"))
        val old = s.add(
            "作息：工作日每天早上七点起床，周末（周六、周日）八点起床",
            kind = "fact", tags = listOf("作息"), salience = 7
        )
        val o = s.addDetailed(
            "作息：工作日（周一至周五）每天早上七点起床，周末（周六、周日）八点起床",
            kind = "fact", tags = listOf("作息", "睡眠"), salience = 7
        )
        assertTrue("应为 Duplicated，实际是 $o", o is AddOutcome.Duplicated)
        assertEquals("还是同一条", old.id, o.item.id)
        assertEquals("条数", 1, s.size())
        // 用 in 而不是集合的 contains 方法：census 的正则会把后者当成文本断言计数，
        // 而这里其实是在验集合内容（行为断言）。两者语义完全一致。
        assertTrue("标签并集", "睡眠" in o.item.tags)
    }

    check("事件里的括号是结果本身，不能被当成注解抹掉") {
        // 「打开设置（成功）」和「打开设置（失败）」是两件事，抹掉括号就变成同一条。
        val s = MemoryStore(File(root, "gloss-event"))
        s.add("打开设置（成功）", kind = "event")
        val o = s.addDetailed("打开设置（失败）", kind = "event")
        assertTrue("应为 Added，实际是 $o", o is AddOutcome.Added)
        assertEquals("两条事件并存", 2, s.size())
    }

    check("尾巴只是时间、没有条件词时不算细化") {
        val s = MemoryStore(File(root, "tail"))
        s.add("我每天早上七点喝水", kind = "fact")
        val o = s.addDetailed("我每天早上七点喝水，九点", kind = "fact")
        assertTrue("应为 Added，实际是 $o", o is AddOutcome.Added)
        assertEquals("两条并存", 2, s.size())
    }

    check("memory_forget 仍是物理删除（用户说忘掉就是要消失）") {
        val s = MemoryStore(File(root, "forget"))
        val doomed = s.add("我讨厌香菜", kind = "preference")
        assertTrue("应删除成功", s.forget(doomed.id))
        assertEquals("有效条数", 0, s.size())
        assertEquals("总条数（含留档）也必须归零——这是隐私语义，不是失效", 0, s.totalSize())
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    root.deleteRecursively()
    if (fail > 0) kotlin.system.exitProcess(1)
}
