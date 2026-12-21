package com.coinsentinel.oss.data

import java.util.Collections
import java.util.IdentityHashMap

/**
 * 告警历史的勾选集合。
 *
 * 单独抽出来有两个原因，都是踩过或差点踩的坑：
 *
 * 1. **必须按对象身份比较，不能按值。** [AlertHistory.Rec] 是 data class，
 *    按值比较会把「同一秒、同币种、同标题」的两条记录当成同一条 ——
 *    用户勾了其中一条，界面上两条一起打勾，导出时还只出一条。
 *    间隔 0 秒的重复告警在放量行情里并不罕见。
 *
 * 2. 导出顺序直接决定用户看到的行序。这里统一按**传入列表的顺序**返回
 *    （也就是界面顺序，最新在前），不按勾选先后 —— 否则导出的 CSV
 *    会和屏幕上看到的顺序不一致，对不上号。
 */
class HistorySelection {

    private val chosen: MutableSet<AlertHistory.Rec> =
        Collections.newSetFromMap(IdentityHashMap<AlertHistory.Rec, Boolean>())

    fun size(): Int = chosen.size

    fun isEmpty(): Boolean = chosen.isEmpty()

    fun contains(r: AlertHistory.Rec): Boolean = r in chosen

    /** 开新一轮勾选，可顺带勾上 [initial]（长按进入时用） */
    fun begin(initial: AlertHistory.Rec? = null) {
        chosen.clear()
        if (initial != null) chosen.add(initial)
    }

    fun clear() = chosen.clear()

    /** @return 勾选后的状态（true = 选中） */
    fun toggle(r: AlertHistory.Rec): Boolean = if (chosen.remove(r)) false else {
        chosen.add(r)
        true
    }

    /** 全选给定的这批（当前筛选结果），不影响范围外的已勾选项 */
    fun addAll(items: List<AlertHistory.Rec>) {
        for (r in items) chosen.add(r)
    }

    /** 按 [items] 的顺序取出勾选项；不在 [items] 里的（被筛掉的）不会出现在导出里 */
    fun ordered(items: List<AlertHistory.Rec>): List<AlertHistory.Rec> =
        items.filter { it in chosen }
}
