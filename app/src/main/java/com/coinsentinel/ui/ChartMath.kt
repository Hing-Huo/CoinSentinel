package com.coinsentinel.ui

import com.coinsentinel.engine.Backtest

/**
 * K 线图的纯计算部分（不依赖 Android，可单测）。
 *
 * 把「画」和「算」分开的原因很实际：蜡烛图的错法基本都在算上——
 * 通道把当前柱算进去、价格区间漏掉通道线、可视窗口越界，
 * 这些在真机上只能靠肉眼看，写成纯函数就能用单测钉住。
 */
object ChartMath {

    /**
     * 唐奇安通道。[upper]/[lower] 与 K 线一一对应。
     *
     * 第 i 根取 `[i-bars, i-1]` 的极值，**不含第 i 根自己**——
     * 含了就是拿当前柱跟自己比，收盘永远突破不了。
     * 不足 [bars] 根的位置留 0，调用方据此跳过。
     */
    data class Channel(val upper: DoubleArray, val lower: DoubleArray) {
        val size: Int get() = upper.size
        fun valid(i: Int): Boolean =
            i in upper.indices && upper[i] > 0.0 && lower[i] > 0.0 && lower[i] <= upper[i]
    }

    fun channel(candles: List<Backtest.Candle>, bars: Int): Channel {
        val n = candles.size
        val up = DoubleArray(n)
        val lo = DoubleArray(n)
        if (bars <= 0) return Channel(up, lo)
        for (i in bars until n) {
            var h = 0.0
            var l = Double.MAX_VALUE
            for (k in i - bars until i) {
                val c = candles[k]
                if (c.high > h) h = c.high
                if (c.low > 0.0 && c.low < l) l = c.low
            }
            if (h > 0.0 && l != Double.MAX_VALUE) {
                up[i] = h
                lo[i] = l
            }
        }
        return Channel(up, lo)
    }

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
     *
     * 必须把通道线也算进去：上轨可能高于区间最高价、下轨可能低于最低价，
     * 只按 K 线算会把通道切掉一截，用户看到的是一条断线。
     */
    data class Range(val min: Double, val max: Double) {
        val span: Double get() = (max - min).let { if (it <= 0.0) 1.0 else it }
    }

    fun priceRange(
        candles: List<Backtest.Candle>,
        from: Int,
        to: Int,
        channel: Channel?,
        padRatio: Double = 0.06
    ): Range? {
        if (candles.isEmpty() || from > to) return null
        var min = Double.MAX_VALUE
        var max = 0.0
        for (i in from..to) {
            val c = candles.getOrNull(i) ?: continue
            if (c.high > max) max = c.high
            if (c.low > 0.0 && c.low < min) min = c.low
            if (channel != null && channel.valid(i)) {
                if (channel.upper[i] > max) max = channel.upper[i]
                if (channel.lower[i] < min) min = channel.lower[i]
            }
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

    /** 这根是不是突破了通道：+1 上轨、-1 下轨、0 没有 */
    fun breakout(candles: List<Backtest.Candle>, channel: Channel, i: Int): Int {
        if (!channel.valid(i)) return 0
        val close = candles.getOrNull(i)?.close ?: return 0
        return when {
            close > channel.upper[i] -> 1
            close < channel.lower[i] -> -1
            else -> 0
        }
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
