package com.beichen.polaris.core.pit

/**
 * 坑图的「可携带」判定与跨设备合并（总表 §11.21.8）。
 *
 * ## 为什么不能整表复制
 *
 * 总表把跨设备拆成两列：**能带**的是偏好、负知识、完成判据；**不能带**的是具体路径、
 * 界面指纹、成本结构。坑图恰好两类都存：
 *
 * | 存的东西 | 例 | 换个地方还成立吗 |
 * |---|---|---|
 * | 文案锚点 | `#确认` | 同版本 App 成立；跨大版本可能改文案，但至少指的还是那个按钮 |
 * | 资源 id | `#@btn_ok` | 同版本成立（id 与分辨率无关） |
 * | 坐标网格 | `#@500,1200` | **不成立**：换台机器（分辨率、密度、刘海高度不同）指的可能是别的按钮 |
 *
 * 所以整表复制会带过去一批「在另一块屏幕上指错地方」的记录。这种坏法不报错：
 * 页面照样打开，预警照样弹，只是它说的位置已经不存在了——用户按提示去点，
 * 点的却是别的东西。这比「什么都没带过去」更坏：空白至少不会误导。
 *
 * ## 为什么按「坐标」判而不是按「工具」判
 *
 * `ui_tap` 既可能落成 `#确认`（有文案），也可能落成 `#@500,1200`（界面上没有可读文案）。
 * 按工具一刀切会把前一类也丢掉——而它恰恰是最值钱的那类（「这个『确认』会扣款」）。
 * 判据只能是锚点本身。
 *
 * ## 合并为什么是加而不是覆盖
 *
 * 两台机器都在学。A 机记了「微信的确认错过 2 次」，B 机记了 1 次，合起来是 3 次——
 * 正好到 [PitBook.WARN_HITS]，从此会提醒。取较大值（2）会把 B 机那一次抹掉，
 * 于是永远差一口气；取本机值则等于「导入等于没导」。
 *
 * 反过来说，会话与记忆的恢复是**覆盖**：那是同一份数据的两个副本，合并会造出
 * 用户没写过的内容。**坑图是各自独立积累的经验，记忆是同一份文档的备份**——
 * 这个区别不是风格，是数据语义。
 */
object PitPortability {

    /**
     * 合并后单条次数上限。
     *
     * 两台机器反复错同一个位置，理论上可以很大；但次数只用于排序与阈值（3），
     * 超过一百万与一百万在界面上没有区别，而 Int 溢出会变成负数——那时
     * 「错过 -2147483648 次」会直接违反「次数只增不减」。
     */
    const val MAX_HITS = 1_000_000

    /** 导出的结果：能带走的条目 + 被留下的条数（用于对用户说明，不静默丢）。 */
    data class Portable(val items: List<Pit>, val dropped: Int)

    /** 合并的结果，四个数都要能报给用户。 */
    data class Merge(
        val items: List<Pit>,
        /** 本机没有、从别的设备新学到的。 */
        val added: Int,
        /** 两边都有、次数相加的。 */
        val combined: Int,
        /** 本机原有、这次导入没碰到的。 */
        val keptLocal: Int,
        /** 合并后超过 [PitBook.MAX_PITS] 被淘汰的。 */
        val dropped: Int
    )

    /**
     * 这个位置键能不能带到另一台机器。
     *
     * 唯一的拒绝条件是**坐标锚点**（`@` 开头且含逗号）。资源 id 也是 `@` 开头
     * （`@btn_ok`），但它与屏幕无关，必须留下——所以判据里必须同时看逗号，
     * 只看 `@` 会把「那个没名字但有 id 的按钮」也一起丢掉。
     */
    fun carryable(key: String): Boolean = !isCoordinate(PitDigest.site(key).anchor)

    /** 坐标锚点：`@500,1200`。见 [carryable] 为什么不能只看 `@`。 */
    fun isCoordinate(anchor: String): Boolean = anchor.startsWith("@") && ',' in anchor

