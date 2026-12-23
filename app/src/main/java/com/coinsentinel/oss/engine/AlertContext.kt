package com.coinsentinel.oss.engine

import java.util.Locale

/**
 * 报警上下文：触发那一刻"够不够格动手"的几项读数。
 *
 * 通知里只有「突破 65000，现价 65100」是不够的——放量突破和插针假突破在锁屏上
 * 长得一模一样。把动量、量能、持仓、距高低点这几项拼进正文，用户不打开 App
 * 也能判断要不要处理。
 *
 * 全部是纯函数，数据从哪里来由调用方决定（引擎历史 / OiTracker / Ticker）。
 */
object AlertContext {

    /** NaN 表示"没有数据"，展示时跳过而不是显示 0——0% 会被误读成真的没动 */
    data class Snapshot(
        val chg5mPct: Double = Double.NaN,
        /** 5 分钟量能 / 近 30 分钟基线；0 表示数据不足 */
        val volRatio: Double = 0.0,
        val oiPct: Double = Double.NaN,
        val distHighPct: Double = Double.NaN,
        val distLowPct: Double = Double.NaN,
        /**
         * 最近 5 分钟主动买占比（0–100）。NaN = 数据缺失。
         *
         * 为什么必须带上：收到「主动买盘占优 ≥60%」的告警时，用户第一个问题就是
         * 「那到底是多少」——只给一个规则名等于没说。66% 和 61% 的含义差很远。
         */
        val takerBuyPct: Double = Double.NaN,
        /** 持仓变化的来源/窗口，如「全市场 · 15 分钟」；空串不显示 */
        val oiNote: String = ""
    )

    fun hasData(s: Snapshot): Boolean =
        !s.chg5mPct.isNaN() || s.volRatio > 0.0 || !s.oiPct.isNaN() ||
            !s.distHighPct.isNaN() || !s.distLowPct.isNaN() || !s.takerBuyPct.isNaN()

    /**
     * 拼成一行：`5 分钟 +0.82% · 量能 2.3× · 持仓 +1.9% · 距高点 0.4%`
     * 没有数据时返回空串，调用方直接不追加这一行。
     */
    fun line(s: Snapshot): String {
        if (!hasData(s)) return ""
        val parts = ArrayList<String>(4)
        if (!s.chg5mPct.isNaN()) {
            parts.add("5 分钟 " + pct(s.chg5mPct))
        }
        if (s.volRatio > 0.0) {
            // 量能只在明显放量/缩量时才值得占位置，0.9–1.1 倍属于正常波动
            when {
                s.volRatio >= 1.1 -> parts.add(String.format(Locale.US, "量能 %.1f×", s.volRatio))
                s.volRatio <= 0.6 -> parts.add(String.format(Locale.US, "量能 %.0f%%", s.volRatio * 100))
            }
        }
        if (!s.oiPct.isNaN()) {
            val note = if (s.oiNote.isEmpty()) "" else "（${s.oiNote}）"
            parts.add("持仓 " + pct(s.oiPct) + note)
        }
        // 主动买占比只在明显偏离一半时才占位置：52% 属于正常买卖交替
        if (!s.takerBuyPct.isNaN() && (s.takerBuyPct >= 58.0 || s.takerBuyPct <= 42.0)) {
            parts.add(String.format(Locale.US, "主动买 %.0f%%", s.takerBuyPct))
        }
        // 距高点和距低点只报更近的那一侧，两个都报会把正文撑长
        val hi = s.distHighPct
        val lo = s.distLowPct
        if (!hi.isNaN() && !lo.isNaN()) {
            if (hi <= lo) parts.add(String.format(Locale.US, "距高点 %.2f%%", hi))
            else parts.add(String.format(Locale.US, "距低点 %.2f%%", lo))
        } else if (!hi.isNaN()) {
            parts.add(String.format(Locale.US, "距高点 %.2f%%", hi))
        } else if (!lo.isNaN()) {
            parts.add(String.format(Locale.US, "距低点 %.2f%%", lo))
        }
        return parts.joinToString(" · ")
    }

    fun pct(v: Double): String = when {
        v.isNaN() -> "—"
        else -> String.format(Locale.US, "%+.2f%%", v)
    }

    /** 距 24h 高/低点的百分比；高低点缺失返回 NaN */
    /** 距 24h 高点的百分比。行情源给的 high 是滚动值，拉升瞬间可能滞后于 price，
     *  这时算出来是负数，钳到 0 表示"已经破了高点"，别让通知里出现「距高点 -0.05%」。 */
    fun distToHigh(price: Double, high: Double): Double =
        if (high > 0.0 && price > 0.0) ((high - price) / high * 100.0).coerceAtLeast(0.0) else Double.NaN

    /** 距 24h 低点的百分比。与 [distToHigh] 对称处理：行情源的 low 是滚动值，
     *  砸盘瞬间可能还停在 price 上方，算出来是负数，钳到 0 表示「已经破了低点」。 */
    fun distToLow(price: Double, low: Double): Double =
        if (low > 0.0 && price > 0.0) ((price - low) / low * 100.0).coerceAtLeast(0.0) else Double.NaN
}
