package com.coinsentinel.oss.ui

import com.coinsentinel.oss.engine.Backtest

/**
 * K 线图的纯计算部分（不依赖 Android，可单测）。
 *
 * 把「画」和「算」分开的原因很实际：蜡烛图的错法基本都在算上——
 * 价格区间、可视窗口越界，这些在真机上只能靠肉眼看，写成纯函数就能用单测钉住。
 */
object ChartMath {

    /**
     * 可视窗口起点：夹在 `0 .. size-visible` 之间。
     *
     * 拖动是连续的，边界必须夹住；否则会画出空白区，看起来像「数据没了」。
     */
    fun visibleStart(size: Int, visible: Int, requested: Int): Int {
        val maxStart = (size - visible).coerceAtLeast(0)
        return requested.coerceIn(0, maxStart)
    }

    /**
     * 可视区的价格范围，上下各留 [padRatio] 的余量。
     */
    data class Range(val min: Double, val max: Double) {
        val span: Double get() = (max - min).let { if (it <= 0.0) 1.0 else it }
    }

    fun priceRange(
        candles: List<Backtest.Candle>,
        from: Int,
        to: Int,
        padRatio: Double = 0.06
    ): Range? {
        if (candles.isEmpty() || from > to) return null
        var min = Double.MAX_VALUE
        var max = 0.0
        for (i in from..to) {
            val c = candles.getOrNull(i) ?: continue
            if (c.high > max) max = c.high
            if (c.low > 0.0 && c.low < min) min = c.low
        }
        if (max <= 0.0 || min == Double.MAX_VALUE || min > max) return null
        val pad = (max - min) * padRatio
        val realPad = if (pad > 0.0) pad else max * 0.001
        return Range(min - realPad, max + realPad)
    }


    /**
     * 价格轴的「整数刻度」，参考 MPAndroidChart 的 AxisRenderer：
     * 先按 `range / (target-1)` 求原始间隔，再把间隔归到 1/2/5 × 10^n。
     *
     * 为什么不能直接四等分：80000 附近的区间会得到 2,429.61 / 2,413.97 这种刻度，
     * 读数时要先做一次心算；而 20 / 40 / 60 的刻度扫一眼就知道位置。
     * 刻度只能落在数据的 [min,max] 内，超出范围的不画。
     */
    fun niceTicks(min: Double, max: Double, target: Int = 4): List<Double> {
        if (!min.isFinite() || !max.isFinite() || max <= min || target < 2) return emptyList()
        val raw = (max - min) / (target - 1)
        if (raw <= 0.0) return emptyList()
        val mag = Math.pow(10.0, Math.floor(Math.log10(raw)))
        val norm = raw / mag
        val step = when {
            norm <= 1.0 -> 1.0
            norm <= 2.0 -> 2.0
            norm <= 5.0 -> 5.0
            else -> 10.0
        } * mag
        if (step <= 0.0 || !step.isFinite()) return emptyList()
        var v = Math.ceil(min / step) * step
        val out = ArrayList<Double>(8)
        while (v <= max + step * 1e-9 && out.size < 12) {
            // 去掉 0.30000000000000004 这类浮点尾差
            out.add(Math.round(v / step) * step)
            v += step
        }
        return out
    }

    /** 柱的实体：优先真实 open，旧数据回退到前一根收盘价 */
    fun openAt(candles: List<Backtest.Candle>, i: Int): Double {
        val current = candles.getOrNull(i) ?: return 0.0
        if (current.open > 0.0) return current.open
        if (i <= 0) return current.close
        // 尾部刷新时列表可能刚好比上次绘制短一帧，直接 candles[i-1] 会越界
        return candles.getOrNull(i - 1)?.close ?: 0.0
    }
}