    /**
     * 把一份坑图整理成可导出的形态。
     *
     * 三件事：剔掉坐标类、同键去重（老文件可能因为并发写留下重复）、时间归一。
     * [now] 由调用方传入，本函数不看系统时钟——跨设备合并的判据要能在测试里
     * 构造出「另一台机器时钟快 3 天」这种情形。
     */
    fun portable(pits: List<Pit>, now: Long): Portable {
        val seen = HashSet<String>(pits.size)
        val kept = ArrayList<Pit>(pits.size)
        var dropped = 0
        for (p in pits) {
            if (!carryable(p.key) || !seen.add(p.key)) {
                dropped++
                continue
            }
            kept += normalize(p, now)
        }
        return Portable(kept, dropped)
    }

    /**
     * 把别的设备的坑并进本机。
     *
     * 时间取「时间上更近的那个」而不是「导入方的」：另一台机器的时钟可能快几小时，
     * 无脑用导入方的时间会让「上次 3 天前」变成「刚刚」，用户以为刚踩过。
     * 同一道理，[Pit.firstAt] 取更早的那个。
     */
    fun merge(local: List<Pit>, incoming: List<Pit>, now: Long): Merge {
        val merged = LinkedHashMap<String, Pit>(local.size)
        local.forEach { merged[it.key] = normalize(it, now) }

        val incomingKeys = HashSet<String>(incoming.size)
        var added = 0
        var combined = 0
        for (raw in incoming) {
            if (!carryable(raw.key)) continue
            val inc = normalize(raw, now)
            val cur = merged[inc.key]
            if (cur == null) {
                merged[inc.key] = inc
                added++
            } else {
                // 「最近一次」的 code / sample 跟着时间更新的那一边走：坑图记的是
                // 「这里现在长什么样」，用旧描述会让用户按老情况判断。
                val newer = if (inc.lastAt >= cur.lastAt) inc else cur
                merged[inc.key] = cur.copy(
                    code = newer.code,
                    sample = newer.sample,
                    hits = (cur.hits.toLong() + inc.hits).coerceAtMost(MAX_HITS.toLong()).toInt(),
                    firstAt = earlier(cur.firstAt, inc.firstAt),
                    lastAt = maxOf(cur.lastAt, inc.lastAt)
                )
                combined++
            }
            incomingKeys += inc.key
        }

        val ordered = merged.values.sortedWith(
            compareByDescending<Pit> { it.hits }.thenByDescending { it.lastAt }
        )
        val kept = ordered.take(PitBook.MAX_PITS)
        return Merge(
            items = kept,
            added = added,
            combined = combined,
            keptLocal = local.count { it.key !in incomingKeys },
            dropped = ordered.size - kept.size
        )
    }

    /**
     * 时间归一。
     *
     *  - 未来的 [Pit.lastAt] 夹到 [now]：两台机器的时钟差几小时是常态，
     *    不夹的话「上次 刚刚」会变成负数差值，也说不出「多久以前」。
     *  - [Pit.firstAt] 为空或晚于 [Pit.lastAt] 时取 [Pit.lastAt]：脏数据不该让
     *    「第一次是什么时候」出现在未来。
     *  - 次数夹到 `[1, MAX_HITS]`：0 或负数只可能来自损坏的文件，
     *    留着会让「错过 0 次」这种自相矛盾的记录进页面。
     */
    fun normalize(p: Pit, now: Long): Pit {
        val last = if (p.lastAt > now) now else p.lastAt
        val first = if (p.firstAt <= 0L || p.firstAt > last) last else p.firstAt
        return p.copy(
            hits = p.hits.coerceIn(1, MAX_HITS),
            firstAt = first,
            lastAt = last
        )
    }

    /** 两个「第一次」取更早的；0 表示未知，取另一个。 */
    private fun earlier(a: Long, b: Long): Long = when {
        a <= 0L -> b
        b <= 0L -> a
        else -> minOf(a, b)
    }
}
