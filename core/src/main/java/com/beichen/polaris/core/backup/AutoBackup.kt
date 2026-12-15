package com.beichen.polaris.core.backup

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 自动备份的**规则层**（§11.21.8 ① 的最后一格：从「能带过去」到「一直在那儿」）。
 *
 * ## 这一格到底缺什么
 *
 * 备份早就能导出，坑图、偏好、判据都能跟着走。但那要用户**想起来**点一次导出、
 * 再自己传到网盘。真实情况是：想起来的时候正是换机的时候，而那时旧机已经不在手边。
 * 「能带过去」与「一直在那儿」之间，差的是一个不需要人记得的动作。
 *
 * ## 为什么是「写到一个目录」而不是「连云盘」
 *
 * 这个 App 没有服务器，也不该为你我的聊天记录养一台。落地方式是：用户用系统文件选择器
 * 指定一个目录——他完全可以在那里选某个云盘 App 的同步目录（各家网盘都会把云端目录
 * 挂成本地存储）。App 只管往那个目录写文件，同步由云盘 App 自己做。
 *
 * 好处是这条链路里没有我们的服务器，也没有新账号；代价是我们**看不到写没写成功之外
 * 的任何事**——这也正是这一层要如此小心处理「失败」的原因。
 *
 * ## 这一层守的四种坏法
 *
 * 它们全都属于「不报错、只是结论错了」：
 *
 * | 坏法 | 表现 |
 * |---|---|
 * | 每次都写 | 用户切十次后台，云盘里多十个一模一样的包，他以为出了什么事 |
 * | 覆盖同一个文件 | 某次写到一半进程被杀，唯一一份备份就是坏的；换机时才发现 |
 * | 按「不是最新的就删」清理 | 把用户自己放进那个目录的文件删了（数据损坏级） |
 * | 失败静默 | 用户以为一直在备份，三个月后换机发现最后一份是三个月前的 |
 *
 * 所以：文件名带时间戳（永不覆盖）、删除只认自己的命名规则、失败原因必须能显示出来、
 * 「多久没成功」要算得出来。
 *
 * ## 为什么放在 core、且全是纯函数
 *
 * 上面四条没有一条会让程序崩溃，也没有一条能被「点一遍界面」发现。只有 JVM 判据
 * （`AutoBackupTest` + harness）能把它们钉住。Android 那半边只负责真正读写 SAF，
 * 判定一律回来问这里。
 */
object AutoBackup {

    /** 只认这个前缀：清理旧份时，凡是不匹配的一律不碰。 */
    const val PREFIX = "beichen-auto-"

    /**
     * 文件名。**必须带时间戳**——固定名覆盖是这一格最贵的错误：
     * 写到一半失败（空间不足、进程被杀、云盘锁文件）会把上一次好的那份一起毁掉，
     * 而用户唯一会去看它的时刻，正是他已经没有别的副本的时候。
     */
    private val NAME = Regex("""^beichen-auto-(\d{8})-(\d{4})\.zip$""")

    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")

    /** 成功之后的最小间隔：切后台很频繁，没有这道闸，云盘会被同一份内容刷满。 */
    const val MIN_INTERVAL_MS = 6L * 60 * 60 * 1000

    /**
     * 失败后的重试间隔。比成功间隔短得多，理由不同：
     * 失败往往是因为目录被删、授权丢了、空间满了——用户很可能**马上就修**。
     * 若沿用 6 小时，他修好之后半天看不到恢复，只会认为「这功能坏了」。
     * 但也不能立刻重试：目录真的不在了，每次切后台都失败一遍既费电又刷日志。
     */
    const val RETRY_INTERVAL_MS = 30L * 60 * 1000

    /** 保留份数（含最新一份）。5 份覆盖约一天到一周的使用节奏，又不会撑爆云盘。 */
    const val MAX_KEEP = 5

    /** 多久没成功就算「早就没备份了」，界面要把话说重一点。 */
    const val STALE_DAYS = 7

