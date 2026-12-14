package com.beichen.polaris.core.agent

import com.beichen.polaris.core.pit.PitDigest

/**
 * 判据库的**人话版**：把 [DoneNote] 翻成「哪一类事 · 做完长什么样 · 核过几次」。
 *
 * ## 为什么要有这一层
 *
 * 判据库从 12-14 起就在攒，但用户一次也看不到：记录只落在 `files/done/done.json`，
 * 唯一露脸的地方是提计划时卡片上的一行灰字——而且只在同类任务再次出现时才露。
 * 数据攒了却没人看得见，与坑图页之前的处境一模一样（§11.21.2）。
 *
 * 这一层同样是纯函数、零 Android：措辞是「错了不报错、只是读着意思反了」的那类规则，
 * 只有 JVM 判据能钉住。
 *
 * ## 三条口径
 *
 * 1. **次数是「核对过几次」，不是「错过几次」**。坑图页那一行写的是「错过 N 次」，
 *    照抄过来意思正好反了：这里的数越大，说明这类任务被反复验证过、这条提示越可信。
 *    用户据此判断「要不要信它」，说反了就是在劝他别信。
 * 2. **过期的记录要明说「不再提示」，而不是从列表里消失**。库里留着一份过期记录
 *    （App 改版后旧句子会失真，见 [DoneLibrary.KEEP_DAYS]），如果界面上看不见它，
 *    用户下次遇到同类任务会问「我明明记过，怎么不提醒」——那时他只会认为功能坏了。
 * 3. **不依赖输入顺序**。这一页在 Compose 里每帧都会重算，调用方给什么顺序都该得到
 *    同一屏；排序是这一层的事，不是调用方的契约（与 `PitDigest.pages` 同一条）。
 */
object DoneDigest {

    /** 界面上的一组：一个任务类的全部判据。 */
    data class Task(
        /** 任务类 id（`refund` 等），只用于「忘掉这一类」时回传，不显示。 */
        val id: String,
        /** 用户看得懂的那一类：退款 / 付款 / 卸载…… */
        val label: String,
        /** 判据，已经翻成「屏幕上出现「X」」这样的整句。 */
        val lines: List<String>,
        /** 这类事在这台机器上核过几次（**不是**出错次数）。 */
        val hits: Int,
        /** 最近一次核过的时刻，可能被夹到 [now]（对方时钟快时不显示「明天」）。 */
        val lastAt: Long,
        /** 多久以前，人话。 */
        val age: String,
        /** 是否还在提示期内；false 时不进计划卡片。 */
        val fresh: Boolean
    )

    /**
     * 一条判据 → 一句人话。
     *
     * 走 [DoneCriteria.parse] 的 `.describe()`，而不是自己写一套前缀判断：
     * 判据在**判定**时用的就是那个解析器，界面另写一份的话，某天两处对
     * 「不出现」的理解分了岔，用户看到的就和系统核的不是一回事了。
     *
     * 解析不出来（自由文本、`kind == null`）时 `describe` 会把它包进「」里原样返回，
     * 所以不需要在这里兜底——但空行要丢：库里的空行只可能来自损坏的文件。
     */
    fun describe(lines: List<String>): List<String> =
        lines.mapNotNull { raw ->
            val c = DoneCriteria.parse(raw).firstOrNull()
            (c?.describe() ?: raw.trim()).takeIf { it.isNotBlank() }
        }

    /**
     * 把整库翻成界面要的形态。
     *
     * 排序：最近核过的在前，同一时间取次数多的。用户打开这一页想问的是
     * 「它现在还记得什么」，最近的才是「现在的它」。
     *
     * 脏数据（未知任务类、没有判据的空记录）直接丢——它们只可能来自损坏的文件或
     * 手工拼的备份包，显示出来是一行没有主语的空卡片。
     */
    fun digest(notes: List<DoneNote>, now: Long): List<Task> =
        notes.asSequence()
            .filter { DoneLibrary.isTask(it.task) }
            .map { n ->
                val last = n.lastAt.coerceAtMost(now)
                Task(
                    id = n.task,
                    label = DoneLibrary.label(n.task),
                    lines = describe(n.lines),
                    hits = n.hits.coerceAtLeast(1),
                    lastAt = last,
                    age = PitDigest.age(now, last),
                    fresh = DoneLibrary.fresh(n, now)
                )
            }
            .filter { it.lines.isNotEmpty() }
            .sortedWith(compareByDescending<Task> { it.lastAt }.thenByDescending { it.hits })
            .toList()

    /**
     * 次数怎么说。
     *
     * 这个数是**核过几次**，不是**错了多少次**——「错过 5 次」与「核对过 5 次」
     * 对用户是相反的结论（一个是「这地方老出错」，一个是「这条经验挺稳」）。
     *
     * 单独抽成函数而不是在界面里拼字符串：它是这一页唯一会被读反的地方，
     * 要让变异门禁能把它钉住。
     */
    fun hitsText(hits: Int): String = "核对过 ${hits.coerceAtLeast(1)} 次"

    /**
     * 过期那一行的说明。
     *
     * 为什么说「太旧了」而不是「已过期」：用户不知道有效期是多久，说「过期」他会
     * 以为是我们设了限制；说「太旧了」他能理解成「App 可能改版了，这句话不一定还准」。
     */
    fun staleText(age: String): String = "$age，太旧了不再提示"

    /**
     * 顶部那一句汇总：几类、最近一次多久以前。
     *
     * 空库返回空串（界面自己走空态）。`now` 显式传进来，不从 [tasks] 的顺序里推——
     * 汇总依赖排序的话，某次排序改动会让这句悄悄说错时间。
     */
    fun summary(tasks: List<Task>, now: Long): String {
        if (tasks.isEmpty()) return ""
        val newest = tasks.maxOf { it.lastAt }
        return "${tasks.size} 类任务 · 最近核过：${PitDigest.age(now, newest)}"
    }
}
