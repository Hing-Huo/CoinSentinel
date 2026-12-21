package com.coinsentinel.engine

import com.coinsentinel.engine.strategy.VolumeSurgeStrategy
import java.util.Locale
import kotlin.math.abs

/**
 * 规则离触发还差多少 —— **只用于界面展示，不参与任何判定**。
 *
 * 为什么需要：引擎里有六道闸（启用 / 生效时段 / armed / 冷却 / 附加条件 / 联动），
 * 但规则页以前只说明前三道。用户看到「尚未触发」时无从判断是阈值太严、
 * 还是数据没到，只能反复问「为什么没响」。把当前值摆出来，这个问题就有答案了。
 *
 * 口径必须和判定同源：涨跌幅/量能都来自 `RuleEngine` 的同一套窗口函数，
 * 不是在这里重算一遍。否则屏幕上写着「差 0.1%」、实际早就该响，比不显示更糟。
 *
 * 只覆盖最常用的三类。唐奇安要等收盘柱、插针看振幅、极值看 24h 高低点，
 * 各有各的口径，没把握之前宁可不显示，也不给一个算错的数。
 */
object RuleProgress {

    /**
     * @param text 紧凑文案，直接拼在规则状态后面，例如「差 0.76%」
     * @param met  当前是否已经越过阈值（越过了还没响，就是被后三道闸挡住了）
     */
    data class Info(val text: String, val met: Boolean)

    private fun pct(v: Double): String = String.format(Locale.US, "%.2f%%", abs(v))

    private fun times(v: Double): String = String.format(Locale.US, "%.1f×", v)

    /**
     * 价格穿越：还差多少百分比才到阈值。
     *
     * 用百分比而不是绝对价差：76000 和 0.07 的「差 10」含义完全不同，
     * 用户在规则列表里扫一眼，百分比才有可比性。
     */
    fun cross(price: Double, dir: Int, threshold: Double): Info? {
        if (!price.isFinite() || price <= 0.0) return null
        if (!threshold.isFinite() || threshold <= 0.0) return null
        val diff = (threshold - price) / price * 100.0
        val met = if (dir >= 0) price >= threshold else price <= threshold
        return if (met) Info("已越过 " + pct(diff), true) else Info("差 " + pct(diff), false)
    }

    /**
     * 涨跌幅：还差多少个百分点。
     *
     * dir = 0 是双向规则（abs 判定），所以差距按绝对值算；
     * 单向规则在反方向时，差距会比阈值本身还大，这是对的（离得确实更远）。
     *
     * @param valuePct 当前窗口涨跌幅（%），NaN 表示历史不足
     */
    fun change(valuePct: Double, dir: Int, threshold: Double): Info? {
        if (!valuePct.isFinite() || !threshold.isFinite()) return null
        val gap = when {
            dir > 0 -> threshold - valuePct
            dir < 0 -> threshold + valuePct
            else -> threshold - abs(valuePct)
        }
        val met = gap <= 0.0
        return if (met) {
            Info(String.format(Locale.US, "已 %+.2f%%", valuePct), true)
        } else {
            Info("差 " + String.format(Locale.US, "%.2f%%", gap), false)
        }
    }

    /**
     * 放量：倍数和方向门槛是**两个**条件，谁没满足就报谁。
     *
     * 只报「2.7× / 3.0×」会漏掉另一种卡壳：量早就够了，价格只动了 0.4%，
     * 用户盯着「量够」却不知道为什么还是不响。
     *
     * @param movePct 同窗口涨跌幅；NaN 表示历史不足（判定层此时不拦，展示也不该瞎猜）
     */
    fun surge(ratio: Double, movePct: Double, threshold: Double): Info {
        if (!ratio.isFinite() || ratio <= 0.0) return Info("量能数据不足", false)
        if (!threshold.isFinite() || threshold <= 0.0) return Info("量能数据不足", false)
        if (ratio < threshold) {
            return Info(times(ratio) + " / " + times(threshold), false)
        }
        // 与 VolumeSurgeStrategy.evaluate 同口径：chg == 0 视为「历史不足」，
        // 那里不拦，这里也不能凭空说「价差」
        if (movePct.isFinite() && movePct != 0.0 && abs(movePct) < VolumeSurgeStrategy.MIN_DIRECTION_PCT) {
            val gap = VolumeSurgeStrategy.MIN_DIRECTION_PCT - abs(movePct)
            return Info("量够 · 价差 " + String.format(Locale.US, "%.2f%%", gap), false)
        }
        return Info("已 " + times(ratio), true)
    }
}