    /**
     * 持久化的策略与结果。
     *
     * [lastStamp] 是**上次成功**时的数据指纹，不是上次尝试——失败时要允许重试，
     * 若拿尝试时的指纹去比，一次失败会让后续所有「没有新数据」判定都成立，永不重试。
     */
    @Serializable
    data class State(
        val enabled: Boolean = false,
        /** SAF 目录（tree uri）。空 = 还没选，等同于没开。 */
        val treeUri: String? = null,
        val lastSuccessAt: Long = 0L,
        val lastAttemptAt: Long = 0L,
        val lastBytes: Long = 0L,
        /** 上次成功写入的文件名（诊断用；也让「保留最新一份」有据可依）。 */
        val lastName: String? = null,
        /** null = 上次成功（或还没试过）。 */
        val lastError: String? = null,
        val lastStamp: String = "",
        /** 上次清理后目录里还剩几份（含最新）。 */
        val kept: Int = 0,
    )

    /** 目录里的一个文件。由 Android 侧列目录得到，这一层只做判定。 */
    data class File(val name: String, val size: Long, val modifiedAt: Long)

    sealed interface Decision {
        data object Go : Decision

        /**
         * 不写。`why` 是给日志用的短句，**不进界面**——界面要说的是「上次成功是什么时候」，
         * 而不是「这次为什么跳过」（用户没问，也不该被迫理解 6 小时窗口）。
         */
        data class Skip(val why: String) : Decision
    }

    /**
     * 数据指纹。
     *
     * 用「各表条数 + 会话最后修改时间之和」而不是整包哈希：算哈希要先把 25MB 组装出来，
     * 而绝大多数切后台都是「什么都没改」，那时连组装都不该做。会话每次变更都会推进
     * `updatedAt`（排序就靠它），求和能同时感知「改内容」与「删一条旧会话」。
     *
     * 已知漏判：只改标题而 `updatedAt` 没动（不该发生，改标题也走 store），以及
     * 时钟回拨到同一毫秒——两者都极小，且下一次真实变更会补上。
     */
    fun stamp(
        conversations: Int,
        newestUpdateSum: Long,
        memories: Int,
        prompts: Int,
        pits: Int,
        criteria: Int,
        /** §11.21.4 ④：自定义语义依赖规则条数（默认 0 让旧调用逐字不变）。 */
        dependencies: Int = 0,
    ): String = "$conversations:$newestUpdateSum:$memories:$prompts:$pits:$criteria:$dependencies"

    /**
     * 这一次要不要写。
     *
     * 三个条件分开判，因为它们各自对应一种坏法：
     * - **没开 / 没选目录**：静默跳过。选了目录才有地方写，界面已经把「还没选」说清楚了。
     * - **没有新数据**：跳过。否则每次切后台都产出一份同样的 25MB。
     *   注意条件里带 `lastError == null`——上次失败时，数据没变也必须重试。
     * - **刚试过**：按上次是否失败选间隔。这里必须用 `lastAttemptAt` 而不是
     *   `lastSuccessAt`，否则一次失败之后「距上次成功」永远很大，会变成每次都试。
     */
    fun decide(state: State, now: Long, stamp: String, force: Boolean = false): Decision {
        if (state.treeUri.isNullOrBlank()) return Decision.Skip("没选目录")
        if (!state.enabled && !force) return Decision.Skip("没开")
        if (!force) {
            val unchanged = stamp == state.lastStamp && state.lastError == null
            if (unchanged) return Decision.Skip("没有新数据")
            val interval = if (state.lastError != null) RETRY_INTERVAL_MS else MIN_INTERVAL_MS
            if (now - state.lastAttemptAt < interval) {
                return Decision.Skip(if (state.lastError != null) "失败后重试太早" else "距上次成功太近")
            }
        }
        return Decision.Go
    }

