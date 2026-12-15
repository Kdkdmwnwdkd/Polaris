package com.beichen.polaris.core.memory

/**
 * §11.21.6 未做项：按钉住状态筛选与批量钉住（零 Android）。
 *
 * 页面上多了「批量」之后，比单条按钮多出两种「不报错、只是改错了对象」的坏法：
 *  1. 筛选只缩了看得见的列表，选中集里还留着看不见的 id——用户点了「取消钉住」，
 *     搜索框外那条也一起被解了，界面刷新完只看到眼前这几条，根本不知道发生过；
 *  2. 筛选值失效（刚解钉了最后一条，筛选还停在「永远别忘」）——列表空成一片，
 *     用户以为记忆没了，与 §11.21.2 的失效筛选值同一个坑。
 * 所以筛选、收敛、结果文案都在这里，界面只管画。
 */
object MemoryPinBoard {

    /** 列表上按钉住状态筛选；ALL 原样返回（不复制，界面按引用比较时不会白重算）。 */
    enum class Filter(val label: String) {
        ALL("全部"),
        PINNED("永远别忘"),
        UNPINNED("未钉住")
    }

    fun <T> keep(items: List<T>, filter: Filter, isPinned: (T) -> Boolean): List<T> = when (filter) {
        Filter.ALL -> items
        Filter.PINNED -> items.filter(isPinned)
        Filter.UNPINNED -> items.filterNot(isPinned)
    }

    /**
     * 这个筛选值现在有没有意义：只剩「已钉住」却一条都没钉着，chip 不该出现——
     * 点进去是一片空白，用户以为记忆丢了。ALL 永远有意义。
     */
    fun <T> offers(filter: Filter, items: List<T>, isPinned: (T) -> Boolean): Boolean = when (filter) {
        Filter.ALL -> true
        Filter.PINNED -> items.any(isPinned)
        Filter.UNPINNED -> items.any { !isPinned(it) }
    }

    /**
     * 失效筛选值收敛：当前值已不成立（比如刚把最后一条解钉了）就回全部。
     * 不收敛的表现是「列表空了」，而空白比不筛选更误导。
     */
    fun <T> resolve(filter: Filter, items: List<T>, isPinned: (T) -> Boolean): Filter =
        if (offers(filter, items, isPinned)) filter else Filter.ALL

    /** 单条勾选 / 取消勾选。 */
    fun toggle(selected: Set<String>, id: String): Set<String> =
        if (id in selected) selected - id else selected + id

    /**
     * 选择集只保留当前看得见的 id：批量操作只能改用户眼前勾着的那几条。
     * 刷新、搜索、切筛选之后旧 id 还留在集合里，按「批量解钉」就会改到屏幕外的东西。
     */
    fun prune(selected: Set<String>, visibleIds: Collection<String>): Set<String> {
        if (selected.isEmpty()) return selected
        val keep = visibleIds.toSet()
        return selected.filter { it in keep }.toSet()
    }

    /** 全选当前可见。 */
    fun selectAll(visibleIds: Collection<String>): Set<String> = visibleIds.toSet()

    /**
     * 批量操作之后给用户的一句人话；无事可说返回空串。
     *
     * 「一条都没变」必须说（本来就是那样），「有几条已经不在了」必须说（界面还是旧快照）——
     * 静默的成功会让用户以为点了没反应，然后反复点。
     */
    fun note(toPinned: Boolean, changed: Int, unchanged: Int, missing: Int): String {
        val done = if (toPinned) "已钉住" else "已取消钉住"
        val already = if (toPinned) "本来就钉着" else "本来就没钉住"
        val parts = ArrayList<String>()
        when {
            changed > 0 && unchanged > 0 -> parts += "$done $changed 条（另有 $unchanged 条$already）"
            changed > 0 -> parts += "$done $changed 条"
            unchanged > 0 -> parts += "这 $unchanged 条$already"
        }
        if (missing > 0) parts += "另有 $missing 条已经不在了"
        return parts.joinToString("；")
    }
}
