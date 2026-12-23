package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.AlertRule
import java.util.Calendar

/**
 * 规则生效时段。
 *
 * 独立成纯函数是因为它的边界最容易写错：跨零点（23 点到 8 点）、
 * 起止相同（表示全天）、以及用户手填时区带来的越界值（-3 点、25 点）。
 */
object AlertSchedule {

    /** 把任意整数归一到 0–23 */
    fun normalizeHour(h: Int): Int = ((h % 24) + 24) % 24

    /**
     * 某个小时是否落在 [from, to) 内。
     *
     * - `from == to` → 全天生效（默认值就是 0/0，不能因此变成「一天只生效 0 点那一小时」）
     * - `from < to`  → 普通区间，如 9–18
     * - `from > to`  → 跨零点，如 23–8
     */
    fun inWindow(hour: Int, from: Int, to: Int): Boolean {
        val f = normalizeHour(from)
        val t = normalizeHour(to)
        val h = normalizeHour(hour)
        if (f == t) return true
        return if (f < t) h >= f && h < t else h >= f || h < t
    }

    fun inWindow(rule: AlertRule, hour: Int): Boolean =
        inWindow(hour, rule.activeFromHour, rule.activeToHour)

    /** 本地小时（用户看到的是本地时间，规则也按本地时间生效） */
    fun hourOf(nowMs: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        return cal.get(Calendar.HOUR_OF_DAY)
    }

    fun label(from: Int, to: Int): String {
        if (normalizeHour(from) == normalizeHour(to)) return "全天"
        return Fmt.f("%02d:00–%02d:00", normalizeHour(from), normalizeHour(to))
    }
}