    /** 这一刻该用的文件名（不含目录）。 */
    fun name(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        PREFIX + Instant.ofEpochMilli(at).atZone(zone).format(STAMP) + ".zip"

    /** 是不是我们自己写的文件。清理只认这个，别的文件一根手指都不碰。 */
    fun isOurs(name: String): Boolean = NAME.matches(name)

    /** 文件名里的时间；不是我们的文件（或格式不对）返回 null。 */
    fun timeOf(name: String): Long? {
        val m = NAME.matchEntire(name) ?: return null
        return runCatching {
            java.time.LocalDateTime.parse(
                "${m.groupValues[1]}-${m.groupValues[2]}",
                DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")
            ).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
    }

    /**
     * 该删哪些（返回文件名）。
     *
     * 三条不变量，每条都对应一次真实事故：
     *
     * 1. **不认识的绝不删**。目录是用户选的，里面可能有他自己放的东西（甚至是手动导出的
     *    备份）。按「不是最新的就删」写，会把人家的文件删掉——这是数据损坏，不是清理。
     * 2. **至少留一份**。`max <= 0` 时按 1 处理。把清理写成「保留 max 份」而忘了夹下界，
     *    配置错一次（或未来某个调用方传 0）就把备份删光了，而且当下不报错。
     * 3. **按文件名里的时间排，不看 mtime**。云盘客户端同步时会重写 mtime，
     *    按 mtime 排会把刚写的那份当成最旧的删掉。
     */
    fun toDelete(files: List<File>, max: Int = MAX_KEEP): List<String> {
        val mine = files.mapNotNull { f -> timeOf(f.name)?.let { f.name to it } }
        if (mine.size <= max.coerceAtLeast(1)) return emptyList()
        val keep = mine.sortedByDescending { it.second }.take(max.coerceAtLeast(1))
        val keepNames = keep.map { it.first }.toSet()
        return mine.map { it.first }.filter { it !in keepNames }
    }

    /** 「多久以前」的人话。和时间戳相比，用户真正想知道的是「还新不新」。 */
    fun ageText(ms: Long): String {
        if (ms < 0) return "刚刚"
        val min = ms / 60_000
        val hour = min / 60
        val day = hour / 24
        return when {
            min < 1 -> "刚刚"
            hour < 1 -> "$min 分钟前"
            day < 1 -> "$hour 小时前"
            day < 30 -> "$day 天前"
            else -> "${day / 30} 个月前"
        }
    }

    /** 上次成功是否已经太久。开了自动备份却两周没成功，界面必须说重话。 */
    fun stale(state: State, now: Long): Boolean {
        if (state.lastSuccessAt <= 0L) return false
        return now - state.lastSuccessAt > STALE_DAYS * 24L * 60 * 60 * 1000
    }

    /**
     * 设置页那一行。
     *
     * 四种状态各有各的下一步：没开（去开）、开了没成功过（去看为什么）、
     * 成功了但很久没再成功（检查目录）、正常（不用管）。
     * 把它们合成一句「自动备份：开」，用户会以为自己有备份——
     * 而这正是这一格最坏的失效：**以为有，其实没有**。
     */
    fun summary(state: State, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (!state.enabled) return "关着：不会自动备份"
        if (state.treeUri.isNullOrBlank()) return "还没选目录，等于没开"
        if (state.lastSuccessAt <= 0L) {
            return state.lastError?.let { "还没成功过：$it" } ?: "还没备份过"
        }
        val age = ageText((now - state.lastSuccessAt).coerceAtLeast(0))
        val size = if (state.lastBytes > 0) " · ${sizeText(state.lastBytes)}" else ""
        val prefix = if (stale(state, now)) "上次自动备份：$age（太久了，检查目录还在不在）"
        else "上次自动备份：$age"
        return prefix + size + (if (state.kept > 1) " · 保留 ${state.kept} 份" else "")
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    /**
     * 失败原因分类。分类不是为了好看，是为了给出**下一步**：
     * 「权限丢了」和「空间不足」的修法完全不同，都说成「备份失败」等于什么都没说。
     */
    enum class Failure { NO_PERMISSION, ROOT_GONE, NO_SPACE, UNKNOWN }

    fun classify(error: Throwable): Failure {
        val text = (error.message ?: "").lowercase()
        return when {
            error is SecurityException || "permission" in text -> Failure.NO_PERMISSION
            error is java.io.FileNotFoundException || "no such" in text -> Failure.ROOT_GONE
            "enospc" in text || "no space" in text || "空间" in text -> Failure.NO_SPACE
            else -> Failure.UNKNOWN
        }
    }

    fun failureText(failure: Failure, detail: String? = null): String = when (failure) {
        Failure.NO_PERMISSION -> "没有写入权限（重装或清除数据会丢掉授权），重新选一个目录"
        Failure.ROOT_GONE -> "目录不见了（被删除，或被云盘 App 收回），重新选一个目录"
        Failure.NO_SPACE -> "空间不足，清理目录或换一个位置"
        Failure.UNKNOWN -> "写入失败" + (detail?.trim()?.take(60)?.let { "：$it" } ?: "")
    }
}
